package core

import core.configs.GitHubFsConfig
import core.configs.MountMetadata
import core.entities.NodeInfo
import java.nio.file.NoSuchFileException

/** Map mount-relative paths to the owner-wide namespace used by the mutation service. */
internal class MountLayout(private val config: GitHubFsConfig) {
    private val conflicts = ".ghfs-conflicts"
    private val reserved = setOf(MountMetadata.FILE_NAME, FileMutationService.SYNC_FILE, conflicts)
    private val sync = "/${FileMutationService.SYNC_FILE}"

    fun internalPath(path: String): String {
        val repo = config.repository ?: return path
        return when {
            path == "/" -> config.root
            path == MountMetadata.PATH -> path
            path == sync -> "/$repo$sync"
            path == "/$conflicts" || path.startsWith("/$conflicts/") -> "/$repo$path"
            path.startsWith("${MountMetadata.PATH}/") || path.startsWith("$sync/") -> throw NoSuchFileException(path)
            else -> config.root + path
        }
    }

    suspend fun validate(provider: NodeProvider) {
        if (config.repository == null) return
        require(provider.lookup(config.root) != null) { "Repository or branch not found: ${config.owner}${config.root}" }
        if (config.branch != null) {
            for (name in reserved) {
                require(provider.lookup("${config.root}/$name") == null) {
                    "Branch root contains reserved name '$name'. Mount the repository without --branch."
                }
            }
        }
    }

    suspend fun list(files: FileMutationService, path: String): List<NodeInfo> {
        val entries = files.list(internalPath(path))
        if (path != "/" || config.repository == null) return entries
        val metadata = requireNotNull(files.lookup(MountMetadata.PATH))
        if (config.branch == null) return listOf(metadata) + entries
        val snapshots = files.lookup(internalPath("/$conflicts"))
        return listOfNotNull(metadata, snapshots) + entries.filterNot { it.name in reserved }
    }
}
