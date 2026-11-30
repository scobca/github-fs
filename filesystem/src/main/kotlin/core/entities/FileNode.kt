package core.entities

import helpers.sha256

class FileNode(
    override val name: String,
    val content: ByteArray,
): Node {
    val size: Long get() = content.size.toLong()
    val sha: ByteArray get() = content.sha256()
}