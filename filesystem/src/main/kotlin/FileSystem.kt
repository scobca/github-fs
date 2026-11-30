import core.MemoryModel
import core.NodeProvider
import core.configs.GitHubFsConfig
import core.entities.DirectoryNode
import core.entities.FileNode
import core.entities.Node
import jnr.ffi.Pointer
import ru.serce.jnrfuse.ErrorCodes
import ru.serce.jnrfuse.FuseFillDir
import ru.serce.jnrfuse.FuseStubFS
import ru.serce.jnrfuse.struct.FileStat
import ru.serce.jnrfuse.struct.FuseFileInfo
import java.nio.file.Path

fun mountFileSystem(
    mountPoint: Path,
    memoryModel: MemoryModel,
    config: GitHubFsConfig,
    nodeProvider: NodeProvider
) {
    FileSystem(memoryModel, config, nodeProvider)
        .mount(mountPoint, true, false, arrayOf("-o", "ro"))
}

internal class FileSystem(
    private val memoryModel: MemoryModel,
    val config: GitHubFsConfig,
    val nodeProvider: NodeProvider,
) : FuseStubFS() {

    override fun getattr(path: String, stat: FileStat): Int {
        val node: Node = memoryModel.findNode(path) ?: return -ErrorCodes.ENOENT()

        return when (node) {
            is FileNode -> {
                stat.st_mode.set(FileStat.S_IFREG or FileStat.ALL_READ)
                stat.st_nlink.set(1)
                stat.st_size.set(node.size)
                0
            }

            is DirectoryNode -> {
                stat.st_mode.set(FileStat.S_IFDIR or FileStat.ALL_READ or FileStat.S_IXUGO)
                stat.st_nlink.set(2 + node.children.values.count { it is DirectoryNode })
                0
            }

            else -> -ErrorCodes.EINVAL()
        }
    }

    override fun readdir(
        path: String,
        buf: Pointer,
        filler: FuseFillDir,
        offset: Long,
        fi: FuseFileInfo?
    ): Int {
        val node = memoryModel.findNode(path) ?: return -ErrorCodes.ENOENT()

        for (name in listOf(".", "..").plus((node as? DirectoryNode ?: return -ErrorCodes.ENOTDIR()).children.keys)) {
            if (filler.apply(buf, name, null, 0) != 0) break
        }

        return 0
    }

    override fun open(path: String, fi: FuseFileInfo): Int {
        val node = memoryModel.findNode(path) ?: return -ErrorCodes.ENOENT()

        return when (node) {
            is FileNode -> {
                0
            }

            is DirectoryNode -> {
                -ErrorCodes.EISDIR()
            }

            else -> -ErrorCodes.EINVAL()
        }
    }

    override fun read(
        path: String,
        buf: Pointer,
        size: Long,
        offset: Long,
        fi: FuseFileInfo
    ): Int {
        val node = memoryModel.findNode(path) ?: return -ErrorCodes.ENOENT()

        if (size < 0 || offset < 0) return -ErrorCodes.EINVAL()

        val content = (node as? FileNode)?.content
            ?: return if (node is DirectoryNode) -ErrorCodes.EISDIR() else -ErrorCodes.ENOENT()

        if (offset >= content.size) return 0

        val count = minOf(size, content.size.toLong() - offset).toInt()
        buf.put(0, content, offset.toInt(), count)
        return count
    }
}