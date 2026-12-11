package org.scobca.githubclient.api

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.appendPathSegments
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.scobca.githubclient.GitHubClient
import org.scobca.githubclient.api.dto.BranchDto
import org.scobca.githubclient.api.dto.CreateFileResponseDto
import org.scobca.githubclient.api.dto.EntryDto
import org.scobca.githubclient.api.dto.IssueDto
import org.scobca.githubclient.api.dto.RepositoryDto
import org.scobca.githubclient.api.requests.CreateFileRequest
import org.scobca.githubclient.api.requests.UpdateFileRequest
import org.scobca.githubclient.api.requests.CreateReferenceRequest
import org.scobca.githubclient.api.requests.DeleteFileRequest
import org.scobca.githubclient.contracts.Branch
import org.scobca.githubclient.contracts.Issue
import org.scobca.githubclient.contracts.Repository
import org.scobca.githubclient.contracts.RepositoryEntry
import org.scobca.githubclient.contracts.enums.IssueState
import org.scobca.githubclient.exception.ForbiddenException
import org.scobca.githubclient.exception.HttpFailureException
import org.scobca.githubclient.exception.NetworkException
import org.scobca.githubclient.exception.NotFoundException
import org.scobca.githubclient.exception.RateLimitedException
import org.scobca.githubclient.exception.UnauthorizedException
import java.io.IOException
import java.util.Base64

