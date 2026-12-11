package org.scobca.githubclient.api

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.scobca.githubclient.contracts.RepositoryEntry
import org.scobca.githubclient.contracts.enums.EntryType
import org.scobca.githubclient.exception.ForbiddenException
import org.scobca.githubclient.exception.GitHubClientException
import org.scobca.githubclient.exception.HttpFailureException
import org.scobca.githubclient.exception.NetworkException
import org.scobca.githubclient.exception.NotFoundException
import org.scobca.githubclient.exception.RateLimitedException
import org.scobca.githubclient.exception.UnauthorizedException
import java.io.IOException
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds

class FileMutationApiTest {
    @Test
    fun `selected branch is fetched directly and preserves slash and percent`() = runBlocking<Unit> {
        val engine = MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("/repos/owner/repo/git/ref/heads/feat/a%25b", request.url.encodedPath)
            respond("""{"object":{"sha":"abc"}}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        GitHubApiClient(engine = engine).use { client ->
            val branch = client.getBranch("owner", "repo", "feat/a%b")
            assertEquals("feat/a%b", branch.name)
            assertEquals("abc", branch.commitSha)
        }
    }

    @Test
    fun `update sends the previous blob sha and returns the new revision`() = runBlocking {
        val bytes = byteArrayOf(0, -1, 42)
        val engine = MockEngine { request ->
            assertEquals(HttpMethod.Put, request.method)
            assertEquals("/repos/owner/repo/contents/notes/file.txt", request.url.encodedPath)
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals(setOf("message", "content", "branch", "sha"), body.keys)
            assertEquals(JsonPrimitive("previous-blob"), body["sha"])
            assertEquals(JsonPrimitive("feat/example"), body["branch"])
            assertEquals(JsonPrimitive("Update file"), body["message"])
            assertContentEquals(bytes, Base64.getDecoder().decode(body.getValue("content").jsonPrimitive.content))
            respond(createdFile("notes/file.txt", bytes.size), HttpStatusCode.OK, jsonHeaders)
        }
        GitHubApiClient(engine = engine).use { client ->
            val result = client.updateFile("owner", "repo", "feat/example", "notes/file.txt", bytes, "previous-blob", "Update file")
            assertEquals("blob-sha", result.sha)
            assertEquals(bytes.size.toLong(), result.size)
        }
    }

    @Test
    fun `update rejects a missing sha and preserves stale sha conflicts`() = runBlocking<Unit> {
        val engine = MockEngine { respond("""{"message":"SHA mismatch"}""", HttpStatusCode.Conflict, jsonHeaders) }
        GitHubApiClient(engine = engine).use { client ->
            assertFailsWith<IllegalArgumentException> {
                client.updateFile("owner", "repo", "main", "file.txt", byteArrayOf(), " ", "Update file")
            }
            val error = assertFailsWith<HttpFailureException> {
                client.updateFile("owner", "repo", "main", "file.txt", byteArrayOf(), "stale-sha", "Update file")
            }
            assertEquals(409, error.status)
        }
        assertEquals(1, engine.requestHistory.size)
    }

    @Test
    fun `create sends binary bytes as base64 and returns file metadata`() = runBlocking {
        val content = byteArrayOf(0, 1, 2, -1, -128, 13, 10)
        val path = "notes/hello #?%.bin"
        val engine = MockEngine { request ->
            assertEquals(HttpMethod.Put, request.method)
            assertEquals("https", request.url.protocol.name)
            assertEquals("api.github.com", request.url.host)
            assertEquals("/repos/owner/repo/contents/notes/hello%20%23%3F%25.bin", request.url.encodedPath)
            assertEquals("", request.url.encodedQuery)
            assertEquals("", request.url.fragment)
            assertEquals("Bearer test-token", request.headers[HttpHeaders.Authorization])
            assertEquals("application/vnd.github+json", request.headers[HttpHeaders.Accept])
            assertEquals("2022-11-28", request.headers["X-GitHub-Api-Version"])
            assertEquals(ContentType.Application.Json, request.body.contentType?.withoutParameters())

            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals(setOf("message", "content", "branch"), body.keys)
            assertEquals(JsonPrimitive("Добавить файл"), body["message"])
            assertEquals(JsonPrimitive("feat/example"), body["branch"])
            assertContentEquals(content, Base64.getDecoder().decode(body.getValue("content").jsonPrimitive.content))
            respond(createdFile(path, content.size), HttpStatusCode.Created, jsonHeaders)
        }

        GitHubApiClient("test-token", engine).use { client ->
            assertEquals(
                RepositoryEntry("hello #?%.bin", path, EntryType.FILE, content.size.toLong(), "blob-sha"),
                client.createFile("owner", "repo", "feat/example", path, content, "Добавить файл"),
            )
        }
        assertEquals(1, engine.requestHistory.size)
    }

    @Test
    fun `create supports empty files in repository root`() = runBlocking {
        val engine = MockEngine { request ->
            assertEquals("/repos/owner/repo/contents/file.txt", request.url.encodedPath)
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals(JsonPrimitive(""), body["content"])
            respond(createdFile(), HttpStatusCode.Created, jsonHeaders)
        }
        GitHubApiClient(engine = engine).use { client ->
            val file = client.createFile("owner", "repo", "main", "file.txt", byteArrayOf(), "Create empty file")
            assertEquals(0, file.size)
            assertEquals("blob-sha", file.sha)
        }
    }

    @Test
    fun `file paths are encoded without interpreting literal percent escapes`() = runBlocking {
        val path = "notes/literal%2Fname.txt"
        val engine = MockEngine { request ->
            assertEquals("/repos/owner/repo/contents/notes/literal%252Fname.txt", request.url.encodedPath)
            if (request.method == HttpMethod.Put) {
                respond(createdFile(path), HttpStatusCode.Created, jsonHeaders)
            } else {
                respond("""{"content":null,"commit":{"sha":"commit-sha"}}""", HttpStatusCode.OK, jsonHeaders)
            }
        }
        GitHubApiClient(engine = engine).use { client ->
            client.createFile("owner", "repo", "main", path, byteArrayOf(), "Create file")
            client.deleteFile("owner", "repo", "main", path, "blob-sha", "Delete file")
        }
    }

    @Test
    fun `delete sends blob sha branch and commit message in JSON body`() = runBlocking {
        val engine = MockEngine { request ->
            assertEquals(HttpMethod.Delete, request.method)
            assertEquals("/repos/owner/repo/contents/notes/hello%20%23%3F%25.bin", request.url.encodedPath)
            assertEquals("Bearer test-token", request.headers[HttpHeaders.Authorization])
            assertEquals("application/vnd.github+json", request.headers[HttpHeaders.Accept])
            assertEquals(ContentType.Application.Json, request.body.contentType?.withoutParameters())
            assertEquals(
                buildJsonObject {
                    put("message", "Delete file")
                    put("sha", "blob-sha")
                    put("branch", "feat/example")
                },
                Json.parseToJsonElement(request.body.toByteArray().decodeToString()),
            )
            respond("""{"content":null,"commit":{"sha":"commit-sha"}}""", HttpStatusCode.OK, jsonHeaders)
        }
        GitHubApiClient("test-token", engine).use { client ->
            client.deleteFile("owner", "repo", "feat/example", "notes/hello #?%.bin", "blob-sha", "Delete file")
        }
        assertEquals(1, engine.requestHistory.size)
    }

    @Test
    fun `malformed file paths and branches are rejected before making a request`() = runBlocking<Unit> {
        val engine = MockEngine { error("Invalid input must not reach GitHub") }
        GitHubApiClient(engine = engine).use { client ->
            for (path in listOf("", " ", "/file.txt", "dir/", "dir//file.txt", "../file.txt", "dir/./file.txt")) {
                assertFailsWith<IllegalArgumentException>(path) {
                    client.createFile("owner", "repo", "main", path, byteArrayOf(), "Create file")
                }
                assertFailsWith<IllegalArgumentException>(path) {
                    client.deleteFile("owner", "repo", "main", path, "blob-sha", "Delete file")
                }
            }
            for (branch in listOf("", " ", "/main", "main/", "feat//new", ".", "..")) {
                assertFailsWith<IllegalArgumentException>(branch) {
                    client.createFile("owner", "repo", branch, "file.txt", byteArrayOf(), "Create file")
                }
                assertFailsWith<IllegalArgumentException>(branch) {
                    client.deleteFile("owner", "repo", branch, "file.txt", "blob-sha", "Delete file")
                }
            }
        }
    }

    @Test
    fun `commit messages and deletion sha must not be blank`() = runBlocking<Unit> {
        val engine = MockEngine { error("Invalid input must not reach GitHub") }
        GitHubApiClient(engine = engine).use { client ->
            for (blank in listOf("", " \n")) {
                assertFailsWith<IllegalArgumentException> {
                    client.createFile("owner", "repo", "main", "file.txt", byteArrayOf(), blank)
                }
                assertFailsWith<IllegalArgumentException> {
                    client.deleteFile("owner", "repo", "main", "file.txt", "blob-sha", blank)
                }
                assertFailsWith<IllegalArgumentException> {
                    client.deleteFile("owner", "repo", "main", "file.txt", blank, "Delete file")
                }
            }
        }
    }

    @Test
    fun `mutations preserve GitHub errors and do not retry failed requests`() = runBlocking {
        val statuses = mapOf(
            HttpStatusCode.Unauthorized to UnauthorizedException::class,
            HttpStatusCode.Forbidden to ForbiddenException::class,
            HttpStatusCode.NotFound to NotFoundException::class,
            HttpStatusCode.Conflict to HttpFailureException::class,
            HttpStatusCode.UnprocessableEntity to HttpFailureException::class,
            HttpStatusCode.TooManyRequests to RateLimitedException::class,
            HttpStatusCode.InternalServerError to HttpFailureException::class,
        )
        for ((status, expectedType) in statuses) {
            for (create in listOf(true, false)) {
                val engine = MockEngine {
                    respond("""{"message":"Mutation failed"}""", status, jsonHeaders)
                }
                GitHubApiClient(engine = engine).use { client ->
                    val error = assertFailsWith<GitHubClientException> {
                        if (create) {
                            client.createFile("owner", "repo", "main", "file.txt", byteArrayOf(), "Create file")
                        } else {
                            client.deleteFile("owner", "repo", "main", "file.txt", "blob-sha", "Delete file")
                        }
                    }
                    assertEquals(expectedType, error::class)
                    if (error is HttpFailureException) {
                        assertEquals(status.value, error.status)
                        assertEquals("GitHub API returned HTTP ${status.value}: Mutation failed", error.message)
                    }
                }
                assertEquals(1, engine.requestHistory.size)
            }
        }
    }

    @Test
    fun `create only accepts the status for a newly created file`() = runBlocking {
        val engine = MockEngine { respond(createdFile(), HttpStatusCode.OK, jsonHeaders) }
        GitHubApiClient(engine = engine).use { client ->
            val error = assertFailsWith<HttpFailureException> {
                client.createFile("owner", "repo", "main", "file.txt", byteArrayOf(), "Create file")
            }
            assertEquals(200, error.status)
        }
    }

    @Test
    fun `network failures are mapped and coroutine cancellation is preserved`() = runBlocking {
        for (create in listOf(true, false)) {
            val networkCause = IOException("Connection lost")
            GitHubApiClient(engine = MockEngine { throw networkCause }).use { client ->
                val error = assertFailsWith<NetworkException> {
                    if (create) {
                        client.createFile("owner", "repo", "main", "file.txt", byteArrayOf(), "Create file")
                    } else {
                        client.deleteFile("owner", "repo", "main", "file.txt", "blob-sha", "Delete file")
                    }
                }
                assertEquals(networkCause.message, assertIs<IOException>(error.cause).message)
            }
            GitHubApiClient(engine = MockEngine { throw CancellationException("Cancelled") }).use { client ->
                assertFailsWith<CancellationException> {
                    if (create) {
                        client.createFile("owner", "repo", "main", "file.txt", byteArrayOf(), "Create file")
                    } else {
                        client.deleteFile("owner", "repo", "main", "file.txt", "blob-sha", "Delete file")
                    }
                }
            }
        }
    }

    @Test
    fun `create and delete on the same client run serially`() = runBlocking {
        val createStarted = CompletableDeferred<Unit>()
        val allowCreateResponse = CompletableDeferred<Unit>()
        val deleteStarted = CompletableDeferred<Unit>()
        val engine = MockEngine { request ->
            if (request.method == HttpMethod.Put) {
                createStarted.complete(Unit)
                allowCreateResponse.await()
                respond(createdFile(), HttpStatusCode.Created, jsonHeaders)
            } else {
                deleteStarted.complete(Unit)
                respond("{}", HttpStatusCode.OK, jsonHeaders)
            }
        }
        GitHubApiClient(engine = engine).use { client ->
            withTimeout(5_000.milliseconds) {
                val create = async { client.createFile("owner", "repo", "main", "file.txt", byteArrayOf(), "Create file") }
                createStarted.await()
                val delete = async(start = CoroutineStart.UNDISPATCHED) {
                    client.deleteFile("owner", "repo", "main", "file.txt", "blob-sha", "Delete file")
                }
                try {
                    assertNull(withTimeoutOrNull(100.milliseconds) { deleteStarted.await() })
                } finally {
                    allowCreateResponse.complete(Unit)
                }
                create.await()
                delete.await()
            }
        }
        assertEquals(listOf(HttpMethod.Put, HttpMethod.Delete), engine.requestHistory.map { it.method })
    }

    @Test
    fun `a failed mutation releases the lock for subsequent requests`() = runBlocking {
        val engine = MockEngine { request ->
            if (request.method == HttpMethod.Put) {
                respond("""{"message":"Conflict"}""", HttpStatusCode.Conflict, jsonHeaders)
            } else {
                respond("{}", HttpStatusCode.OK, jsonHeaders)
            }
        }
        GitHubApiClient(engine = engine).use { client ->
            assertFailsWith<HttpFailureException> {
                client.createFile("owner", "repo", "main", "file.txt", byteArrayOf(), "Create file")
            }
            withTimeout(5_000.milliseconds) {
                client.deleteFile("owner", "repo", "main", "file.txt", "blob-sha", "Delete file")
            }
        }
        assertEquals(2, engine.requestHistory.size)
    }

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private fun createdFile(path: String = "file.txt", size: Int = 0): String = buildJsonObject {
        put("content", buildJsonObject {
            put("name", path.substringAfterLast('/'))
            put("path", path)
            put("type", "file")
            put("size", size)
            put("sha", "blob-sha")
            put("html_url", "https://github.com/owner/repo/blob/main/$path")
        })
        put("commit", buildJsonObject { put("sha", "commit-sha") })
    }.toString()
}
