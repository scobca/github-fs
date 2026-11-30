package org.scobca.githubclient

import org.scobca.githubclient.contracts.Branch
import org.scobca.githubclient.contracts.Issue
import org.scobca.githubclient.contracts.Repository
import org.scobca.githubclient.contracts.RepositoryEntry
import org.scobca.githubclient.contracts.enums.IssueState

interface GitHubClient : AutoCloseable {
    suspend fun getRepositories(owner: String): List<Repository>
    suspend fun getRepository(owner: String, name: String): Repository
    suspend fun getBranches(owner: String, repository: String): List<Branch>
    suspend fun createBranch(owner: String, repository: String, branch: String, commitSha: String)
    suspend fun deleteBranch(owner: String, repository: String, branch: String)
    suspend fun getDirectory(owner: String, repository: String, ref: String, path: String = ""): List<RepositoryEntry>
    suspend fun getFile(owner: String, repository: String, ref: String, path: String): ByteArray
    suspend fun getIssues(owner: String, repository: String, state: IssueState = IssueState.OPEN): List<Issue>
}
