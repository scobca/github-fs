package core

import core.entities.DirectoryNode
import core.entities.Node
import ru.serce.jnrfuse.ErrorCodes
import validators.NameValidator.validateFileName
import validators.PathValidator.validatePath

object MemoryModel {
    private val root = DirectoryNode("")

    @Synchronized
    fun findNode(path: String): Node? {
        if (path == "/") return root

        validatePath(path).let { res -> if (res != 0) return null }

        val parts = path.drop(1).split('/')
        var parent = root
        parts.forEachIndexed { idx, part ->
            val child = parent.children[part] ?: return null

            if (idx == parts.lastIndex) {
                return child
            } else {
                parent = child as? DirectoryNode ?: return null
            }
        }

        return parent
    }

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
