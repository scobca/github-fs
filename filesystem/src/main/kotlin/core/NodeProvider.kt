package core

import core.configs.FsPath
import core.configs.GitHubFsConfig
import core.entities.NodeInfo
import helpers.resolveGithubPath
import org.scobca.githubclient.GitHubClient
import org.scobca.githubclient.contracts.enums.EntryType
import org.scobca.githubclient.exception.NotFoundException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException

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
        val fsPath = resolveGithubPath(path) ?: throw NoSuchFileException(path)

        return try {
            when (fsPath) {
                FsPath.Root ->
                    client.getRepositories(config.owner)
                        .map { NodeInfo(it.name, NodeInfo.Type.DIRECTORY) }

                is FsPath.Repository -> {
                    client.getRepository(config.owner, fsPath.repo)
                    listOf(NodeInfo("branches", NodeInfo.Type.DIRECTORY))
                }

                is FsPath.Branches ->
                    client.getBranches(config.owner, fsPath.repo)
                        .map { NodeInfo(it.name, NodeInfo.Type.DIRECTORY) }

                is FsPath.BranchRoot -> {
                    val branchExists = client.getBranches(config.owner, fsPath.repo)
                        .any { it.name == fsPath.branch }
                    if (!branchExists) throw NoSuchFileException(path)
                    directoryEntries(fsPath.repo, fsPath.branch, "")
                }

                is FsPath.Content -> {
                    val info = lookup(path) ?: throw NoSuchFileException(path)
                    if (info.type != NodeInfo.Type.DIRECTORY) throw NotDirectoryException(path)
                    directoryEntries(fsPath.repo, fsPath.branch, fsPath.path)
                }
            }
        } catch (_: NotFoundException) {
            throw NoSuchFileException(path)
        }
    }

    private suspend fun directoryEntries(repo: String, branch: String, path: String): List<NodeInfo> =
        client.getDirectory(config.owner, repo, branch, path).mapNotNull { entry ->
            when (entry.type) {
                EntryType.FILE -> NodeInfo(entry.name, NodeInfo.Type.FILE, entry.size)
                EntryType.DIRECTORY -> NodeInfo(entry.name, NodeInfo.Type.DIRECTORY)
                else -> null
            }
        }

    suspend fun readFile(path: String): ByteArray {
        TODO()
    }
}
