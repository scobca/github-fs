package core

import core.configs.GitHubFsConfig
import jnr.constants.platform.OpenFlags
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.scobca.githubclient.exception.ForbiddenException
import org.scobca.githubclient.exception.HttpFailureException
import ru.serce.jnrfuse.ErrorCodes
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.ReadOnlyFileSystemException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class FileMutationServiceTest {
    private val root = "/repo/branches/main"
    private val writeFlags = OpenFlags.O_RDWR.intValue()

    @Test
    fun `new files are visible locally and assembled before a single commit`() = runBlocking<Unit> {
        val (client, provider, files) = fixture()
        val path = "/repo/branches/feat%2Fslash/new.bin"
        val handle = files.create(path, writeFlags)
        files.write(handle, byteArrayOf(1, 2, 3), 0)
        files.write(handle, byteArrayOf(9), 5)
        val expected = byteArrayOf(1, 2, 3, 0, 0, 9)
        assertContentEquals(expected, files.read(handle, 100, 0))
        assertEquals(6, files.lookup(path)?.size)
        assertEquals(listOf("new.bin"), files.list("/repo/branches/feat%2Fslash").map { it.name })
        assertEquals(0, client.createAttempts)
        files.flush(handle)
        files.flush(handle)
        files.release(handle)
        assertEquals(1, client.creations.size)
        assertEquals("feat/slash", client.creations.single().branch)
        assertEquals("new.bin", client.creations.single().path)
        assertContentEquals(expected, client.creations.single().content)
        assertContentEquals(expected, provider.readFile(path))
        assertEquals(0, client.fileRequests)
    }

    @Test
    fun `FUSE temporary rename deletes remote file while preserving the open descriptor`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        val original = "$root/existing.txt"
        val hidden = "$root/.fuse_hidden0000000100000001"
        val handle = files.open(original, OpenFlags.O_RDONLY.intValue())
        files.hideForUnlink(original, hidden)
        assertNull(files.lookup(original))
        assertNotNull(files.lookup(hidden))
        assertContentEquals("original".toByteArray(), files.read(handle, 100, 0))
        assertEquals(1, client.deletions.size)
        assertEquals(listOf("dir"), files.list(root).map { it.name })
        files.release(handle)
        files.unlink(hidden)
        assertNull(files.lookup(hidden))
        assertEquals(1, client.deletions.size)
        assertEquals(0, client.creations.size)
    }

    @Test
    fun `FUSE temporary rename cancels unsaved files and normal rename stays unsupported`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        val path = "$root/new.txt"
        val hidden = "$root/.fuse_hidden0000000200000002"
        val handle = files.create(path, writeFlags)
        files.write(handle, "pending".toByteArray(), 0)
        assertFailsWith<UnsupportedOperationException> { files.hideForUnlink(path, "$root/renamed.txt") }
        files.hideForUnlink(path, hidden)
        files.flush(handle)
        files.release(handle)
        files.unlink(hidden)
        assertEquals(0, client.createAttempts)
        assertEquals(0, client.deletions.size)
        assertFailsWith<UnsupportedOperationException> { files.create(hidden, writeFlags) }
    }

    @Test
    fun `empty files are saved on release even without flush`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        val path = "$root/empty.txt"
        val handle = files.create(path, OpenFlags.O_WRONLY.intValue())
        files.release(handle)
        assertEquals(1, client.creations.size)
        assertContentEquals(byteArrayOf(), client.files.getValue("main" to "empty.txt").content)
        assertNotNull(files.lookup(path))
        assertFailsWith<FsOperationException> { files.read(handle, 1, 0) }
    }

    @Test
    fun `writes after fsync update a new file using its latest sha`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        val path = "$root/new.txt"
        val handle = files.create(path, writeFlags)
        files.write(handle, "first".toByteArray(), 0)
        files.flush(handle)
        val firstSha = client.files.getValue("main" to "new.txt").sha
        files.truncateHandle(handle, 0)
        files.write(handle, "second".toByteArray(), 0)
        files.flush(handle)
        val secondSha = client.files.getValue("main" to "new.txt").sha
        files.write(handle, "!".toByteArray(), 6)
        files.flush(handle)
        files.flush(handle)
        files.release(handle)
        assertEquals(1, client.creations.size)
        assertEquals(listOf(firstSha, secondSha), client.updates.map { it.sha })
        assertContentEquals("second!".toByteArray(), client.files.getValue("main" to "new.txt").content)
        val reopened = files.open(path, writeFlags)
        files.write(reopened, "S".toByteArray(), 0)
        files.release(reopened)
        assertContentEquals("Second!".toByteArray(), client.files.getValue("main" to "new.txt").content)
    }

    @Test
    fun `append and truncate operate on the staged contents`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        val path = "$root/new.txt"
        val first = files.create(path, writeFlags)
        files.write(first, "abc".toByteArray(), 0)
        val append = files.open(path, OpenFlags.O_WRONLY.intValue() or OpenFlags.O_APPEND.intValue())
        files.write(append, "d".toByteArray(), 0)
        assertContentEquals("abcd".toByteArray(), files.read(first, 100, 0))
        files.truncate(path, 2)
        files.truncateHandle(first, 4)
        assertContentEquals(byteArrayOf(97, 98, 0, 0), files.read(first, 100, 0))
        files.release(append)
        files.release(first)
        assertEquals(1, client.creations.size)
    }

    @Test
    fun `deleting a pending file cancels the commit and preserves open handles`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        val path = "$root/new.txt"
        val handle = files.create(path, writeFlags)
        files.write(handle, "old".toByteArray(), 0)
        files.unlink(path)
        assertNull(files.lookup(path))
        assertContentEquals("old".toByteArray(), files.read(handle, 100, 0))
        val replacement = files.create(path, writeFlags)
        files.write(replacement, "new".toByteArray(), 0)
        files.release(handle)
        files.release(replacement)
        assertEquals(1, client.creations.size)
        assertContentEquals("new".toByteArray(), client.creations.single().content)
        assertEquals(0, client.deletions.size)
    }

    @Test
    fun `delete uses blob sha invalidates caches and preserves existing open reads`() = runBlocking<Unit> {
        val (client, provider, files) = fixture()
        val path = "$root/existing.txt"
        val expectedSha = client.files.getValue("main" to "existing.txt").sha
        provider.list(root)
        val reader = files.open(path, OpenFlags.O_RDONLY.intValue())
        files.unlink(path)
        assertEquals(expectedSha, client.deletions.single().sha)
        assertNull(files.lookup(path))
        assertEquals(listOf("dir"), files.list(root).map { it.name })
        assertContentEquals("original".toByteArray(), files.read(reader, 100, 0))
        files.release(reader)
        val replacement = files.create(path, writeFlags)
        files.write(replacement, "replacement".toByteArray(), 0)
        files.release(replacement)
        assertContentEquals("replacement".toByteArray(), provider.readFile(path))
    }

    @Test
    fun `unlink after a synced file was modified deletes the remote file too`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        val path = "$root/new.txt"
        val handle = files.create(path, writeFlags)
        files.flush(handle)
        files.write(handle, "pending".toByteArray(), 0)
        files.unlink(path)
        files.release(handle)
        assertEquals(1, client.deletions.size)
        assertEquals(0, client.updates.size)
        assertNull(client.files["main" to "new.txt"])
    }

    @Test
    fun `failed save retains data without implicit retry and can be retried explicitly`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        val path = "$root/new.txt"
        val handle = files.create(path, writeFlags)
        files.write(handle, "unsaved".toByteArray(), 0)
        client.createFailure = ForbiddenException()
        assertFailsWith<ForbiddenException> { files.flush(handle) }
        files.release(handle)
        assertEquals(1, client.createAttempts)
        assertEquals(7, files.lookup(path)?.size)
        val recovery = files.open(path, OpenFlags.O_RDONLY.intValue())
        assertContentEquals("unsaved".toByteArray(), files.read(recovery, 100, 0))
        files.release(recovery)
        assertEquals(1, client.createAttempts)
        client.createFailure = null
        val retry = files.open(path, writeFlags)
        files.flush(retry)
        files.release(retry)
        assertEquals(2, client.createAttempts)
        assertContentEquals("unsaved".toByteArray(), client.creations.single().content)
    }

    @Test
    fun `external changes cause conflicts without deleting or overwriting remote data`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        val existing = "$root/existing.txt"
        files.lookup(existing)
        client.put("main", "existing.txt", "external".toByteArray())
        assertFailsWith<HttpFailureException> { files.unlink(existing) }
        assertContentEquals("external".toByteArray(), client.files.getValue("main" to "existing.txt").content)
        val path = "$root/new.txt"
        val handle = files.create(path, writeFlags)
        files.write(handle, "local".toByteArray(), 0)
        client.put("main", "new.txt", "external".toByteArray())
        assertFailsWith<HttpFailureException> { files.flush(handle) }
        assertContentEquals("local".toByteArray(), files.read(handle, 100, 0))
        assertContentEquals("external".toByteArray(), client.files.getValue("main" to "new.txt").content)
        files.release(handle)
    }

    @Test
    fun `read only mounts and structural paths cannot be mutated`() = runBlocking<Unit> {
        val (client, provider, files) = fixture()
        for (path in listOf("/", "/.ghfs.json", "/repo", "/repo/branches", root, "/repo/other.txt")) {
            assertFailsWith<ReadOnlyFileSystemException> { files.create(path, writeFlags) }
            assertFailsWith<ReadOnlyFileSystemException> { files.unlink(path) }
        }
        val readOnly = FileMutationService(provider)
        assertFailsWith<ReadOnlyFileSystemException> { readOnly.create("$root/new.txt", writeFlags) }
        assertFailsWith<ReadOnlyFileSystemException> { readOnly.unlink("$root/existing.txt") }
        assertFailsWith<ReadOnlyFileSystemException> { readOnly.open("$root/existing.txt", writeFlags) }
        assertEquals(0, client.createAttempts)
        assertEquals(0, client.deletions.size)
    }

    @Test
    fun `create rejects existing paths missing parents and non directory parents`() = runBlocking<Unit> {
        val (_, _, files) = fixture()
        assertFailsWith<FileAlreadyExistsException> { files.create("$root/existing.txt", writeFlags) }
        assertFailsWith<NoSuchFileException> { files.create("$root/missing/new.txt", writeFlags) }
        assertFailsWith<NotDirectoryException> { files.create("$root/existing.txt/new.txt", writeFlags) }
        assertFailsWith<IsDirectoryException> { files.unlink("$root/dir") }
        assertFailsWith<ReadOnlyFileSystemException> { files.open("/.ghfs.json", writeFlags) }
        val path = "$root/new.txt"
        val results = listOf(async { runCatching { files.create(path, writeFlags) } }, async { runCatching { files.create(path, writeFlags) } }).awaitAll()
        assertEquals(1, results.count { it.isSuccess })
        assertEquals(1, results.count { it.exceptionOrNull() is FileAlreadyExistsException })
    }

    @Test
    fun `invalid handles access modes offsets and oversized files are rejected`() = runBlocking<Unit> {
        val (_, _, files) = fixture()
        val writer = files.create("$root/new.txt", OpenFlags.O_WRONLY.intValue())
        assertEquals(ErrorCodes.EBADF(), assertFailsWith<FsOperationException> { files.read(writer, 1, 0) }.errorCode)
        val reader = files.open("$root/new.txt", OpenFlags.O_RDONLY.intValue())
        assertEquals(ErrorCodes.EBADF(), assertFailsWith<FsOperationException> { files.write(reader, byteArrayOf(1), 0) }.errorCode)
        assertEquals(ErrorCodes.EBADF(), assertFailsWith<FsOperationException> { files.flush(999) }.errorCode)
        assertFailsWith<IllegalArgumentException> { files.write(writer, byteArrayOf(1), -1) }
        assertFailsWith<IllegalArgumentException> { files.truncateHandle(writer, -1) }
        assertEquals(ErrorCodes.EFBIG(), assertFailsWith<FsOperationException> { files.write(writer, byteArrayOf(1), Long.MAX_VALUE) }.errorCode)
        assertEquals(ErrorCodes.EFBIG(), assertFailsWith<FsOperationException> { files.truncateHandle(writer, FileMutationService.MAX_FILE_SIZE + 1) }.errorCode)
    }

    @Test
    fun `touch timestamps are supported for files created during this mount`() = runBlocking<Unit> {
        val (_, _, files) = fixture()
        val path = "$root/new.txt"
        val handle = files.create(path, writeFlags)
        files.release(handle)
        val time = Instant.parse("2026-01-02T03:04:05.123456789Z")
        files.setTimes(path, time, time)
        assertEquals(time, files.lookup(path)?.timestamps?.modifiedAt)
        assertEquals(time, files.lookup(path)?.timestamps?.accessedAt)
    }

    @Test
    fun `synchronous writes persist before returning`() = runBlocking<Unit> {
        val (client, _, files) = fixture()
        val handle = files.create("$root/new.txt", writeFlags or OpenFlags.O_SYNC.intValue())
        files.write(handle, "a".toByteArray(), 0)
        files.write(handle, "b".toByteArray(), 1)
        assertEquals(1, client.creations.size)
        assertEquals(1, client.updates.size)
        assertContentEquals("ab".toByteArray(), client.files.getValue("main" to "new.txt").content)
        files.release(handle)
    }

    private data class Fixture(val client: InMemoryGitHubClient, val provider: NodeProvider, val files: FileMutationService)

    private fun fixture(): Fixture {
        val client = InMemoryGitHubClient()
        val provider = NodeProvider(client, GitHubFsConfig("owner"))
        return Fixture(client, provider, FileMutationService(provider, writable = true))
    }
}
