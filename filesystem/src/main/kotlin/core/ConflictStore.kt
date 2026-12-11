package core

import core.entities.NodeInfo
import helpers.resolveGithubPath
import core.configs.FsPath

internal data class Conflict(
    val id: Long,
    val base: ByteArray?,
    val local: ByteArray?,
    val remote: ByteArray?,
    val markers: Boolean,
)

/** Read-only snapshots live outside branches so they cannot be staged or shadow tracked files. */
internal class ConflictStore {
    private val records = linkedMapOf<String, Conflict>()
    private var nextId = 1L

    operator fun get(path: String) = records[path]
    fun remove(path: String) = records.remove(path)
    fun unresolved(root: String) = records.keys.any { it.startsWith("$root/") }

    fun add(path: String, base: ByteArray?, local: ByteArray?, remote: ByteArray?, markers: Boolean) {
        records[path] = Conflict(nextId++, base, local, remote, markers)
    }

    private fun directories(): Map<String, String> = records.keys.associate {
        val parts = it.split('/', limit = 5)
        "/${parts[1]}/$NAME/${parts[3]}" to "/${parts[1]}/branches/${parts[3]}"
    }

    private fun snapshots(root: String): Map<String, ByteArray> = buildMap {
        val status = StringBuilder()
        records.forEach { (path, conflict) ->
            if (!path.startsWith("$root/")) return@forEach
            val id = conflict.id
            conflict.base?.let { put("$id.base", it) }
            conflict.local?.let { put("$id.local", it) }
            conflict.remote?.let { put("$id.remote", it) }
            val kind = when {
                conflict.local == null -> "deleted locally"
                conflict.remote == null -> "deleted remotely"
                conflict.base == null -> "both added"
                conflict.markers -> "text conflict"
                else -> "both modified"
            }
            status.appendLine("$id\t$kind\t${path.removePrefix("$root/")}")
        }
        put("status", status.toString().toByteArray())
    }

    fun read(path: String): ByteArray? {
        if ("/$NAME/" !in path) return null
        val root = directories()[path.substringBeforeLast('/')] ?: return null
        return snapshots(root)[path.substringAfterLast('/')]
    }

    fun list(path: String): List<NodeInfo>? {
        if (!path.contains("/$NAME")) return null
        val dirs = directories()
        dirs[path]?.let { root ->
            return snapshots(root).map { (name, bytes) -> NodeInfo(name, NodeInfo.Type.FILE, bytes.size.toLong()) }
        }
        return dirs.keys.filter { it.substringBeforeLast('/') == path }
            .map { NodeInfo(it.substringAfterLast('/'), NodeInfo.Type.DIRECTORY) }.ifEmpty { null }
    }

    fun lookup(path: String): NodeInfo? {
        val name = path.substringAfterLast('/')
        read(path)?.let { return NodeInfo(name, NodeInfo.Type.FILE, it.size.toLong()) }
        return list(path)?.let { NodeInfo(name, NodeInfo.Type.DIRECTORY) }
    }

    fun directory(repo: String): NodeInfo? =
        if (resolveGithubPath(repo) is FsPath.Repository) lookup("$repo/$NAME") else null

    companion object {
        const val NAME = ".ghfs-conflicts"
    }
}
