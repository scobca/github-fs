package core

import core.configs.cache.CachePreferences.CACHE_TTL_NANOS
import core.configs.FsPath
import core.configs.GitHubFsConfig
import core.configs.MountMetadata
import core.configs.cache.DirectoryKey
import core.configs.cache.FileKey
import core.configs.cache.TimedValue
import core.entities.NodeInfo
import helpers.encodeBranchName
import helpers.resolveGithubPath
import kotlinx.coroutines.sync.Mutex
import org.scobca.githubclient.GitHubClient
import org.scobca.githubclient.contracts.Branch
import org.scobca.githubclient.contracts.Repository
import org.scobca.githubclient.contracts.RepositoryEntry
import org.scobca.githubclient.contracts.enums.EntryType
import org.scobca.githubclient.exception.NotFoundException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException

class NodeProvider(
    private val client: GitHubClient,
    private val config: GitHubFsConfig,
) {
    private val metadataContent = MountMetadata(config.owner).toJson().toByteArray(Charsets.UTF_8)
    private val metadataInfo = NodeInfo(MountMetadata.FILE_NAME, NodeInfo.Type.FILE, metadataContent.size.toLong())
    private val cacheMutex = Mutex()
    private val fileCacheMutex = Mutex()
    private val repositoryCache = mutableMapOf<String, TimedValue<List<Repository>>>()
    private val branchCache = mutableMapOf<String, TimedValue<List<Branch>>>()
    private val directoryCache = mutableMapOf<DirectoryKey, TimedValue<List<RepositoryEntry>>>()
    private val fileCache = mutableMapOf<FileKey, TimedValue<ByteArray>>()

    suspend fun lookup(path: String): NodeInfo? {
        val fsPath = resolveGithubPath(path) ?: return null
        return try {
            when (fsPath) {
                FsPath.Root -> NodeInfo("", NodeInfo.Type.DIRECTORY)

                FsPath.Metadata -> metadataInfo

                is FsPath.Repository -> {
                    if (repositories().any { it.name == fsPath.repo }) {
                        NodeInfo(fsPath.repo, NodeInfo.Type.DIRECTORY)
                    } else null
                }

                is FsPath.Branches -> {
                    if (repositories().any { it.name == fsPath.repo }) {
                        NodeInfo("branches", NodeInfo.Type.DIRECTORY)
                    } else null
                }

                is FsPath.BranchRoot -> {
                    val exists = branches(fsPath.repo)
                        .any { it.name == fsPath.branch }
                    if (exists) NodeInfo(fsPath.branch, NodeInfo.Type.DIRECTORY) else null
                }

                is FsPath.Content -> {
                    val parentPath = fsPath.path.substringBeforeLast('/', missingDelimiterValue = "")
                    val name = fsPath.path.substringAfterLast('/')
                    val entry = directory(fsPath.repo, fsPath.branch, parentPath)
                        .firstOrNull { it.name == name }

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
                    listOf(metadataInfo) + repositories()
                        .map { NodeInfo(it.name, NodeInfo.Type.DIRECTORY) }

                FsPath.Metadata -> throw NotDirectoryException(path)

                is FsPath.Repository -> {
                    if (repositories().none { it.name == fsPath.repo }) throw NoSuchFileException(path)
                    listOf(NodeInfo("branches", NodeInfo.Type.DIRECTORY))
                }

                is FsPath.Branches ->
                    branches(fsPath.repo)
                        .map { NodeInfo(encodeBranchName(it.name), NodeInfo.Type.DIRECTORY) }

                is FsPath.BranchRoot -> {
                    val branchExists = branches(fsPath.repo)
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
        directory(repo, branch, path).mapNotNull { entry ->
            when (entry.type) {
                EntryType.FILE -> NodeInfo(entry.name, NodeInfo.Type.FILE, entry.size)
                EntryType.DIRECTORY -> NodeInfo(entry.name, NodeInfo.Type.DIRECTORY)
                else -> null
            }
        }

    private suspend fun repositories(): List<Repository> =
        cached(repositoryCache, config.owner) { client.getRepositories(config.owner) }

    private suspend fun branches(repo: String): List<Branch> =
        cached(branchCache, repo) { client.getBranches(config.owner, repo) }

    private suspend fun directory(repo: String, branch: String, path: String): List<RepositoryEntry> =
        cached(directoryCache, DirectoryKey(repo, branch, path)) {
            client.getDirectory(config.owner, repo, branch, path)
        }

    private suspend fun <K, V> cached(
        cache: MutableMap<K, TimedValue<V>>,
        key: K,
        mutex: Mutex = cacheMutex,
        load: suspend () -> V,
    ): V {
        mutex.lock()
        try {
            val previous = cache[key]
            if (previous != null && System.nanoTime() < previous.expiresAtNanos) return previous.value
            val value = load()
            cache[key] = TimedValue(value, System.nanoTime() + CACHE_TTL_NANOS)
            return value
        } finally {
            mutex.unlock()
        }
    }

    suspend fun readFile(path: String): ByteArray {
        val fsPath = resolveGithubPath(path) ?: throw NoSuchFileException(path)
        if (fsPath == FsPath.Metadata) return metadataContent.copyOf()
        if (fsPath !is FsPath.Content) throw IsDirectoryException(path)

        val key = FileKey(fsPath.repo, fsPath.branch, fsPath.path)
        return cached(fileCache, key, fileCacheMutex) {
            val info = lookup(path) ?: throw NoSuchFileException(path)
            if (info.type != NodeInfo.Type.FILE) throw IsDirectoryException(path)
            try {
                client.getFile(config.owner, fsPath.repo, fsPath.branch, fsPath.path)
            } catch (_: NotFoundException) {
                throw NoSuchFileException(path)
            }
        }
    }
}
