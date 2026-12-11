import core.CommitMode
import core.FileMutationService
import core.FsOperationException
import core.IsDirectoryException
import core.NodeProvider
import core.MountLayout
import core.entities.NodeInfo
import jnr.constants.platform.OpenFlags
import jnr.ffi.Pointer
import kotlinx.coroutines.runBlocking
import org.scobca.githubclient.exception.ForbiddenException
import org.scobca.githubclient.exception.GitHubClientException
import org.scobca.githubclient.exception.HttpFailureException
import org.scobca.githubclient.exception.NotFoundException
import org.scobca.githubclient.exception.RateLimitedException
import org.scobca.githubclient.exception.UnauthorizedException
import ru.serce.jnrfuse.ErrorCodes
import ru.serce.jnrfuse.FuseFillDir
import ru.serce.jnrfuse.FuseStubFS
import ru.serce.jnrfuse.struct.FileStat
import ru.serce.jnrfuse.struct.FuseFileInfo
import ru.serce.jnrfuse.struct.Timespec
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.ReadOnlyFileSystemException
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

fun mountFileSystem(
    mountPoint: Path,
    nodeProvider: NodeProvider,
    writable: Boolean = false,
    mode: CommitMode = CommitMode.AUTO,
) {
    runBlocking { MountLayout(nodeProvider.config).validate(nodeProvider) }
    val options = if (writable) "rw,attr_timeout=0,entry_timeout=0,negative_timeout=0" else "ro"
    // Sync can replace file bytes without a kernel write, including same-size edits.
    val mountOptions = if (writable && mode == CommitMode.MANUAL) "$options,direct_io" else options
    FileSystem(nodeProvider, writable, mode).mount(mountPoint, true, false, arrayOf("-o", mountOptions))
}