class GitHubApiClient(
    token: String? = null,
    engine: HttpClientEngine = CIO.create(),
) : GitHubClient {
    private val fileMutationMutex = Mutex()
    private val http = HttpClient(engine) {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }

        install(HttpTimeout) {
            requestTimeoutMillis = 15_000
            connectTimeoutMillis = 5_000
            socketTimeoutMillis = 15_000
        }

        defaultRequest {
            header(HttpHeaders.UserAgent, "github-fs")
            header("X-GitHub-Api-Version", "2022-11-28")
            if (!token.isNullOrBlank()) {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }
    }

    override suspend fun getRepositories(owner: String): List<Repository> =
        pages<RepositoryDto>(listOf("users", segment(owner), "repos"))
            .map { it.toModel() }

    override suspend fun getRepository(owner: String, name: String): Repository =
        get(listOf("repos", segment(owner), segment(name))).body<RepositoryDto>().toModel()

    override suspend fun getBranches(owner: String, repository: String): List<Branch> =
        pages<BranchDto>(listOf("repos", segment(owner), segment(repository), "branches"))
            .map { Branch(it.name, it.commit.sha) }

    override suspend fun createBranch(owner: String, repository: String, branch: String, commitSha: String) {
        val name = branchSegments(branch).joinToString("/")
        val segments = listOf("repos", segment(owner), segment(repository), "git", "refs")
        request(setOf(HttpStatusCode.Created)) {
            http.post("https://api.github.com") {
                url { appendPathSegments(segments) }
                header(HttpHeaders.Accept, "application/vnd.github+json")
                header(HttpHeaders.ContentType, "application/json")
                setBody(CreateReferenceRequest("refs/heads/$name", commitSha))
            }
        }
    }

    override suspend fun deleteBranch(owner: String, repository: String, branch: String) {
        val segments = listOf("repos", segment(owner), segment(repository), "git", "refs", "heads") +
                branchSegments(branch)
        request(setOf(HttpStatusCode.NoContent)) {
            http.delete("https://api.github.com") {
                url { appendPathSegments(segments) }
                header(HttpHeaders.Accept, "application/vnd.github+json")
            }
        }
    }

    override suspend fun getDirectory(
        owner: String,
        repository: String,
        ref: String,
        path: String,
    ): List<RepositoryEntry> =
        get(contentsPath(owner, repository, path), mapOf("ref" to ref))
            .body<List<EntryDto>>()
            .map { it.toModel() }

    override suspend fun getFile(
        owner: String,
        repository: String,
        ref: String,
        path: String,
    ): ByteArray {
        require(path.isNotBlank()) { "A file path is required" }
        return get(
            contentsPath(owner, repository, path),
            mapOf("ref" to ref),
            "application/vnd.github.raw+json",
        ).body()
    }

    override suspend fun createFile(
        owner: String,
        repository: String,
        branch: String,
        path: String,
        content: ByteArray,
        message: String,
    ): RepositoryEntry {
        require(path.isNotBlank()) { "A file path is required" }
        require(message.isNotBlank()) { "A commit message is required" }
        val targetBranch = branchSegments(branch).joinToString("/")
        val segments = contentsPath(owner, repository, path)
        val body = CreateFileRequest(message, Base64.getEncoder().encodeToString(content), targetBranch)

        return fileMutationMutex.withLock {
            request(setOf(HttpStatusCode.Created)) {
                http.put("https://api.github.com") {
                    url { appendPathSegments(segments, encodeSlash = true) }
                    header(HttpHeaders.Accept, "application/vnd.github+json")
                    header(HttpHeaders.ContentType, "application/json")
                    setBody(body)
                }
            }.body<CreateFileResponseDto>().content.toModel()
        }
    }

    override suspend fun updateFile(
        owner: String,
        repository: String,
        branch: String,
        path: String,
        content: ByteArray,
        fileSha: String,
        message: String,
    ): RepositoryEntry {
        require(path.isNotBlank()) { "A file path is required" }
        require(fileSha.isNotBlank()) { "A file blob SHA is required" }
        require(message.isNotBlank()) { "A commit message is required" }
        val targetBranch = branchSegments(branch).joinToString("/")
        val segments = contentsPath(owner, repository, path)
        val body = UpdateFileRequest(message, Base64.getEncoder().encodeToString(content), targetBranch, fileSha)

        return fileMutationMutex.withLock {
            request(setOf(HttpStatusCode.OK)) {
                http.put("https://api.github.com") {
                    url { appendPathSegments(segments, encodeSlash = true) }
                    header(HttpHeaders.Accept, "application/vnd.github+json")
                    header(HttpHeaders.ContentType, "application/json")
                    setBody(body)
                }
            }.body<CreateFileResponseDto>().content.toModel()
        }
    }

    override suspend fun deleteFile(
        owner: String,
        repository: String,
        branch: String,
        path: String,
        fileSha: String,
        message: String,
    ) {
        require(path.isNotBlank()) { "A file path is required" }
        require(fileSha.isNotBlank()) { "A file blob SHA is required" }
        require(message.isNotBlank()) { "A commit message is required" }
        val targetBranch = branchSegments(branch).joinToString("/")
        val segments = contentsPath(owner, repository, path)

        fileMutationMutex.withLock {
            request(setOf(HttpStatusCode.OK)) {
                http.delete("https://api.github.com") {
                    url { appendPathSegments(segments, encodeSlash = true) }
                    header(HttpHeaders.Accept, "application/vnd.github+json")
                    header(HttpHeaders.ContentType, "application/json")
                    setBody(DeleteFileRequest(message, fileSha, targetBranch))
                }
            }
        }
    }

    override suspend fun getIssues(owner: String, repository: String, state: IssueState): List<Issue> =
        pages<IssueDto>(
            listOf("repos", segment(owner), segment(repository), "issues"),
            mapOf("state" to state.apiValue),
        ).filter { it.pullRequest == null }
            .map { Issue(it.number, it.title, it.body, it.state, it.htmlUrl) }

    override fun close() = http.close()

    private fun contentsPath(owner: String, repository: String, path: String): List<String> =
        listOf("repos", segment(owner), segment(repository), "contents") +
                if (path.isBlank()) emptyList() else path.split('/').map(::segment)

    private fun segment(value: String): String {
        require(value.isNotBlank() && value != "." && value != ".." && '/' !in value) {
            "Invalid GitHub path segment"
        }
        return value
    }

    private fun branchSegments(branch: String): List<String> =
        branch.split('/').map(::segment)

    private suspend inline fun <reified T> pages(
        segments: List<String>,
        query: Map<String, String> = emptyMap(),
    ): List<T> {
        val result = mutableListOf<T>()
        var page = 1
        do {
            val response = get(segments, query + mapOf("per_page" to "100", "page" to page.toString()))
            result += response.body<List<T>>()
            page++
            val hasNext = response.headers[HttpHeaders.Link]
                ?.split(',')
                ?.any { it.contains("rel=\"next\"") } == true
        } while (hasNext)
        return result
    }

    private suspend fun get(
        segments: List<String>,
        query: Map<String, String> = emptyMap(),
        accept: String = "application/vnd.github+json",
    ): HttpResponse = request(setOf(HttpStatusCode.OK)) {
        http.get("https://api.github.com") {
            url {
                appendPathSegments(segments, encodeSlash = true)
                query.forEach { (name, value) -> parameters.append(name, value) }
            }
            header(HttpHeaders.Accept, accept)
        }
    }

    private suspend fun request(
        successStatuses: Set<HttpStatusCode>,
        execute: suspend () -> HttpResponse,
    ): HttpResponse {
        val response = try {
            execute()
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: IOException) {
            throw NetworkException(cause)
        }

        if (response.status in successStatuses) return response
        when (response.status) {
            HttpStatusCode.NotFound -> throw NotFoundException()
            HttpStatusCode.Unauthorized -> throw UnauthorizedException()
            HttpStatusCode.TooManyRequests -> throw rateLimit(response)

            HttpStatusCode.Forbidden -> {
                if (response.headers["X-RateLimit-Remaining"] == "0" ||
                    response.headers[HttpHeaders.RetryAfter] != null ||
                    response.bodyAsText().contains("rate limit", ignoreCase = true)
                ) throw rateLimit(response)
                throw ForbiddenException()
            }

            else -> {
                val detail = runCatching {
                    Json.parseToJsonElement(response.bodyAsText()).jsonObject["message"]?.jsonPrimitive?.content
                }.getOrNull()
                throw HttpFailureException(response.status.value, detail)
            }
        }
    }

    private fun rateLimit(response: HttpResponse) = RateLimitedException(
        response.headers[HttpHeaders.RetryAfter],
        response.headers["X-RateLimit-Reset"],
    )
}
