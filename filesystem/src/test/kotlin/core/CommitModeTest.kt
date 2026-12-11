package core

import core.configs.GitHubFsConfig
import jnr.constants.platform.OpenFlags
import kotlinx.coroutines.runBlocking
import org.scobca.githubclient.exception.HttpFailureException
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

    @Test
    fun `conflict preserves all edits and a successful sync refreshes open handles`() = runBlocking<Unit> {
        val original = client.files.getValue("main" to "existing.txt")
        val h = files.open(path, flags)
        files.write(h, "O".toByteArray(), 0)
        files.release(files.create("$root/new", flags))
        client.put("main", "existing.txt", "remote".toByteArray())
        assertFailsWith<HttpFailureException> { sync() }
        assertNull(client.files["main" to "new"])
        assertEquals("Original", files.read(h, 20, 0).decodeToString())
        client.files["main" to "existing.txt"] = original
        sync()
        files.write(h, "!".toByteArray(), 8)
        files.release(h)
        sync()
        assertEquals("Original!", provider.readFile(path).decodeToString())
        assertEquals(2, client.batches.size)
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
