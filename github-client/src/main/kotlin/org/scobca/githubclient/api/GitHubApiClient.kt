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
import io.ktor.client.request.patch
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
import org.scobca.githubclient.FileChange
import org.scobca.githubclient.blobSha
import org.scobca.githubclient.GitHubClient
import org.scobca.githubclient.api.dto.BranchDto
import org.scobca.githubclient.api.dto.CreateFileResponseDto
import org.scobca.githubclient.api.dto.EntryDto
import org.scobca.githubclient.api.dto.IssueDto
import org.scobca.githubclient.api.dto.RepositoryDto
import org.scobca.githubclient.api.dto.GitObjectDto
import org.scobca.githubclient.api.dto.GitReferenceDto
import org.scobca.githubclient.api.dto.GitCommitDto
import org.scobca.githubclient.api.dto.GitTreeDto
import org.scobca.githubclient.api.dto.GitTreeEntryDto
import org.scobca.githubclient.api.requests.CreateFileRequest
import org.scobca.githubclient.api.requests.UpdateFileRequest
import org.scobca.githubclient.api.requests.CreateReferenceRequest
import org.scobca.githubclient.api.requests.DeleteFileRequest
import org.scobca.githubclient.api.requests.CreateTreeRequest
import org.scobca.githubclient.api.requests.TreeChange
import org.scobca.githubclient.api.requests.CreateGitCommitRequest
import org.scobca.githubclient.api.requests.UpdateReferenceRequest
import org.scobca.githubclient.contracts.Branch
import org.scobca.githubclient.contracts.Issue
import org.scobca.githubclient.contracts.Repository
import org.scobca.githubclient.contracts.RepositoryEntry
import org.scobca.githubclient.contracts.TreeFile
import org.scobca.githubclient.contracts.enums.IssueState
import org.scobca.githubclient.contracts.enums.EntryType
import org.scobca.githubclient.exception.ForbiddenException
import org.scobca.githubclient.exception.ChangedFilesException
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

    /** Fetch sizes and modes without asking a partial clone to download every blob. */
    suspend fun treeFiles(owner: String, repository: String, tree: String): List<TreeFile> {
        val path = listOf("repos", segment(owner), segment(repository), "git", "trees")
        val flat = get(path + segment(tree), mapOf("recursive" to "1")).body<GitTreeDto>()
        fun file(prefix: String, entry: GitTreeEntryDto) =
            TreeFile(prefix + entry.path, entry.mode, entry.sha, entry.size)

        if (!flat.truncated) return flat.tree.filter { it.type != "tree" }.map { file("", it) }

        // A truncated recursive response is not a usable prefix. Walk complete subtrees instead.
        val files = mutableListOf<TreeFile>()
        val pending = ArrayDeque<Pair<String, String>>()
        pending.add("" to tree)
        while (pending.isNotEmpty()) {
            val (prefix, sha) = pending.removeLast()
            val page = get(path + segment(sha)).body<GitTreeDto>()
            if (page.truncated) throw HttpFailureException(409, "Incomplete tree at '$prefix'")
            for (entry in page.tree) {
                if (entry.type == "tree") pending.add("$prefix${entry.path}/" to entry.sha)
                else files.add(file(prefix, entry))
            }
        }
        return files
    }

    override suspend fun getBranch(owner: String, repository: String, name: String): Branch {
        val path = listOf("repos", segment(owner), segment(repository), "git", "ref", "heads") + branchSegments(name)
        return Branch(name, get(path).body<GitReferenceDto>().target.sha)
    }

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

    override suspend fun getBlob(owner: String, repository: String, sha: String): ByteArray =
        get(
            listOf("repos", segment(owner), segment(repository), "git", "blobs", segment(sha)),
            accept = "application/vnd.github.raw+json",
        ).body()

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

    override suspend fun renameFile(
        owner: String,
        repository: String,
        branch: String,
        path: String,
        newPath: String,
        fileSha: String,
        message: String,
        destinationSha: String?,
    ): RepositoryEntry {
        require(path.isNotBlank() && newPath.isNotBlank()) { "Both file paths are required" }
        path.split('/').forEach(::segment)
        newPath.split('/').forEach(::segment)
        require(fileSha.isNotBlank()) { "A file blob SHA is required" }
        require(destinationSha == null || destinationSha.isNotBlank()) { "Invalid destination blob SHA" }
        require(message.isNotBlank()) { "A commit message is required" }
        val branchPath = branchSegments(branch)
        val git = listOf("repos", segment(owner), segment(repository), "git")

        return fileMutationMutex.withLock {
            val head = get(git + listOf("ref", "heads") + branchPath).body<GitReferenceDto>().target.sha
            val root = get(git + listOf("commits", segment(head))).body<GitCommitDto>().tree.sha
            val trees = mutableMapOf<String, GitTreeDto>()
            val source = treeEntry(git, root, path, trees) ?: throw NotFoundException()
            require(source.type == "blob" && source.mode in setOf("100644", "100755")) { "Only regular files can be renamed" }
            if (source.sha != fileSha) throw HttpFailureException(409, "Source file changed")
            val result = RepositoryEntry(newPath.substringAfterLast('/'), newPath, EntryType.FILE, source.size, source.sha)
            if (path == newPath) return@withLock result
            val destination = treeEntry(git, root, newPath, trees)
            if (destination?.sha != destinationSha || destination != null && (destination.type != "blob" || destination.mode !in setOf("100644", "100755"))) {
                throw HttpFailureException(409, "Destination file changed")
            }
            publish(git, branchPath, head, root, message, listOf(
                removalChange(root, path, newPath, source, trees),
                TreeChange(newPath, source.mode, "blob", source.sha),
            ))
            result
        }
    }

    override suspend fun commitFiles(
        owner: String, repository: String, branch: String, changes: Map<String, FileChange>,
    ): Map<String, String> = fileMutationMutex.withLock {
        if (changes.isEmpty()) return@withLock emptyMap()
        val git = listOf("repos", segment(owner), segment(repository), "git")
        val branchPath = branchSegments(branch)
        changes.keys.forEach { it.split('/').forEach(::segment) }
        val head = get(git + listOf("ref", "heads") + branchPath).body<GitReferenceDto>().target.sha
        val root = get(git + listOf("commits", segment(head))).body<GitCommitDto>().tree.sha
        val trees = mutableMapOf<String, GitTreeDto>()
        val stale = mutableMapOf<String, String?>()
        val originals = changes.mapValues { (path, change) ->
            val entry = treeEntry(git, root, path, trees)
            if (entry != null && (entry.type != "blob" || entry.mode !in setOf("100644", "100755"))) {
                throw HttpFailureException(409, "Not a regular file: $path")
            }
            if (entry?.sha != change.expectedSha) stale[path] = entry?.sha
            entry
        }
        if (stale.isNotEmpty()) throw ChangedFilesException(stale)
        val saved = mutableMapOf<String, String>()
        val edits = changes.mapNotNull { (path, change) ->
            val original = originals[path]
            val mode = originals[change.modeFrom ?: path]?.mode ?: original?.mode ?: "100644"
            val sha = change.content?.let { bytes ->
                val hash = blobSha(bytes)
                if (hash == original?.sha || hash == originals[change.modeFrom]?.sha) return@let hash
                request(setOf(HttpStatusCode.Created)) {
                    http.post("https://api.github.com") {
                        url { appendPathSegments(git + "blobs", encodeSlash = true) }
                        header(HttpHeaders.ContentType, "application/json")
                        setBody(mapOf("encoding" to "base64", "content" to Base64.getEncoder().encodeToString(bytes)))
                    }
                }.body<GitObjectDto>().sha
            }
            if (sha != null) saved[path] = sha
            if (sha == original?.sha && (sha == null || mode == original?.mode)) null
            else TreeChange(path, mode, "blob", sha)
        }
        if (edits.isNotEmpty()) publish(git, branchPath, head, root, "Sync GitHubFS changes", edits)
        saved
    }

    private suspend fun publish(
        git: List<String>, branchPath: List<String>, head: String, root: String,
        message: String, changes: List<TreeChange>,
    ) {
        val tree = request(setOf(HttpStatusCode.Created)) {
            http.post("https://api.github.com") {
                url { appendPathSegments(git + "trees", encodeSlash = true) }
                header(HttpHeaders.Accept, "application/vnd.github+json")
                header(HttpHeaders.ContentType, "application/json")
                setBody(CreateTreeRequest(root, changes))
            }
        }.body<GitObjectDto>().sha
        val commit = request(setOf(HttpStatusCode.Created)) {
            http.post("https://api.github.com") {
                url { appendPathSegments(git + "commits", encodeSlash = true) }
                header(HttpHeaders.Accept, "application/vnd.github+json")
                header(HttpHeaders.ContentType, "application/json")
                setBody(CreateGitCommitRequest(message, tree, listOf(head)))
            }
        }.body<GitObjectDto>().sha
        request(setOf(HttpStatusCode.OK)) {
            http.patch("https://api.github.com") {
                url { appendPathSegments(git + listOf("refs", "heads") + branchPath, encodeSlash = true) }
                header(HttpHeaders.Accept, "application/vnd.github+json")
                header(HttpHeaders.ContentType, "application/json")
                setBody(UpdateReferenceRequest(commit, force = false))
            }
        }
    }

    private suspend fun treeEntry(git: List<String>, root: String, path: String, cache: MutableMap<String, GitTreeDto>): GitTreeEntryDto? {
        var sha = root
        val parts = path.split('/')
        for ((index, name) in parts.withIndex()) {
            val tree = cache[sha] ?: get(git + listOf("trees", segment(sha))).body<GitTreeDto>().also { cache[sha] = it }
            if (tree.truncated) throw HttpFailureException(409, "Cannot safely modify a truncated Git tree")
            val entry = tree.tree.firstOrNull { it.path == name } ?: return null
            if (index == parts.lastIndex) return entry
            if (entry.type != "tree") throw HttpFailureException(409, "A parent path is not a directory")
            sha = entry.sha
        }
        return null
    }

    private fun removalChange(root: String, path: String, newPath: String, source: GitTreeEntryDto, trees: Map<String, GitTreeDto>): TreeChange {
        val ancestors = mutableListOf<Pair<String, GitTreeEntryDto>>()
        var sha = root
        var prefix = ""
        for (part in path.split('/').dropLast(1)) {
            val entry = trees.getValue(sha).tree.first { it.path == part }
            prefix = if (prefix.isEmpty()) part else "$prefix/$part"
            ancestors += prefix to entry
            sha = entry.sha
        }
        var removal = TreeChange(path, source.mode, "blob", null)
        // Avoid committing empty ancestor trees when moving their only file elsewhere.
        for ((directory, entry) in ancestors.asReversed()) {
            if (trees.getValue(entry.sha).tree.size != 1 || newPath.startsWith("$directory/")) break
            removal = TreeChange(directory, entry.mode, "tree", null)
        }
        return removal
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
