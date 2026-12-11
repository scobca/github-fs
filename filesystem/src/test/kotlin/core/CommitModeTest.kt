package core

import core.configs.GitHubFsConfig
import jnr.constants.platform.OpenFlags
import kotlinx.coroutines.runBlocking
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import java.nio.file.ReadOnlyFileSystemException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CommitModeTest {
    private val client = InMemoryGitHubClient()
    private val provider = NodeProvider(client, GitHubFsConfig("owner"))
    private val files = FileMutationService(provider, true, CommitMode.MANUAL)
    private val root = "/repo/branches/main"
    private val path = "$root/existing.txt"
    private val flags = OpenFlags.O_RDWR.intValue()

    private suspend fun sync(branch: String = "main") {
        val handle = files.open("/repo/.ghfs-sync", OpenFlags.O_WRONLY.intValue())
        try {
            files.write(handle, "$branch\n".toByteArray(), 0)
        } finally {
            files.release(handle)
        }
    }

    @Test
    fun `automatic edits use original SHA and do not mutate cached content before flush`() = runBlocking<Unit> {
        val auto = FileMutationService(provider, true)
        val handle = auto.open(path, flags)
        auto.write(handle, "O".toByteArray(), 0)
        assertEquals("original", provider.readFile(path).decodeToString())
        auto.flush(handle)
        auto.release(handle)
        assertEquals("Original", client.updates.single().content.decodeToString())
        val same = auto.open(path, flags or OpenFlags.O_TRUNC.intValue())
        auto.write(same, "Original".toByteArray(), 0)
        auto.release(same)
        assertEquals(1, client.updates.size)
        auto.truncate(path, 3)
        assertEquals("Ori", client.updates.last().content.decodeToString())
        assertNull(auto.lookup("/repo/.ghfs-sync"))
    }

    @Test
    fun `manual sync combines edits moves and deletes and isolates branches`() = runBlocking<Unit> {
        val h = files.open(path, flags or OpenFlags.O_TRUNC.intValue() or OpenFlags.O_SYNC.intValue())
        files.write(h, "edit".toByteArray(), 0)
        files.flush(h)
        files.release(h)
        files.rename(path, "$root/moved")
        files.unlink("$root/dir/keep.txt")
        files.release(files.create("$root/new", flags))
        files.release(files.create("/repo/branches/feat%2Fslash/new", flags))
        assertEquals(setOf("dir", "moved", "new"), files.list(root).map { it.name }.toSet())
        assertNull(files.lookup(path))
        assertEquals("original", client.files.getValue("main" to "existing.txt").content.decodeToString())
        assertEquals(2, client.files.size)
        assertEquals(0, client.batches.size)
        sync()
        sync()
        assertEquals(setOf("existing.txt", "dir/keep.txt", "moved", "new"), client.batches.single())
        assertEquals("edit", provider.readFile("$root/moved").decodeToString())
        assertEquals(2, client.files.size)
        sync("feat%2Fslash")
        assertEquals(0, client.files.getValue("feat/slash" to "new").content.size)
    }

    private val snapshots = "/repo/.ghfs-conflicts/main"

    private suspend fun resolve(side: String, name: String = "existing.txt") = sync("main\n$side\n$name")

    private suspend fun read(file: String): ByteArray {
        val h = files.open(file, OpenFlags.O_RDONLY.intValue())
        return try {
            files.read(h, 4096, 0)
        } finally {
            files.release(h)
        }
    }

    private suspend fun replace(content: String) {
        val h = files.open(path, flags or OpenFlags.O_TRUNC.intValue())
        files.write(h, content.toByteArray(), 0)
        files.release(h)
    }

    @Test
    fun `independent lines merge in one batch and refresh an open handle`() = runBlocking<Unit> {
        client.put("main", "existing.txt", "a\nb\nc\n".toByteArray())
        val h = files.open(path, flags)
        files.write(h, "A".toByteArray(), 0)
        files.release(files.create("$root/new", flags))
        client.put("main", "existing.txt", "a\nb\nC\n".toByteArray())
        sync()
        assertEquals(setOf("existing.txt", "new"), client.batches.single())
        assertEquals("A\nb\nC\n", files.read(h, 100, 0).decodeToString())
        assertEquals("A\nb\nC\n", provider.readFile(path).decodeToString())
        files.write(h, "!".toByteArray(), 6)
        files.release(h)
        sync()
        assertEquals("A\nb\nC\n!", provider.readFile(path).decodeToString())
        assertNull(files.lookup(snapshots))
    }

    @Test
    fun `markers and read only snapshots survive repeated sync until explicitly resolved`() = runBlocking<Unit> {
        replace("mine")
        files.release(files.create("$root/new", flags))
        client.put("main", "existing.txt", "remote".toByteArray())
        repeat(2) { assertFailsWith<FsOperationException> { sync() } }
        assertNull(client.files["main" to "new"])
        val marked = read(path).decodeToString()
        assertTrue("<<<<<<< LOCAL" in marked && ">>>>>>> REMOTE" in marked)
        assertTrue("existing.txt" in read("$snapshots/status").decodeToString())
        assertEquals("original", read("$snapshots/1.base").decodeToString())
        assertEquals("remote", read("$snapshots/1.remote").decodeToString())
        assertFailsWith<ReadOnlyFileSystemException> { files.open("$snapshots/1.local", flags) }
        assertFailsWith<IllegalArgumentException> { resolve("merged") }
        val tmp = files.create("$root/tmp", flags)
        files.write(tmp, "combined".toByteArray(), 0)
        files.release(tmp)
        files.rename("$root/tmp", path)
        assertEquals("mine", read("$snapshots/1.local").decodeToString())
        assertFailsWith<FsOperationException> { sync() }
        resolve("merged")
        assertNull(files.lookup(snapshots))
        assertEquals(0, client.batches.size)
        sync()
        assertEquals("combined", provider.readFile(path).decodeToString())
        assertEquals(setOf("existing.txt", "new"), client.batches.single())
    }

    @Test
    fun `multiple conflicts include binary and deletion and do not block other branches`() = runBlocking<Unit> {
        val h = files.open(path, flags or OpenFlags.O_TRUNC.intValue())
        val binary = byteArrayOf(0, 1, -1)
        files.write(h, binary, 0)
        files.release(h)
        files.unlink("$root/dir/keep.txt")
        client.put("main", "existing.txt", "remote".toByteArray())
        client.put("main", "dir/keep.txt", "changed".toByteArray())
        assertFailsWith<FsOperationException> { sync() }
        assertContentEquals(binary, read(path))
        assertEquals(2, read("$snapshots/status").decodeToString().lines().count { it.isNotBlank() })
        files.release(files.create("/repo/branches/feat%2Fslash/new", flags))
        sync("feat%2Fslash")
        resolve("theirs", "dir/keep.txt")
        assertEquals("changed", read("$root/dir/keep.txt").decodeToString())
        assertFailsWith<FsOperationException> { sync() }
        resolve("ours")
        sync()
        assertContentEquals(binary, provider.readFile(path))
        assertEquals("changed", provider.readFile("$root/dir/keep.txt").decodeToString())
    }

    @Test
    fun `remote deletion and simultaneous creation need an explicit choice`() = runBlocking<Unit> {
        replace("keep me")
        client.files.remove("main" to "existing.txt")
        files.release(files.create("$root/new", flags))
        client.put("main", "new", "remote".toByteArray())
        assertFailsWith<FsOperationException> { sync() }
        resolve("ours")
        resolve("theirs", "new")
        sync()
        assertEquals("keep me", provider.readFile(path).decodeToString())
        assertEquals("remote", provider.readFile("$root/new").decodeToString())
    }

    @Test
    fun `new remote edits after resolution trigger a fresh conflict`() = runBlocking<Unit> {
        replace("local")
        client.put("main", "existing.txt", "remote".toByteArray())
        assertFailsWith<FsOperationException> { sync() }
        resolve("ours")
        client.put("main", "existing.txt", "new remote".toByteArray())
        assertFailsWith<FsOperationException> { sync() }
        assertEquals("remote", read("$snapshots/2.base").decodeToString())
        assertEquals("local", read("$snapshots/2.local").decodeToString())
        assertEquals("new remote", read("$snapshots/2.remote").decodeToString())
        assertTrue(client.batches.isEmpty())
    }

    @Test
    fun `editor replacement and cancelled temporary files only change the destination`() = runBlocking<Unit> {
        files.release(files.create("$root/tmp", flags))
        files.rename("$root/tmp", path)
        files.release(files.create("$root/swap", flags))
        files.unlink("$root/swap")
        sync()
        assertEquals(setOf("existing.txt"), client.batches.single())
        assertEquals(0, provider.readFile(path).size)
    }
}
