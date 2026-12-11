package core

import core.configs.FsPath
import core.configs.GitHubFsConfig
import core.configs.MountMetadata
import core.entities.NodeInfo
import helpers.resolveGithubPath
import kotlinx.coroutines.runBlocking
import org.scobca.githubclient.GitHubClient
import org.scobca.githubclient.contracts.Branch
import org.scobca.githubclient.contracts.Issue
import org.scobca.githubclient.contracts.Repository
import org.scobca.githubclient.contracts.RepositoryEntry
import org.scobca.githubclient.contracts.enums.IssueState
import java.nio.file.NotDirectoryException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MountMetadataTest {
    @Test
    fun `metadata lookup and read use mount owner without GitHub API calls`() = runBlocking<Unit> {
        val client = FakeGitHubClient()
        val provider = NodeProvider(client, GitHubFsConfig("mounted-owner"))
        val content = provider.readFile(MountMetadata.PATH)

        assertEquals("{\"owner\":\"mounted-owner\"}", content.toString(Charsets.UTF_8))
        assertEquals(
            NodeInfo(MountMetadata.FILE_NAME, NodeInfo.Type.FILE, content.size.toLong()),
            provider.lookup(MountMetadata.PATH),
        )
        assertEquals(0, client.repositoryRequests)
        assertFailsWith<NotDirectoryException> { provider.list(MountMetadata.PATH) }
    }

    @Test
    fun `mount root lists metadata as a file alongside repositories`() = runBlocking {
        val provider = NodeProvider(FakeGitHubClient(), GitHubFsConfig("mounted-owner"))
        assertEquals(
            listOf(provider.lookup(MountMetadata.PATH), NodeInfo("repo", NodeInfo.Type.DIRECTORY)),
            provider.list("/"),
        )
    }

    @Test
    fun `only root metadata path is reserved`() {
        assertEquals(FsPath.Metadata, resolveGithubPath(MountMetadata.PATH))
        assertNull(resolveGithubPath("/.ghfs.json/branches"))
        assertEquals(
            FsPath.Content("repo", "main", ".ghfs.json"),
            resolveGithubPath("/repo/branches/main/.ghfs.json"),
        )
    }

    @Test
    fun `metadata JSON safely round trips escaped strings`() {
        val metadata = MountMetadata("owner\"\\\n")
        assertEquals(metadata, MountMetadata.fromJson(metadata.toJson()))
    }

    private class FakeGitHubClient : GitHubClient {
        var repositoryRequests = 0

        override suspend fun getRepositories(owner: String): List<Repository> {
            repositoryRequests++
            return listOf(Repository("repo", "$owner/repo", null, "main"))
        }

        override suspend fun getRepository(owner: String, name: String): Repository = error("Unexpected API call")
        override suspend fun getBranches(owner: String, repository: String): List<Branch> = error("Unexpected API call")
        override suspend fun createBranch(owner: String, repository: String, branch: String, commitSha: String): Unit =
            error("Unexpected API call")
        override suspend fun deleteBranch(owner: String, repository: String, branch: String): Unit = error("Unexpected API call")
        override suspend fun getDirectory(owner: String, repository: String, ref: String, path: String): List<RepositoryEntry> =
            error("Unexpected API call")
        override suspend fun getBlob(owner: String, repository: String, sha: String): ByteArray = error("Unexpected API call")
        override suspend fun getFile(owner: String, repository: String, ref: String, path: String): ByteArray = error("Unexpected API call")
        override suspend fun createFile(
            owner: String,
            repository: String,
            branch: String,
            path: String,
            content: ByteArray,
            message: String,
        ): RepositoryEntry = error("Unexpected API call")
        override suspend fun updateFile(
            owner: String,
            repository: String,
            branch: String,
            path: String,
            content: ByteArray,
            fileSha: String,
            message: String,
        ): RepositoryEntry = error("Unexpected API call")
        override suspend fun deleteFile(
            owner: String,
            repository: String,
            branch: String,
            path: String,
            fileSha: String,
            message: String,
        ): Unit = error("Unexpected API call")
        override suspend fun getIssues(owner: String, repository: String, state: IssueState): List<Issue> = error("Unexpected API call")
        override suspend fun renameFile(owner: String, repository: String, branch: String, path: String, newPath: String, fileSha: String, message: String, destinationSha: String?): RepositoryEntry = error("Unexpected API call")
        override suspend fun commitFiles(
            owner: String, repository: String, branch: String, changes: Map<String, org.scobca.githubclient.FileChange>,
        ): Map<String, String> = error("Unexpected API call")
        override fun close() = Unit
    }
}