internal class FileSystem(
    nodeProvider: NodeProvider,
    writable: Boolean = false,
    mode: CommitMode = CommitMode.AUTO,
) : FuseStubFS() {
    private val layout = MountLayout(nodeProvider.config)
    private val files = FileMutationService(nodeProvider, writable, mode)
    private val mountedAt = Instant.now()
    private val rateLimitReported = AtomicBoolean(false)

    override fun getattr(path: String, stat: FileStat): Int = fuseCall {
        val info = runBlocking { files.lookup(layout.internalPath(path)) } ?: return@fuseCall -ErrorCodes.ENOENT()
        fillStat(path, info, stat)
    }

    override fun fgetattr(path: String?, stat: FileStat, fi: FuseFileInfo): Int = fuseCall {
        fillStat(path, runBlocking { files.lookupHandle(fi.fh.get()) }, stat)
    }

    private fun fillStat(path: String?, info: NodeInfo, stat: FileStat): Int {
        setTime(stat.st_atim, info.timestamps?.accessedAt ?: mountedAt)
        setTime(stat.st_mtim, info.timestamps?.modifiedAt ?: mountedAt)
        setTime(stat.st_ctim, info.timestamps?.changedAt ?: mountedAt)
        setTime(stat.st_birthtime, info.timestamps?.createdAt ?: mountedAt)
        val writing = path != null && runBlocking { files.canWrite(layout.internalPath(path), info.type) }
        val permissions = FileStat.ALL_READ or if (writing) FileStat.ALL_WRITE else 0
        when (info.type) {
            NodeInfo.Type.FILE -> {
                stat.st_mode.set(FileStat.S_IFREG or permissions)
                stat.st_nlink.set(1)
                stat.st_size.set(info.size)
            }
            NodeInfo.Type.DIRECTORY -> {
                stat.st_mode.set(FileStat.S_IFDIR or permissions or FileStat.S_IXUGO)
                stat.st_nlink.set(2)
            }
        }
        return 0
    }

    override fun readdir(path: String?, buf: Pointer, filler: FuseFillDir, offset: Long, fi: FuseFileInfo?): Int = fuseCall {
        if (path == null) return@fuseCall -ErrorCodes.ENOENT()
        val entries = runBlocking { layout.list(files, path) }
        for (name in listOf(".", "..") + entries.map { it.name }) {
            if (filler.apply(buf, name, null, 0) != 0) break
        }
        0
    }

    override fun open(path: String, fi: FuseFileInfo): Int = fuseCall {
        fi.fh.set(runBlocking { files.open(layout.internalPath(path), fi.flags.get()) })
        0
    }

    override fun create(path: String, mode: Long, fi: FuseFileInfo): Int = fuseCall {
        if (!regularFile(mode)) return@fuseCall unsupportedMutation()
        fi.fh.set(runBlocking { files.create(layout.internalPath(path), fi.flags.get()) })
        0
    }

    override fun mknod(path: String, mode: Long, rdev: Long): Int = fuseCall {
        if (!regularFile(mode)) return@fuseCall unsupportedMutation()
        runBlocking {
            val handle = files.create(layout.internalPath(path), OpenFlags.O_WRONLY.intValue())
            try {
                files.flush(handle)
            } finally {
                files.release(handle)
            }
        }
        0
    }

    override fun read(path: String?, buf: Pointer, size: Long, offset: Long, fi: FuseFileInfo): Int = fuseCall {
        val content = runBlocking { files.read(fi.fh.get(), size, offset) }
        buf.put(0, content, 0, content.size)
        content.size
    }

    override fun write(path: String?, buf: Pointer, size: Long, offset: Long, fi: FuseFileInfo): Int = fuseCall {
        require(size >= 0 && offset >= 0) { "Negative write size or offset" }
        if (size > FileMutationService.MAX_FILE_SIZE) return@fuseCall -ErrorCodes.EFBIG()
        val content = ByteArray(size.toInt())
        buf.get(0, content, 0, content.size)
        runBlocking { files.write(fi.fh.get(), content, offset) }
    }

    override fun truncate(path: String, size: Long): Int = fuseCall {
        runBlocking { files.truncate(layout.internalPath(path), size) }
        0
    }

    override fun ftruncate(path: String?, size: Long, fi: FuseFileInfo): Int = fuseCall {
        runBlocking { files.truncateHandle(fi.fh.get(), size) }
        0
    }

    override fun flush(path: String?, fi: FuseFileInfo): Int = fuseCall {
        runBlocking { files.flush(fi.fh.get()) }
        0
    }

    override fun fsync(path: String?, datasync: Int, fi: FuseFileInfo): Int = flush(path, fi)

    override fun release(path: String?, fi: FuseFileInfo): Int = fuseCall {
        runBlocking { files.release(fi.fh.get()) }
        0
    }

    override fun unlink(path: String): Int = fuseCall {
        runBlocking { files.unlink(layout.internalPath(path)) }
        0
    }

    override fun utimens(path: String, timespec: Array<Timespec>): Int = fuseCall {
        require(timespec.size == 2)
        runBlocking { files.setTimes(layout.internalPath(path), requestedTime(timespec[0]), requestedTime(timespec[1])) }
        0
    }

    override fun access(path: String, mask: Int): Int = fuseCall {
        val info = runBlocking { files.lookup(layout.internalPath(path)) } ?: return@fuseCall -ErrorCodes.ENOENT()
        if (mask and 2 != 0 && !runBlocking { files.canWrite(layout.internalPath(path), info.type) }) return@fuseCall -ErrorCodes.EACCES()
        if (mask and 1 != 0 && info.type != NodeInfo.Type.DIRECTORY) return@fuseCall -ErrorCodes.EACCES()
        0
    }

    override fun mkdir(path: String, mode: Long): Int = fuseCall {
        runBlocking { files.mkdir(layout.internalPath(path)) }
        0
    }

    override fun rmdir(path: String): Int = fuseCall {
        runBlocking { files.rmdir(layout.internalPath(path)) }
        0
    }

    // FuseStubFS reports success for several unimplemented mutations. Reject them explicitly.
    override fun rename(oldpath: String, newpath: String): Int = fuseCall {
        runBlocking { files.rename(layout.internalPath(oldpath), layout.internalPath(newpath)) }
        0
    }
    override fun link(oldpath: String, newpath: String): Int = unsupportedMutation()
    override fun symlink(oldpath: String, newpath: String): Int = unsupportedMutation()
    override fun chmod(path: String, mode: Long): Int = unsupportedMutation()
    override fun chown(path: String, uid: Long, gid: Long): Int = unsupportedMutation()
    override fun setxattr(path: String, name: String, value: Pointer, size: Long, flags: Int): Int = unsupportedMutation()
    override fun removexattr(path: String, name: String): Int = unsupportedMutation()

    private fun unsupportedMutation() = if (files.writable) -ErrorCodes.EOPNOTSUPP() else -ErrorCodes.EROFS()
    private fun regularFile(mode: Long) = (mode.toInt() and FileStat.S_IFMT) in listOf(0, FileStat.S_IFREG)

    private fun requestedTime(timestamp: Timespec): Instant? = when (val nanos = timestamp.tv_nsec.longValue()) {
        -1L, 1_073_741_823L -> Instant.now() // UTIME_NOW on macOS and Linux
        -2L, 1_073_741_822L -> null // UTIME_OMIT
        in 0..999_999_999 -> Instant.ofEpochSecond(timestamp.tv_sec.longValue(), nanos)
        else -> throw IllegalArgumentException("Invalid timestamp")
    }

    private fun setTime(timestamp: Timespec?, time: Instant) {
        timestamp?.tv_sec?.set(time.epochSecond)
        timestamp?.tv_nsec?.set(time.nano.toLong())
    }

    private inline fun fuseCall(operation: () -> Int): Int = try {
        operation()
    } catch (cause: FsOperationException) {
        -cause.errorCode
    } catch (_: ReadOnlyFileSystemException) {
        -ErrorCodes.EROFS()
    } catch (_: FileAlreadyExistsException) {
        -ErrorCodes.EEXIST()
    } catch (_: DirectoryNotEmptyException) {
        -ErrorCodes.ENOTEMPTY()
    } catch (_: NoSuchFileException) {
        -ErrorCodes.ENOENT()
    } catch (_: NotDirectoryException) {
        -ErrorCodes.ENOTDIR()
    } catch (_: IsDirectoryException) {
        -ErrorCodes.EISDIR()
    } catch (_: UnauthorizedException) {
        -ErrorCodes.EACCES()
    } catch (_: ForbiddenException) {
        -ErrorCodes.EACCES()
    } catch (_: NotFoundException) {
        -ErrorCodes.ENOENT()
    } catch (_: RateLimitedException) {
        if (rateLimitReported.compareAndSet(false, true)) {
            System.err.println("GitHub API rate limit reached. Retry later or set GITHUB_TOKEN.")
        }
        -ErrorCodes.EIO()
    } catch (cause: HttpFailureException) {
        when (cause.status) {
            409 -> -ErrorCodes.EBUSY()
            422 -> -ErrorCodes.EINVAL()
            else -> -ErrorCodes.EIO()
        }
    } catch (_: GitHubClientException) {
        -ErrorCodes.EIO()
    } catch (_: IOException) {
        -ErrorCodes.EIO()
    } catch (_: UnsupportedOperationException) {
        -ErrorCodes.EOPNOTSUPP()
    } catch (_: IllegalArgumentException) {
        -ErrorCodes.EINVAL()
    }
}
