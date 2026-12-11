package core

import core.configs.GitHubFsConfig
import core.entities.NodeInfo
import jnr.constants.platform.OpenFlags
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.ReadOnlyFileSystemException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LocalDirectoryTest {
    private val root = "/repo/branches/main"
    private val writeFlags = OpenFlags.O_RDWR.intValue()

    @Test
    fun `mkdir and rmdir only change the local view without Git mutations or placeholders`() = runBlocking<Unit> {
        val (client, files) = fixture()
        val initialFiles = client.files.toMap()
        files.mkdir("$root/test")
        files.mkdir("$root/test/nested")
        assertEquals(NodeInfo.Type.DIRECTORY, files.lookup("$root/test")?.type)
        assertNotNull(files.lookup("$root/test")?.timestamps)
        assertEquals(listOf("nested"), files.list("$root/test").map { it.name })
        assertEquals(emptyList(), files.list("$root/test/nested"))
        files.rmdir("$root/test/nested")
        files.rmdir("$root/test")
        assertNull(files.lookup("$root/test"))
        assertEquals(initialFiles, client.files)
        assertEquals(0, client.createAttempts)
        assertEquals(0, client.updates.size)
        assertEquals(0, client.deletions.size)
    }

    @Test
    fun `saving a file commits its full path and exposes the directory tree after remount`() = runBlocking<Unit> {
        val (client, files) = fixture()
        files.mkdir("$root/test")
        files.mkdir("$root/test/nested")
        val path = "$root/test/nested/hello.txt"
        val handle = files.create(path, writeFlags)
        files.write(handle, "Hello".toByteArray(), 0)
        assertEquals(listOf("hello.txt"), files.list("$root/test/nested").map { it.name })
        assertEquals(0, client.createAttempts)
        files.release(handle)
        assertEquals("test/nested/hello.txt", client.creations.single().path)
        assertContentEquals("Hello".toByteArray(), client.creations.single().content)
        assertEquals(listOf("nested"), files.list("$root/test").map { it.name })
        val remounted = service(client)
        assertEquals(listOf("nested"), remounted.list("$root/test").map { it.name })
        assertEquals(listOf("hello.txt"), remounted.list("$root/test/nested").map { it.name })
        assertNull(client.files["main" to "test/.gitkeep"])
        assertNull(client.files["main" to "test/nested/.gitkeep"])
    }

    @Test
    fun `empty directories disappear on remount but stay after deleting their last saved file`() = runBlocking<Unit> {
        val (client, files) = fixture()
        files.mkdir("$root/test")
        files.mkdir("$root/test/nested")
        assertNull(service(client).lookup("$root/test"))
        val path = "$root/test/nested/file.txt"
        files.release(files.create(path, writeFlags))
        files.unlink(path)
        assertEquals(emptyList(), files.list("$root/test/nested"))
        assertEquals(listOf("nested"), files.list("$root/test").map { it.name })
        assertNull(service(client).lookup("$root/test"))
        assertEquals(1, client.creations.size)
        assertEquals(1, client.deletions.size)
        files.rmdir("$root/test/nested")
        files.rmdir("$root/test")
        assertNull(files.lookup("$root/test"))
    }

    @Test
    fun `deleting the last file of an existing Git directory retains its local empty directory`() = runBlocking<Unit> {
        val (client, files) = fixture()
        files.unlink("$root/dir/keep.txt")
        assertNotNull(files.lookup("$root/dir"))
        assertEquals(emptyList(), files.list("$root/dir"))
        assertNull(service(client).lookup("$root/dir"))
        files.rmdir("$root/dir")
        assertNull(files.lookup("$root/dir"))
        assertEquals(1, client.deletions.size)
    }

    @Test
    fun `rmdir rejects remote files pending files and local child directories`() = runBlocking<Unit> {
        val (_, files) = fixture()
        assertFailsWith<DirectoryNotEmptyException> { files.rmdir("$root/dir") }
        files.mkdir("$root/test")
        files.mkdir("$root/test/nested")
        assertFailsWith<DirectoryNotEmptyException> { files.rmdir("$root/test") }
        val path = "$root/test/nested/file.txt"
        val handle = files.create(path, writeFlags)
        assertFailsWith<DirectoryNotEmptyException> { files.rmdir("$root/test/nested") }
        files.unlink(path)
        files.release(handle)
        files.rmdir("$root/test/nested")
        files.rmdir("$root/test")
        assertNull(files.lookup("$root/test"))
    }

    @Test
    fun `directory mutations enforce existing parents names and structural protection`() = runBlocking<Unit> {
        val (_, files) = fixture()
        files.mkdir("$root/test")
        assertFailsWith<FileAlreadyExistsException> { files.mkdir("$root/test") }
        assertFailsWith<FileAlreadyExistsException> { files.mkdir("$root/dir") }
        assertFailsWith<FileAlreadyExistsException> { files.mkdir("$root/existing.txt") }
        assertFailsWith<NoSuchFileException> { files.mkdir("$root/missing/child") }
        assertFailsWith<NotDirectoryException> { files.mkdir("$root/existing.txt/child") }
        assertFailsWith<NotDirectoryException> { files.mkdir("$root/existing.txt/child/deeper") }
        assertFailsWith<NoSuchFileException> { files.rmdir("$root/missing") }
        assertFailsWith<NotDirectoryException> { files.rmdir("$root/existing.txt") }
        assertFailsWith<IsDirectoryException> { files.unlink("$root/test") }
        assertFailsWith<UnsupportedOperationException> { files.mkdir("$root/.fuse_hidden0000000100000001") }
        for (path in listOf("/", "/repo", "/repo/branches", root, "/.ghfs.json", "/repo/other")) {
            assertFailsWith<ReadOnlyFileSystemException> { files.mkdir(path) }
            assertFailsWith<ReadOnlyFileSystemException> { files.rmdir(path) }
        }
    }

    @Test
    fun `read only mounts reject local directory mutations`() = runBlocking<Unit> {
        val client = InMemoryGitHubClient()
        val files = FileMutationService(NodeProvider(client, GitHubFsConfig("owner")))
        assertFailsWith<ReadOnlyFileSystemException> { files.mkdir("$root/test") }
        assertFailsWith<ReadOnlyFileSystemException> { files.rmdir("$root/dir") }
        assertEquals(0, client.createAttempts)
        assertEquals(0, client.deletions.size)
    }

    @Test
    fun `local directories are scoped to their branch including encoded branch names`() = runBlocking<Unit> {
        val (client, files) = fixture()
        val otherRoot = "/repo/branches/feat%2Fslash"
        files.mkdir("$root/test folder")
        assertNull(files.lookup("$otherRoot/test folder"))
        files.mkdir("$otherRoot/test folder")
        val handle = files.create("$otherRoot/test folder/file.txt", writeFlags)
        files.release(handle)
        assertEquals("feat/slash", client.creations.single().branch)
        assertEquals("test folder/file.txt", client.creations.single().path)
        assertEquals(emptyList(), files.list("$root/test folder"))
    }

    @Test
    fun `rmdir waits for an unlinked open file hidden by FUSE to be released`() = runBlocking<Unit> {
        val (client, files) = fixture()
        files.mkdir("$root/test")
        val path = "$root/test/file.txt"
        val hidden = "$root/test/.fuse_hidden0000000100000001"
        val handle = files.create(path, writeFlags)
        files.hideForUnlink(path, hidden)
        assertFailsWith<DirectoryNotEmptyException> { files.rmdir("$root/test") }
        files.release(handle)
        files.unlink(hidden)
        files.rmdir("$root/test")
        assertNull(files.lookup("$root/test"))
        assertEquals(0, client.createAttempts)
    }

    @Test
    fun `concurrent mkdir calls cannot create the same local directory twice`() = runBlocking<Unit> {
        val (_, files) = fixture()
        val results = listOf(
            async { runCatching { files.mkdir("$root/test") } },
            async { runCatching { files.mkdir("$root/test") } },
        ).awaitAll()
        assertEquals(1, results.count { it.isSuccess })
        assertEquals(1, results.count { it.exceptionOrNull() is FileAlreadyExistsException })
        assertEquals(1, files.list(root).count { it.name == "test" })
    }

    private fun service(client: InMemoryGitHubClient) = FileMutationService(NodeProvider(client, GitHubFsConfig("owner")), writable = true)
    private fun fixture(): Pair<InMemoryGitHubClient, FileMutationService> {
        val client = InMemoryGitHubClient()
        return client to service(client)
    }
}
