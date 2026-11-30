package core

import core.entities.DirectoryNode
import core.entities.Node
import ru.serce.jnrfuse.ErrorCodes
import validators.NameValidator.validateFileName
import validators.PathValidator.validatePath

class MemoryModel {
    private val root = DirectoryNode("")

    @Synchronized
    fun addNode(path: String, node: Node): Int {
        validatePath(path).let { res -> if (res != 0) return res }

        val parts = path.drop(1).split('/')
        parts.forEach { part ->
            validateFileName(part).let { res -> if (res != 0) return res }
        }

        if (node.name != parts.last()) return -ErrorCodes.EINVAL()

        var parent = root
        parts.dropLast(1).forEach { part ->
            val child = parent.children[part] ?: return -ErrorCodes.ENOENT()
            parent = child as? DirectoryNode ?: return -ErrorCodes.ENOTDIR()
        }

        if (node.name in parent.children) return -ErrorCodes.EEXIST()
        parent.add(node)

        return 0
    }
}
