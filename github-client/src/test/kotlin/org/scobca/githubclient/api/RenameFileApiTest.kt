package org.scobca.githubclient.api

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.scobca.githubclient.FileChange
import org.scobca.githubclient.exception.ForbiddenException
import org.scobca.githubclient.exception.ChangedFilesException
import org.scobca.githubclient.exception.HttpFailureException
import org.scobca.githubclient.exception.NotFoundException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RenameFileApiTest {
    @Test
    fun `rename reuses the blob preserves executable mode and publishes one non forced commit`() = runBlocking<Unit> {
        val graph = Graph(root = listOf(entry("old #%.bin", "100755", "blob", "source-sha", 7)))
        GitHubApiClient("test-token", graph.engine).use { client ->
            val result = client.renameFile("owner", "repo", "feat/example", "old #%.bin", "new dir/new #%.bin", "source-sha", "Rename file")
            assertEquals("source-sha", result.sha)
            assertEquals(7, result.size)
            assertEquals("new dir/new #%.bin", result.path)
        }
        assertEquals(JsonPrimitive("root-tree"), graph.treeBody?.get("base_tree"))
        assertEquals(JsonArray(listOf(
            change("old #%.bin", "100755", "blob", null),
            change("new dir/new #%.bin", "100755", "blob", "source-sha"),
        )), graph.treeBody?.get("tree"))
        assertEquals(buildJsonObject {
            put("message", "Rename file")
            put("tree", "new-tree")
            put("parents", JsonArray(listOf(JsonPrimitive("head-commit"))))
        }, graph.commitBody)
        assertEquals(buildJsonObject { put("sha", "new-commit"); put("force", false) }, graph.refBody)
        assertTrue(graph.published)
        assertEquals(listOf(HttpMethod.Get, HttpMethod.Get, HttpMethod.Get, HttpMethod.Post, HttpMethod.Post, HttpMethod.Patch), graph.engine.requestHistory.map { it.method })
        assertTrue(graph.engine.requestHistory.all { it.headers[HttpHeaders.Authorization] == "Bearer test-token" })
    }

    @Test
    fun `replacement checks the destination sha in the same captured tree`() = runBlocking<Unit> {
        val graph = Graph(root = listOf(entry("old.txt"), entry("new.txt", sha = "target-sha")))
        GitHubApiClient(engine = graph.engine).use { client ->
            client.renameFile("owner", "repo", "feat/example", "old.txt", "new.txt", "source-sha", "Replace file", "target-sha")
        }
        assertTrue(graph.published)
        assertEquals(1, graph.engine.requestHistory.count { it.url.encodedPath.endsWith("/trees/root-tree") })
    }

    @Test
    fun `stale source and unexpected destinations are rejected before creating objects`() = runBlocking<Unit> {
        for ((sourceSha, destinationSha) in listOf("stale" to "target-sha", "source-sha" to null, "source-sha" to "stale-target")) {
            val graph = Graph(root = listOf(entry("old.txt"), entry("new.txt", sha = "target-sha")))
            GitHubApiClient(engine = graph.engine).use { client ->
                assertEquals(409, assertFailsWith<HttpFailureException> {
                    client.renameFile("owner", "repo", "feat/example", "old.txt", "new.txt", sourceSha, "Rename file", destinationSha)
                }.status)
            }
            assertTrue(graph.engine.requestHistory.all { it.method == HttpMethod.Get })
            assertFalse(graph.published)
        }
    }

    @Test
    fun `moving the only file prunes empty ancestor trees`() = runBlocking<Unit> {
        val graph = Graph(root = listOf(entry("src", "040000", "tree", "src-tree"), entry("unrelated.txt", sha = "keep-sha")))
        graph.trees["src-tree"] = listOf(entry("nested", "040000", "tree", "nested-tree"))
        graph.trees["nested-tree"] = listOf(entry("file.txt"))
        GitHubApiClient(engine = graph.engine).use { client ->
            client.renameFile("owner", "repo", "feat/example", "src/nested/file.txt", "new/file.txt", "source-sha", "Move file")
        }
        assertEquals(change("src", "040000", "tree", null), graph.treeBody?.get("tree")?.jsonArray?.first())
        assertEquals(JsonPrimitive("root-tree"), graph.treeBody?.get("base_tree"))
    }

    @Test
    fun `rename within a directory preserves its ancestor and caches subtree reads`() = runBlocking<Unit> {
        val graph = Graph(root = listOf(entry("src", "040000", "tree", "src-tree")))
        graph.trees["src-tree"] = listOf(entry("nested", "040000", "tree", "nested-tree"))
        graph.trees["nested-tree"] = listOf(entry("file.txt"))
        GitHubApiClient(engine = graph.engine).use { client ->
            client.renameFile("owner", "repo", "feat/example", "src/nested/file.txt", "src/nested/new.txt", "source-sha", "Rename file")
        }
        assertEquals(change("src/nested/file.txt", "100644", "blob", null), graph.treeBody?.get("tree")?.jsonArray?.first())
        assertEquals(3, graph.engine.requestHistory.count { it.method == HttpMethod.Get && "/trees/" in it.url.encodedPath })
    }

    @Test
    fun `branch advancement or protected branch rejection never forces the new reference`() = runBlocking<Unit> {
        for (status in listOf(HttpStatusCode.Conflict, HttpStatusCode.UnprocessableEntity, HttpStatusCode.Forbidden)) {
            val graph = Graph()
            graph.patchStatus = status
            GitHubApiClient(engine = graph.engine).use { client ->
                if (status == HttpStatusCode.Forbidden) {
                    assertFailsWith<ForbiddenException> {
                        client.renameFile("owner", "repo", "feat/example", "old.txt", "new.txt", "source-sha", "Rename file")
                    }
                } else {
                    assertEquals(status.value, assertFailsWith<HttpFailureException> {
                        client.renameFile("owner", "repo", "feat/example", "old.txt", "new.txt", "source-sha", "Rename file")
                    }.status)
                }
            }
            assertFalse(graph.published)
            assertEquals(JsonPrimitive(false), graph.refBody?.get("force"))
            assertEquals(1, graph.engine.requestHistory.count { it.method == HttpMethod.Patch })
        }
    }

    @Test
    fun `truncated trees missing files and parent file collisions are handled without mutations`() = runBlocking<Unit> {
        val truncated = Graph().also { it.truncated = true }
        GitHubApiClient(engine = truncated.engine).use { client ->
            assertFailsWith<HttpFailureException> { client.renameFile("owner", "repo", "feat/example", "old.txt", "new.txt", "source-sha", "Rename file") }
        }
        val missing = Graph(root = emptyList())
        GitHubApiClient(engine = missing.engine).use { client ->
            assertFailsWith<NotFoundException> { client.renameFile("owner", "repo", "feat/example", "old.txt", "new.txt", "source-sha", "Rename file") }
        }
        val collision = Graph()
        GitHubApiClient(engine = collision.engine).use { client ->
            assertFailsWith<HttpFailureException> { client.renameFile("owner", "repo", "feat/example", "old.txt", "old.txt/child", "source-sha", "Rename file") }
        }
        for (graph in listOf(truncated, missing, collision)) assertTrue(graph.engine.requestHistory.all { it.method == HttpMethod.Get })
    }

    @Test
    fun `same path is a no op and invalid paths fail before HTTP requests`() = runBlocking<Unit> {
        val graph = Graph()
        GitHubApiClient(engine = graph.engine).use { client ->
            client.renameFile("owner", "repo", "feat/example", "old.txt", "old.txt", "source-sha", "No change")
            for (path in listOf("", "/file", "dir/", "a//b", "a/../b")) {
                assertFailsWith<IllegalArgumentException> { client.renameFile("owner", "repo", "main", path, "new", "sha", "Rename") }
                assertFailsWith<IllegalArgumentException> { client.renameFile("owner", "repo", "main", "old", path, "sha", "Rename") }
            }
        }
        assertEquals(3, graph.engine.requestHistory.size)
        assertTrue(graph.engine.requestHistory.all { it.method == HttpMethod.Get })
    }

    @Test
    fun `sync checks the whole batch before uploading and publishes one binary-safe tree`() = runBlocking<Unit> {
        val graph = Graph(root = listOf(entry("old", "100755"), entry("gone", sha = "delete-sha")))
        val changes = mapOf(
            "new" to FileChange(null, byteArrayOf(0, -1), modeFrom = "old"),
            "old" to FileChange("source-sha", null),
            "gone" to FileChange("delete-sha", null),
        )
        GitHubApiClient(engine = graph.engine).use { client ->
            assertFailsWith<HttpFailureException> {
                client.commitFiles("owner", "repo", "feat/example", changes + ("gone" to FileChange("stale", null)))
            }
            assertTrue(graph.engine.requestHistory.all { it.method == HttpMethod.Get })
            assertEquals(mapOf("new" to "binary-sha"), client.commitFiles("owner", "repo", "feat/example", changes))
        }
        assertEquals(JsonArray(listOf(
            change("new", "100755", "blob", "binary-sha"),
            change("old", "100755", "blob", null),
            change("gone", "100644", "blob", null),
        )), graph.treeBody?.get("tree"))
        assertEquals(1, graph.engine.requestHistory.count { it.url.encodedPath.endsWith("/git/commits") })
        assertEquals(JsonPrimitive(false), graph.refBody?.get("force"))
        assertTrue(graph.published)
    }

    @Test
    fun `sync reports every stale path in one tree before creating objects`() = runBlocking<Unit> {
        val graph = Graph()
        GitHubApiClient(engine = graph.engine).use { client ->
            val failure = assertFailsWith<ChangedFilesException> {
                client.commitFiles("owner", "repo", "feat/example", mapOf(
                    "old.txt" to FileChange("old-sha", null),
                    "deleted.txt" to FileChange("previous", byteArrayOf(1)),
                    "added.txt" to FileChange(null, byteArrayOf(2)),
                ))
            }
            assertEquals(mapOf("old.txt" to "source-sha", "deleted.txt" to null), failure.revisions)
        }
        assertTrue(graph.engine.requestHistory.all { it.method == HttpMethod.Get })
    }

    @Test
    fun `merge fetches raw blob bytes by immutable object id`() = runBlocking<Unit> {
        val engine = MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("/repos/owner/repo/git/blobs/sha", request.url.encodedPath)
            assertEquals("application/vnd.github.raw+json", request.headers[HttpHeaders.Accept])
            respond(byteArrayOf(0, -1, 2))
        }
        GitHubApiClient(engine = engine).use { client ->
            kotlin.test.assertContentEquals(byteArrayOf(0, -1, 2), client.getBlob("owner", "repo", "sha"))
        }
    }

    private class Graph(root: List<JsonObject> = listOf(entry("old.txt"))) {
        val trees = mutableMapOf("root-tree" to root)
        var treeBody: JsonObject? = null
        var commitBody: JsonObject? = null
        var refBody: JsonObject? = null
        var patchStatus = HttpStatusCode.OK
        var truncated = false
        var published = false
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            val body = if (request.method == HttpMethod.Get) null else Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            val response = when {
                request.method == HttpMethod.Get && path == "/repos/owner/repo/git/ref/heads/feat/example" -> """{"object":{"sha":"head-commit"}}"""
                request.method == HttpMethod.Get && path == "/repos/owner/repo/git/commits/head-commit" -> """{"tree":{"sha":"root-tree"}}"""
                request.method == HttpMethod.Get && "/git/trees/" in path -> buildJsonObject {
                    put("tree", JsonArray(trees.getValue(path.substringAfterLast('/'))))
                    put("truncated", truncated)
                }.toString()
                request.method == HttpMethod.Post && path.endsWith("/git/blobs") -> {
                    assertEquals(JsonPrimitive("base64"), body?.get("encoding"))
                    assertEquals(JsonPrimitive("AP8="), body?.get("content"))
                    """{"sha":"binary-sha"}"""
                }
                request.method == HttpMethod.Post && path.endsWith("/git/trees") -> {
                    treeBody = body
                    """{"sha":"new-tree"}"""
                }
                request.method == HttpMethod.Post && path.endsWith("/git/commits") -> {
                    commitBody = body
                    """{"sha":"new-commit"}"""
                }
                request.method == HttpMethod.Patch && path == "/repos/owner/repo/git/refs/heads/feat/example" -> {
                    refBody = body
                    published = patchStatus == HttpStatusCode.OK
                    """{"message":"Reference changed"}"""
                }
                else -> error("Unexpected request ${request.method} $path")
            }
            val status = when (request.method) {
                HttpMethod.Post -> HttpStatusCode.Created
                HttpMethod.Patch -> patchStatus
                else -> HttpStatusCode.OK
            }
            respond(response, status, headersOf(HttpHeaders.ContentType, "application/json"))
        }
    }

    companion object {
        private fun entry(path: String, mode: String = "100644", type: String = "blob", sha: String = "source-sha", size: Int = 0) = buildJsonObject {
            put("path", path); put("mode", mode); put("type", type); put("sha", sha); put("size", size)
        }
        private fun change(path: String, mode: String, type: String, sha: String?) = buildJsonObject {
            put("path", path); put("mode", mode); put("type", type); put("sha", sha?.let(::JsonPrimitive) ?: JsonNull)
        }
    }
}
