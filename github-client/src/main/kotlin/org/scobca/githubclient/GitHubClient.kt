package org.scobca.githubclient

import org.scobca.githubclient.contracts.Branch
import org.scobca.githubclient.contracts.Issue
import org.scobca.githubclient.contracts.Repository
import org.scobca.githubclient.contracts.RepositoryEntry
import org.scobca.githubclient.contracts.enums.IssueState

/** A null expected SHA means creation. A null content means deletion. */
data class FileChange(val expectedSha: String?, val content: ByteArray?, val modeFrom: String? = null)

interface GitHubClient : AutoCloseable {
    suspend fun getRepositories(owner: String): List<Repository>
    suspend fun getRepository(owner: String, name: String): Repository
    suspend fun getBranch(owner: String, repository: String, name: String): Branch =
        getBranches(owner, repository).firstOrNull { it.name == name }
            ?: throw org.scobca.githubclient.exception.NotFoundException()

    suspend fun getBranches(owner: String, repository: String): List<Branch>
    suspend fun createBranch(owner: String, repository: String, branch: String, commitSha: String)
    suspend fun deleteBranch(owner: String, repository: String, branch: String)
    suspend fun getDirectory(owner: String, repository: String, ref: String, path: String = ""): List<RepositoryEntry>
    suspend fun getBlob(owner: String, repository: String, sha: String): ByteArray
    suspend fun getFile(owner: String, repository: String, ref: String, path: String): ByteArray

    /** Publish one branch commit and return the new blob SHA for each surviving path. */
    suspend fun commitFiles(owner: String, repository: String, branch: String, changes: Map<String, FileChange>): Map<String, String>

    /** Creates a new file from raw bytes and returns its metadata, including the blob SHA. */
    suspend fun createFile(
        owner: String,
        repository: String,
        branch: String,
        path: String,
        content: ByteArray,
        message: String,
    ): RepositoryEntry

    /** Replaces file contents only if its blob SHA still matches the version being edited. */
    suspend fun updateFile(
        owner: String,
        repository: String,
        branch: String,
        path: String,
        content: ByteArray,
        fileSha: String,
        message: String,
    ): RepositoryEntry

    /** Deletes a file using its blob SHA, as returned by createFile or getDirectory. */
    suspend fun deleteFile(
        owner: String,
        repository: String,
        branch: String,
        path: String,
        fileSha: String,
        message: String,
    )

    suspend fun getIssues(owner: String, repository: String, state: IssueState = IssueState.OPEN): List<Issue>

    /** Moves a regular file in one commit, checking both the source and destination revisions. */
    suspend fun renameFile(
        owner: String,
        repository: String,
        branch: String,
        path: String,
        newPath: String,
        fileSha: String,
        message: String,
        destinationSha: String? = null,
    ): RepositoryEntry
}
