import core.IsDirectoryException
import core.NodeProvider
import core.entities.NodeInfo
import jnr.ffi.Pointer
import kotlinx.coroutines.runBlocking
import org.scobca.githubclient.exception.ForbiddenException
import org.scobca.githubclient.exception.GitHubClientException
import org.scobca.githubclient.exception.RateLimitedException
import org.scobca.githubclient.exception.UnauthorizedException
import ru.serce.jnrfuse.ErrorCodes
import ru.serce.jnrfuse.FuseFillDir
import ru.serce.jnrfuse.FuseStubFS
import ru.serce.jnrfuse.struct.FileStat
import ru.serce.jnrfuse.struct.FuseFileInfo
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

fun mountFileSystem(
    mountPoint: Path,
    nodeProvider: NodeProvider,
) {
    FileSystem(nodeProvider)
        .mount(mountPoint, true, false, arrayOf("-o", "ro"))
}

internal class FileSystem(
    private val nodeProvider: NodeProvider,
) : FuseStubFS() {
    private val mountedAt = Instant.now()
    private val rateLimitReported = AtomicBoolean(false)

    private fun rateLimitError(): Int {
        if (rateLimitReported.compareAndSet(false, true)) {
            System.err.println("GitHub API rate limit reached. Retry later or set GITHUB_TOKEN.")
        }
        return -ErrorCodes.EIO()
    }

    override fun getattr(path: String, stat: FileStat): Int {
        val info = try {
            runBlocking { nodeProvider.lookup(path) }
        } catch (_: UnauthorizedException) {
            return -ErrorCodes.EACCES()
        } catch (_: ForbiddenException) {
            return -ErrorCodes.EACCES()
        } catch (_: RateLimitedException) {
            return rateLimitError()
        } catch (_: GitHubClientException) {
            return -ErrorCodes.EIO()
        } ?: return -ErrorCodes.ENOENT()

        for (timestamp in listOfNotNull(stat.st_atim, stat.st_mtim, stat.st_ctim, stat.st_birthtime)) {
            timestamp.tv_sec.set(mountedAt.epochSecond)
            timestamp.tv_nsec.set(mountedAt.nano.toLong())
        }

        return when (info.type) {
            NodeInfo.Type.FILE -> {
                stat.st_mode.set(FileStat.S_IFREG or FileStat.ALL_READ)
                stat.st_nlink.set(1)
                stat.st_size.set(info.size)
                0
            }

            NodeInfo.Type.DIRECTORY -> {
                stat.st_mode.set(FileStat.S_IFDIR or FileStat.ALL_READ or FileStat.S_IXUGO)
                stat.st_nlink.set(2)
                0
            }
        }
    }

    override fun readdir(
        path: String,
        buf: Pointer,
        filler: FuseFillDir,
        offset: Long,
        fi: FuseFileInfo?
    ): Int {
        val entries = try {
            runBlocking { nodeProvider.list(path) }
        } catch (_: NoSuchFileException) {
            return -ErrorCodes.ENOENT()
        } catch (_: NotDirectoryException) {
            return -ErrorCodes.ENOTDIR()
        } catch (_: UnauthorizedException) {
            return -ErrorCodes.EACCES()
        } catch (_: ForbiddenException) {
            return -ErrorCodes.EACCES()
        } catch (_: RateLimitedException) {
            return rateLimitError()
        } catch (_: GitHubClientException) {
            return -ErrorCodes.EIO()
        }

        for (name in listOf(".", "..") + entries.map { it.name }) {
            if (filler.apply(buf, name, null, 0) != 0) break
        }
        return 0
    }

    override fun open(path: String, fi: FuseFileInfo): Int {
        val info = try {
            runBlocking { nodeProvider.lookup(path) }
        } catch (_: UnauthorizedException) {
            return -ErrorCodes.EACCES()
        } catch (_: ForbiddenException) {
            return -ErrorCodes.EACCES()
        } catch (_: RateLimitedException) {
            return rateLimitError()
        } catch (_: GitHubClientException) {
            return -ErrorCodes.EIO()
        } ?: return -ErrorCodes.ENOENT()

        return if (info.type == NodeInfo.Type.FILE) 0 else -ErrorCodes.EISDIR()
    }

    override fun read(
        path: String,
        buf: Pointer,
        size: Long,
        offset: Long,
        fi: FuseFileInfo
    ): Int {
        if (size < 0 || offset < 0) return -ErrorCodes.EINVAL()
        if (size == 0L) return 0

        val content = try {
            runBlocking { nodeProvider.readFile(path) }
        } catch (_: NoSuchFileException) {
            return -ErrorCodes.ENOENT()
        } catch (_: IsDirectoryException) {
            return -ErrorCodes.EISDIR()
        } catch (_: UnauthorizedException) {
            return -ErrorCodes.EACCES()
        } catch (_: ForbiddenException) {
            return -ErrorCodes.EACCES()
        } catch (_: RateLimitedException) {
            return rateLimitError()
        } catch (_: GitHubClientException) {
            return -ErrorCodes.EIO()
        }

        if (offset >= content.size) return 0

        val count = minOf(size, content.size.toLong() - offset).toInt()
        buf.put(0, content, offset.toInt(), count)
        return count
    }
}
