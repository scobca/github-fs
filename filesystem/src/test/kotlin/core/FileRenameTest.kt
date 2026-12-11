package core

import core.configs.GitHubFsConfig
import jnr.constants.platform.OpenFlags
import kotlinx.coroutines.runBlocking
import org.scobca.githubclient.exception.ForbiddenException
import org.scobca.githubclient.exception.HttpFailureException
import ru.serce.jnrfuse.ErrorCodes
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.ReadOnlyFileSystemException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class FileRenameTest {
    private val root = "/repo/branches/main"
    private val flags = OpenFlags.O_RDWR.intValue()

    @Test
    fun `saved file rename preserves bytes sha and invalidates old caches`() = runBlocking<Unit> {
        val (client, provider, files) = fixture()
        val old = "$root/existing.txt"
        val new = "$root/renamed.txt"
        val bytes = provider.readFile(old)
        val sha = client.files.getValue("main" to "existing.txt").sha
        files.rename(old, new)
        assertNull(files.lookup(old))
        assertNotNull(files.lookup(new))
        assertFailsWith<NoSuchFileException> { provider.readFile(old) }
        assertContentEquals(bytes, provider.readFile(new))
        assertEquals(sha, client.files.getValue("main" to "renamed.txt").sha)
        assertEquals(1, client.renames.size)
        assertEquals(0, client.creations.size + client.updates.size + client.deletions.size)
    }

    @Test
    fun `move to a local directory preserves the old empty directory locally`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        files.mkdir("$root/new-dir")
        files.rename("$root/dir/keep.txt", "$root/new-dir/moved.txt")
        assertEquals(emptyList(), files.list("$root/dir"))
        assertEquals(listOf("moved.txt"), files.list("$root/new-dir").map { it.name })
        assertEquals("dir/keep.txt", client.renames.single().path)
        assertEquals("new-dir/moved.txt", client.renames.single().newPath)
        val remount = FileMutationService(NodeProvider(client, GitHubFsConfig("owner")), true)
        assertNull(remount.lookup("$root/dir"))
        assertNotNull(remount.lookup("$root/new-dir/moved.txt"))
    }

    @Test
    fun `unsaved rename follows open handles and only commits the new name`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        val old = "$root/pending.txt"
        val new = "$root/new.txt"
        val handle = files.create(old, flags)
        files.write(handle, "first".toByteArray(), 0)
        files.rename(old, new)
        assertEquals(0, client.createAttempts)
        assertEquals(0, client.renames.size)
        assertNull(files.lookup(old))
        files.write(handle, "!".toByteArray(), 5)
        files.release(handle)
        assertEquals("new.txt", client.creations.single().path)
        assertContentEquals("first!".toByteArray(), client.creations.single().content)
    }

    @Test
    fun `open new file can be written and synced after a committed rename`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        val handle = files.create("$root/old.txt", flags)
        files.write(handle, "one".toByteArray(), 0)
        files.flush(handle)
        files.write(handle, "two".toByteArray(), 0)
        files.rename("$root/old.txt", "$root/new.txt")
        files.write(handle, "!".toByteArray(), 3)
        files.release(handle)
        assertContentEquals("two!".toByteArray(), client.files.getValue("main" to "new.txt").content)
        assertEquals(listOf("old.txt", "new.txt"), client.updates.map { it.path })
        assertEquals(1, client.renames.size)
        assertNull(client.files["main" to "old.txt"])
    }

    @Test
    fun `replacement preserves the old destination reader without restoring overwritten contents`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        client.put("main", "target.txt", "target".toByteArray())
        val reader = files.open("$root/target.txt", OpenFlags.O_RDONLY.intValue())
        files.rename("$root/existing.txt", "$root/target.txt")
        assertContentEquals("target".toByteArray(), files.read(reader, 100, 0))
        assertContentEquals("original".toByteArray(), client.files.getValue("main" to "target.txt").content)
        files.release(reader)
        assertEquals(1, client.renames.size)
        assertNull(files.lookup("$root/existing.txt"))
    }

    @Test
    fun `pending source replacing a saved file uses the original destination sha on save`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        val handle = files.create("$root/pending.txt", flags)
        files.write(handle, "replacement".toByteArray(), 0)
        val sha = client.files.getValue("main" to "existing.txt").sha
        files.rename("$root/pending.txt", "$root/existing.txt")
        files.release(handle)
        assertEquals(sha, client.updates.single().sha)
        assertContentEquals("replacement".toByteArray(), client.updates.single().content)
        assertEquals(0, client.creations.size + client.renames.size)
        assertNull(client.files["main" to "pending.txt"])
    }

    @Test
    fun `replacing a pending target detaches its writer and never commits discarded contents`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        val source = files.create("$root/source.txt", flags)
        val target = files.create("$root/target.txt", flags)
        files.write(source, "source".toByteArray(), 0)
        files.write(target, "target".toByteArray(), 0)
        files.rename("$root/source.txt", "$root/target.txt")
        assertContentEquals("target".toByteArray(), files.read(target, 100, 0))
        files.release(target)
        files.release(source)
        assertEquals(1, client.creations.size)
        assertContentEquals("source".toByteArray(), client.creations.single().content)
        assertEquals("target.txt", client.creations.single().path)
    }

    @Test
    fun `rename errors preserve source target and pending buffers`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        val target = files.create("$root/target.txt", flags)
        files.write(target, "pending target".toByteArray(), 0)
        client.renameFailure = ForbiddenException()
        assertFailsWith<ForbiddenException> { files.rename("$root/existing.txt", "$root/target.txt") }
        assertNotNull(files.lookup("$root/existing.txt"))
        assertContentEquals("pending target".toByteArray(), files.read(target, 100, 0))
        assertEquals(0, client.renames.size)
        client.renameFailure = null
        files.lookup("$root/existing.txt")
        client.put("main", "existing.txt", "external".toByteArray())
        assertFailsWith<HttpFailureException> { files.rename("$root/existing.txt", "$root/new.txt") }
        assertContentEquals("external".toByteArray(), client.files.getValue("main" to "existing.txt").content)
        assertNull(files.lookup("$root/new.txt"))
        files.unlink("$root/target.txt")
        files.release(target)
    }

    @Test
    fun `source readers keep working after rename and subsequent unlink`() = runBlocking<Unit> {
        val (_, _, files) = fixture()
        val reader = files.open("$root/existing.txt", OpenFlags.O_RDONLY.intValue())
        files.rename("$root/existing.txt", "$root/new.txt")
        files.unlink("$root/new.txt")
        assertContentEquals("original".toByteArray(), files.read(reader, 100, 0))
        files.release(reader)
    }

    @Test
    fun `same path protected paths directories and invalid parents have no remote effects`() = runBlocking<Unit> {
        val (client, provider, files) = fixture()
        files.rename("$root/existing.txt", "$root/existing.txt")
        assertFailsWith<NoSuchFileException> { files.rename("$root/missing.txt", "$root/new.txt") }
        assertFailsWith<NoSuchFileException> { files.rename("$root/existing.txt", "$root/missing/new.txt") }
        assertFailsWith<NotDirectoryException> { files.rename("$root/existing.txt", "$root/existing.txt/child") }
        assertFailsWith<IsDirectoryException> { files.rename("$root/existing.txt", "$root/dir") }
        assertFailsWith<UnsupportedOperationException> { files.rename("$root/dir", "$root/new-dir") }
        assertFailsWith<ReadOnlyFileSystemException> { files.rename("/.ghfs.json", "$root/new.txt") }
        assertFailsWith<ReadOnlyFileSystemException> { files.rename("$root/existing.txt", "/repo/branches/main") }
        assertFailsWith<ReadOnlyFileSystemException> { FileMutationService(provider).rename("$root/existing.txt", "$root/new.txt") }
        for (target in listOf("/other/branches/main/new.txt", "/repo/branches/feat%2Fslash/new.txt")) {
            assertEquals(ErrorCodes.EXDEV(), assertFailsWith<FsOperationException> { files.rename("$root/existing.txt", target) }.errorCode)
        }
        assertEquals(0, client.renames.size)
        assertEquals(0, client.creations.size + client.updates.size + client.deletions.size)
    }

    private data class Fixture(val client: InMemoryGitHubClient, val provider: NodeProvider, val files: FileMutationService)
    private fun fixture(): Fixture {
        val client = InMemoryGitHubClient()
        val provider = NodeProvider(client, GitHubFsConfig("owner"))
        return Fixture(client, provider, FileMutationService(provider, writable = true))
    }
}
