package core

import org.scobca.githubclient.FileChange
import org.scobca.githubclient.blobSha
import org.scobca.githubclient.GitHubClient
import org.scobca.githubclient.contracts.Branch
import org.scobca.githubclient.contracts.Issue
import org.scobca.githubclient.contracts.Repository
import org.scobca.githubclient.contracts.RepositoryEntry
import org.scobca.githubclient.contracts.enums.EntryType
import org.scobca.githubclient.contracts.enums.IssueState
import org.scobca.githubclient.exception.ChangedFilesException
import org.scobca.githubclient.exception.HttpFailureException
import org.scobca.githubclient.exception.NotFoundException

internal class InMemoryGitHubClient : GitHubClient {
    data class Revision(val content: ByteArray, val sha: String)
    data class Mutation(val branch: String, val path: String, val content: ByteArray, val sha: String?)
    private val blobs = mutableMapOf<String, ByteArray>()
    val files = linkedMapOf<Pair<String, String>, Revision>()
    val creations = mutableListOf<Mutation>()
    val updates = mutableListOf<Mutation>()
    val deletions = mutableListOf<Mutation>()
    data class Rename(val branch: String, val path: String, val newPath: String)
    val renames = mutableListOf<Rename>()
    var renameFailure: RuntimeException? = null
    var createFailure: RuntimeException? = null
    var deleteFailure: RuntimeException? = null
    var createAttempts = 0
    var fileRequests = 0

    init {
        put("main", "existing.txt", "original".toByteArray())
        put("main", "dir/keep.txt", "keep".toByteArray())
    }

    fun put(branch: String, path: String, content: ByteArray): Revision =
        Revision(content.copyOf(), blobSha(content)).also {
            files[branch to path] = it
            blobs[it.sha] = it.content
        }

    override suspend fun getBlob(owner: String, repository: String, sha: String) = blobs.getValue(sha).copyOf()

    override suspend fun getRepositories(owner: String) = listOf(Repository("repo", "$owner/repo", null, "main"))
    override suspend fun getRepository(owner: String, name: String) = Repository(name, "$owner/$name", null, "main")
    override suspend fun getBranches(owner: String, repository: String) = listOf(Branch("main", "commit"), Branch("feat/slash", "commit"))

    override suspend fun getDirectory(owner: String, repository: String, ref: String, path: String): List<RepositoryEntry> {
        val prefix = if (path.isEmpty()) "" else "$path/"
        val entries = files.filterKeys { it.first == ref && it.second.startsWith(prefix) }
        if (path.isNotEmpty() && entries.isEmpty()) throw NotFoundException()
        return entries.map { (key, value) ->
            val suffix = key.second.removePrefix(prefix)
            val name = suffix.substringBefore('/')
            if ('/' in suffix) RepositoryEntry(name, prefix + name, EntryType.DIRECTORY, 0, "tree-sha")
            else RepositoryEntry(name, key.second, EntryType.FILE, value.content.size.toLong(), value.sha)
        }.distinctBy { it.name }
    }

    override suspend fun getFile(owner: String, repository: String, ref: String, path: String): ByteArray {
        fileRequests++
        return files[ref to path]?.content?.copyOf() ?: throw NotFoundException()
    }

    override suspend fun createFile(owner: String, repository: String, branch: String, path: String, content: ByteArray, message: String): RepositoryEntry {
        check(owner == "owner" && repository == "repo")
        createAttempts++
        createFailure?.let { throw it }
        if (files.containsKey(branch to path)) throw HttpFailureException(422, "File already exists")
        val file = put(branch, path, content)
        creations += Mutation(branch, path, content.copyOf(), null)
        return RepositoryEntry(path.substringAfterLast('/'), path, EntryType.FILE, content.size.toLong(), file.sha)
    }

    override suspend fun updateFile(owner: String, repository: String, branch: String, path: String, content: ByteArray, fileSha: String, message: String): RepositoryEntry {
        check(owner == "owner" && repository == "repo")
        val previous = files[branch to path] ?: throw NotFoundException()
        if (fileSha != previous.sha) throw HttpFailureException(409, "SHA mismatch")
        val file = put(branch, path, content)
        updates += Mutation(branch, path, content.copyOf(), fileSha)
        return RepositoryEntry(path.substringAfterLast('/'), path, EntryType.FILE, content.size.toLong(), file.sha)
    }

    override suspend fun deleteFile(owner: String, repository: String, branch: String, path: String, fileSha: String, message: String) {
        check(owner == "owner" && repository == "repo")
        deleteFailure?.let { throw it }
        val previous = files[branch to path] ?: throw NotFoundException()
        if (fileSha != previous.sha) throw HttpFailureException(409, "SHA mismatch")
        deletions += Mutation(branch, path, previous.content.copyOf(), fileSha)
        files.remove(branch to path)
    }

    val batches = mutableListOf<Set<String>>()

    override suspend fun commitFiles(
        owner: String, repository: String, branch: String, changes: Map<String, FileChange>,
    ): Map<String, String> {
        val stale = changes.mapValues { files[branch to it.key]?.sha }
            .filter { (path, sha) -> sha != changes.getValue(path).expectedSha }
        if (stale.isNotEmpty()) throw ChangedFilesException(stale)
        batches.add(changes.keys)
        val saved = mutableMapOf<String, String>()
        for ((path, change) in changes) {
            val content = change.content
            if (content == null) files.remove(branch to path)
            else saved[path] = put(branch, path, content).sha
        }
        return saved
    }

    override suspend fun createBranch(owner: String, repository: String, branch: String, commitSha: String): Unit = error("Unexpected branch mutation")
    override suspend fun renameFile(owner: String, repository: String, branch: String, path: String, newPath: String, fileSha: String, message: String, destinationSha: String?): RepositoryEntry {
        check(owner == "owner" && repository == "repo")
        renameFailure?.let { throw it }
        val source = files[branch to path] ?: throw NotFoundException()
        if (source.sha != fileSha || files[branch to newPath]?.sha != destinationSha) throw HttpFailureException(409, "SHA mismatch")
        files.remove(branch to path)
        files[branch to newPath] = source
        renames += Rename(branch, path, newPath)
        return RepositoryEntry(newPath.substringAfterLast('/'), newPath, EntryType.FILE, source.content.size.toLong(), source.sha)
    }
    override suspend fun deleteBranch(owner: String, repository: String, branch: String): Unit = error("Unexpected branch mutation")
    override suspend fun getIssues(owner: String, repository: String, state: IssueState): List<Issue> = emptyList()
    override fun close() = Unit
}
