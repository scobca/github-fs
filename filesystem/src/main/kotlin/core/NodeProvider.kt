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
import kotlinx.coroutines.sync.withLock
import org.scobca.githubclient.FileChange
import org.scobca.githubclient.blobSha
import org.scobca.githubclient.GitHubClient
import org.scobca.githubclient.contracts.Branch
import org.scobca.githubclient.contracts.Repository
import org.scobca.githubclient.contracts.RepositoryEntry
import org.scobca.githubclient.contracts.enums.EntryType
import org.scobca.githubclient.exception.NotFoundException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.ReadOnlyFileSystemException
import java.io.IOException

class NodeProvider(
    private val client: GitHubClient,
    internal val config: GitHubFsConfig,
) {
    private val metadataContent = MountMetadata(config.owner, config.repository, config.branch).toJson().toByteArray(Charsets.UTF_8)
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
                    if (hasRepository(fsPath.repo)) {
                        NodeInfo(fsPath.repo, NodeInfo.Type.DIRECTORY)
                    } else null
                }

                is FsPath.Branches -> {
                    if (hasRepository(fsPath.repo)) {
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
                    if (!hasRepository(fsPath.repo)) throw NoSuchFileException(path)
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

    private suspend fun hasRepository(name: String) =
        repositories().any { it.name.equals(name, ignoreCase = config.repository != null) }

    private suspend fun repositories(): List<Repository> =
        cached(repositoryCache, config.owner) {
            val repo = config.repository
            if (repo == null) client.getRepositories(config.owner)
            else listOf(client.getRepository(config.owner, repo))
        }

    private suspend fun branches(repo: String): List<Branch> =
        cached(branchCache, repo) {
            val branch = config.branch
            if (branch == null) client.getBranches(config.owner, repo)
            else listOf(client.getBranch(config.owner, repo, branch))
        }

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

    suspend fun blob(repo: String, sha: String): ByteArray {
        val content = client.getBlob(config.owner, repo, sha)
        if (blobSha(content) != sha) throw IOException("GitHub returned unexpected blob contents for $sha")
        return content
    }

    suspend fun invalidate(path: String) = invalidateAfterMutation(resolveGithubPath(path) as FsPath.Content)

    suspend fun commitFiles(branch: FsPath.BranchRoot, changes: Map<String, FileChange>): Map<String, String> {
        val saved = client.commitFiles(config.owner, branch.repo, branch.branch, changes)
        for ((path, change) in changes) {
            invalidateAfterMutation(FsPath.Content(branch.repo, branch.branch, path), change.content)
        }
        return saved
    }

    suspend fun createFile(path: String, content: ByteArray): RepositoryEntry {
        val target = resolveGithubPath(path) as? FsPath.Content ?: throw ReadOnlyFileSystemException()
        val entry = client.createFile(config.owner, target.repo, target.branch, target.path, content, "Create ${target.path}")
        invalidateAfterMutation(target, content)
        return entry
    }

    suspend fun updateFile(path: String, content: ByteArray, fileSha: String): RepositoryEntry {
        val target = resolveGithubPath(path) as? FsPath.Content ?: throw ReadOnlyFileSystemException()
        val entry = client.updateFile(config.owner, target.repo, target.branch, target.path, content, fileSha, "Update ${target.path}")
        invalidateAfterMutation(target, content)
        return entry
    }

    suspend fun deleteFile(path: String, fileSha: String? = null) {
        val target = resolveGithubPath(path) as? FsPath.Content ?: throw ReadOnlyFileSystemException()
        val parent = target.path.substringBeforeLast('/', missingDelimiterValue = "")
        val name = target.path.substringAfterLast('/')
        val entry = directory(target.repo, target.branch, parent).firstOrNull { it.name == name }
            ?: throw NoSuchFileException(path)
        when (entry.type) {
            EntryType.DIRECTORY -> throw IsDirectoryException(path)
            EntryType.FILE -> Unit
            else -> throw UnsupportedOperationException("Only regular files can be deleted")
        }
        val sha = (fileSha ?: entry.sha)?.takeIf { it.isNotBlank() } ?: throw IOException("GitHub omitted the blob SHA for '$path'")
        client.deleteFile(config.owner, target.repo, target.branch, target.path, sha, "Delete ${target.path}")
        invalidateAfterMutation(target)
    }

    suspend fun fileEntry(path: String): RepositoryEntry {
        val target = resolveGithubPath(path) as? FsPath.Content ?: throw ReadOnlyFileSystemException()
        val parent = target.path.substringBeforeLast('/', missingDelimiterValue = "")
        val entry = directory(target.repo, target.branch, parent).firstOrNull { it.name == target.path.substringAfterLast('/') }
            ?: throw NoSuchFileException(path)
        if (entry.type == EntryType.DIRECTORY) throw IsDirectoryException(path)
        if (entry.type != EntryType.FILE) throw UnsupportedOperationException("Only regular files can be renamed")
        return entry
    }

    suspend fun renameFile(path: String, newPath: String, fileSha: String?, destinationSha: String?): RepositoryEntry {
        val source = resolveGithubPath(path) as? FsPath.Content ?: throw ReadOnlyFileSystemException()
        val target = resolveGithubPath(newPath) as? FsPath.Content ?: throw ReadOnlyFileSystemException()
        require(source.repo == target.repo && source.branch == target.branch) { "Files must belong to the same repository and branch" }
        val sha = (fileSha ?: fileEntry(path).sha)?.takeIf { it.isNotBlank() }
            ?: throw IOException("GitHub omitted the blob SHA for '$path'")
        val entry = client.renameFile(config.owner, source.repo, source.branch, source.path, target.path, sha,
            "Rename ${source.path} to ${target.path}", destinationSha)
        invalidateAfterMutation(source)
        invalidateAfterMutation(target)
        return entry
    }

    private suspend fun invalidateAfterMutation(target: FsPath.Content, content: ByteArray? = null) {
        // readFile acquires these locks in the same order.
        fileCacheMutex.withLock {
            cacheMutex.withLock {
                directoryCache.keys.removeAll { it.repo == target.repo && it.branch == target.branch }
                branchCache.remove(target.repo)
                val key = FileKey(target.repo, target.branch, target.path)
                fileCache.remove(key)
                if (content != null) {
                    fileCache[key] = TimedValue(content.copyOf(), System.nanoTime() + CACHE_TTL_NANOS)
                }
            }
        }
    }
}
