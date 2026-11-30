package core

import core.configs.FsPath
import core.configs.GitHubFsConfig
import core.entities.NodeInfo
import helpers.resolveGithubPath
import org.scobca.githubclient.GitHubClient
import org.scobca.githubclient.contracts.enums.EntryType
import org.scobca.githubclient.exception.NotFoundException

class NodeProvider(
    private val client: GitHubClient,
    private val config: GitHubFsConfig,
) {
    suspend fun lookup(path: String): NodeInfo? {
        val fsPath = resolveGithubPath(path) ?: return null
        return try {
            when (fsPath) {
                FsPath.Root -> NodeInfo("", NodeInfo.Type.DIRECTORY)

                is FsPath.Repository -> {
                    client.getRepository(config.owner, fsPath.repo)
                    NodeInfo(fsPath.repo, NodeInfo.Type.DIRECTORY)
                }

                is FsPath.Branches -> {
                    client.getRepository(config.owner, fsPath.repo)
                    NodeInfo("branches", NodeInfo.Type.DIRECTORY)
                }

                is FsPath.BranchRoot -> {
                    val exists = client.getBranches(config.owner, fsPath.repo)
                        .any { it.name == fsPath.branch }
                    if (exists) NodeInfo(fsPath.branch, NodeInfo.Type.DIRECTORY) else null
                }

                is FsPath.Content -> {
                    val parentPath = fsPath.path.substringBeforeLast('/', missingDelimiterValue = "")
                    val name = fsPath.path.substringAfterLast('/')
                    val entry = client.getDirectory(
                        config.owner,
                        fsPath.repo,
                        fsPath.branch,
                        parentPath,
                    ).firstOrNull { it.name == name }

                    when (entry?.type) {
                        EntryType.FILE -> NodeInfo(name, NodeInfo.Type.FILE, entry.size)
                        EntryType.DIRECTORY -> NodeInfo(name, NodeInfo.Type.DIRECTORY)
                        else -> null
                    }
                }
            }
        } catch (_: NotFoundException) {
            null
        }
    }

    suspend fun list(path: String): List<NodeInfo> {
        TODO()
    }

    suspend fun readFile(path: String): ByteArray {
        TODO()
    }
}
