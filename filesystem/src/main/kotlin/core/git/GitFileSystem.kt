package core.git

import jnr.constants.platform.OpenFlags
import jnr.ffi.Pointer
import ru.serce.jnrfuse.ErrorCodes
import ru.serce.jnrfuse.FuseFillDir
import ru.serce.jnrfuse.FuseStubFS
import ru.serce.jnrfuse.struct.FileStat
import ru.serce.jnrfuse.struct.FuseFileInfo
import ru.serce.jnrfuse.struct.Timespec
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.time.Instant

fun mountGitWorkspace(workspace: GitWorkspace) = GitFileSystem(workspace).mount()

/** Local writes and Git operations use the same mounted files. No callback publishes to GitHub. */
internal class GitFileSystem(private val workspace: GitWorkspace) : FuseStubFS() {
    private val checkout = LazyCheckout(workspace)
    private val handles = mutableMapOf<Long, RandomAccessFile>()
    private var nextHandle = 1L

    fun mount() = mount(workspace.mount, true, false, arrayOf("-o", "rw,attr_timeout=0,entry_timeout=0,negative_timeout=0"))

    override fun getattr(path: String, stat: FileStat): Int = call {
        val file = checkout.path(path)
        val blob = checkout.blob(file)
        if (blob != null) {
            stat.st_mode.set(blob.mode.toInt(8))
            stat.st_size.set(blob.size)
            stat.st_nlink.set(1)
            val time = Instant.ofEpochSecond(InitialIndex.BASE_TIME.toLong())
            times(stat, time, time)
        } else {
            val attrs = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            stat.st_mode.set(Files.getAttribute(file, "unix:mode", NOFOLLOW_LINKS) as Int)
            stat.st_size.set(if (attrs.isSymbolicLink) checkout.readLink(file).size.toLong() else attrs.size())
            stat.st_nlink.set(if (attrs.isDirectory) 2 else 1)
            times(stat, attrs.lastModifiedTime().toInstant(), attrs.lastAccessTime().toInstant())
        }
        stat.st_uid.set(context.uid.get())
        stat.st_gid.set(context.gid.get())
        0
    }

    private fun times(stat: FileStat, modified: Instant, accessed: Instant) {
        fun set(time: Timespec?, value: Instant) {
            time?.tv_sec?.set(value.epochSecond)
            time?.tv_nsec?.set(value.nano.toLong())
        }
        set(stat.st_mtim, modified)
        set(stat.st_ctim, modified)
        set(stat.st_birthtime, modified)
        set(stat.st_atim, accessed)
    }

    override fun readdir(path: String?, buf: Pointer, filler: FuseFillDir, offset: Long, fi: FuseFileInfo?): Int = call {
        val dir = checkout.path(requireNotNull(path))
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) throw NotDirectoryException(path)
        Files.newDirectoryStream(dir).use { stream ->
            val names = listOf(".", "..") + stream.map { it.fileName.toString() }.sorted()
            for (i in offset.toInt() until names.size) {
                if (filler.apply(buf, names[i], null, i + 1L) != 0) break
            }
        }
        0
    }

    override fun open(path: String, fi: FuseFileInfo): Int = call {
        val flags = fi.flags.get()
        val writing = flags and OpenFlags.O_ACCMODE.intValue() != OpenFlags.O_RDONLY.intValue()
        val truncate = writing && flags and OpenFlags.O_TRUNC.intValue() != 0
        val file = checkout.hydrate(checkout.path(path), truncate)
        if (!Files.exists(file, NOFOLLOW_LINKS)) throw NoSuchFileException(path)
        if (Files.isDirectory(file, NOFOLLOW_LINKS)) return@call -ErrorCodes.EISDIR()
        val handle = RandomAccessFile(file.toFile(), if (writing) "rw" else "r")
        if (truncate) handle.setLength(0)
        fi.fh.set(nextHandle)
        handles[nextHandle++] = handle
        0
    }

    private fun createFile(path: String, mode: Long) {
        val file = Files.createFile(checkout.path(path))
        Files.setAttribute(file, "unix:mode", mode.toInt() and 511, NOFOLLOW_LINKS)
    }

    override fun create(path: String, mode: Long, fi: FuseFileInfo): Int = call {
        createFile(path, mode)
        open(path, fi)
    }

    override fun mknod(path: String, mode: Long, rdev: Long): Int = call {
        if (mode.toInt() and FileStat.S_IFMT != FileStat.S_IFREG) return@call -ErrorCodes.EOPNOTSUPP()
        createFile(path, mode)
        0
    }

    override fun read(path: String?, buf: Pointer, size: Long, offset: Long, fi: FuseFileInfo): Int = call {
        val handle = handles[fi.fh.get()] ?: return@call -ErrorCodes.EBADF()
        val bytes = ByteArray(size.toInt())
        handle.seek(offset)
        val count = handle.read(bytes).coerceAtLeast(0)
        buf.put(0, bytes, 0, count)
        count
    }

    override fun write(path: String?, buf: Pointer, size: Long, offset: Long, fi: FuseFileInfo): Int = call {
        val handle = handles[fi.fh.get()] ?: return@call -ErrorCodes.EBADF()
        val bytes = ByteArray(size.toInt())
        buf.get(0, bytes, 0, bytes.size)
        handle.seek(offset)
        handle.write(bytes)
        bytes.size
    }

    override fun release(path: String?, fi: FuseFileInfo): Int = call {
        handles.remove(fi.fh.get())?.close()
        0
    }

    override fun fsync(path: String?, datasync: Int, fi: FuseFileInfo): Int = call {
        handles[fi.fh.get()]?.channel?.force(datasync == 0) ?: return@call -ErrorCodes.EBADF()
        0
    }

    override fun truncate(path: String, size: Long): Int = call {
        val file = checkout.hydrate(checkout.path(path), size == 0L)
        if (!Files.exists(file)) throw NoSuchFileException(path)
        RandomAccessFile(file.toFile(), "rw").use { it.setLength(size) }
        0
    }

    override fun ftruncate(path: String?, size: Long, fi: FuseFileInfo): Int = call {
        handles[fi.fh.get()]?.setLength(size) ?: return@call -ErrorCodes.EBADF()
        0
    }

    override fun mkdir(path: String, mode: Long): Int = call {
        Files.createDirectory(checkout.path(path))
        0
    }

    override fun unlink(path: String): Int = call {
        val file = checkout.path(path)
        if (Files.isDirectory(file, NOFOLLOW_LINKS)) return@call -ErrorCodes.EISDIR()
        Files.delete(file)
        0
    }

    override fun rmdir(path: String): Int = call {
        val dir = checkout.path(path)
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) throw NotDirectoryException(path)
        Files.delete(dir)
        0
    }

    override fun rename(oldpath: String, newpath: String): Int = call {
        Files.move(checkout.path(oldpath), checkout.path(newpath), StandardCopyOption.ATOMIC_MOVE)
        0
    }

    override fun chmod(path: String, mode: Long): Int = call {
        val file = checkout.hydrate(checkout.path(path))
        Files.setAttribute(file, "unix:mode", mode.toInt() and 511, NOFOLLOW_LINKS)
        0
    }

    override fun symlink(oldpath: String, newpath: String): Int = call {
        checkout.link(oldpath, checkout.path(newpath))
        0
    }

    override fun readlink(path: String, buf: Pointer, size: Long): Int = call {
        val target = checkout.readLink(checkout.path(path))
        val n = minOf(target.size, size.toInt() - 1)
        buf.put(0, target, 0, n)
        buf.putByte(n.toLong(), 0)
        0
    }

    override fun link(oldpath: String, newpath: String): Int = call {
        Files.createLink(checkout.path(newpath), checkout.hydrate(checkout.path(oldpath)))
        0
    }

    override fun utimens(path: String, timespec: Array<Timespec>): Int = call {
        fun fileTime(t: Timespec): FileTime? = when (val nanos = t.tv_nsec.longValue()) {
            -1L, 1_073_741_823L -> FileTime.from(Instant.now())
            -2L, 1_073_741_822L -> null
            else -> FileTime.from(Instant.ofEpochSecond(t.tv_sec.longValue(), nanos))
        }
        val file = checkout.hydrate(checkout.path(path))
        Files.getFileAttributeView(file, BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
            .setTimes(fileTime(timespec[1]), fileTime(timespec[0]), null)
        0
    }

    override fun chown(path: String, uid: Long, gid: Long): Int = -ErrorCodes.EOPNOTSUPP()
    override fun setxattr(path: String, name: String, value: Pointer, size: Long, flags: Int) = -ErrorCodes.EOPNOTSUPP()
    override fun removexattr(path: String, name: String) = -ErrorCodes.EOPNOTSUPP()

    private inline fun call(operation: () -> Int): Int = synchronized(this) {
        try {
            operation()
        } catch (_: NoSuchFileException) {
            -ErrorCodes.ENOENT()
        } catch (_: FileAlreadyExistsException) {
            -ErrorCodes.EEXIST()
        } catch (_: DirectoryNotEmptyException) {
            -ErrorCodes.ENOTEMPTY()
        } catch (_: NotDirectoryException) {
            -ErrorCodes.ENOTDIR()
        } catch (_: AccessDeniedException) {
            -ErrorCodes.EACCES()
        } catch (_: IllegalArgumentException) {
            -ErrorCodes.EINVAL()
        } catch (e: IOException) {
            System.err.println("Git workspace: ${e.message}")
            -ErrorCodes.EIO()
        }
    }
}
