package org.scobca.githubclient.api

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.scobca.githubclient.contracts.TreeFile
import org.scobca.githubclient.exception.HttpFailureException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TreeFilesTest {
    private val headers = headersOf(HttpHeaders.ContentType, "application/json")
    private val blob = """{"path":"run","type":"blob","mode":"100755","sha":"file","size":12}"""
    private val dir = """{"path":"dir","type":"tree","mode":"040000","sha":"sub"}"""

    @Test
    fun `recursive listing fetches only tree metadata`() = runBlocking<Unit> {
        val engine = MockEngine { request ->
            assertEquals("/repos/a/b/git/trees/root?recursive=1", request.url.encodedPathAndQuery)
            respond("""{"tree":[$dir,$blob]}""", headers = headers)
        }
        GitHubApiClient(engine = engine).use {
            assertEquals(listOf(TreeFile("run", "100755", "file", 12)), it.treeFiles("a", "b", "root"))
        }
    }

    @Test
    fun `discard partial recursive listing and walk complete subtrees`() = runBlocking<Unit> {
        val engine = MockEngine { request ->
            val json = when {
                request.url.parameters["recursive"] != null -> """{"tree":[$blob],"truncated":true}"""
                request.url.encodedPath.endsWith("/root") -> """{"tree":[$dir]}"""
                else -> """{"tree":[$blob]}"""
            }
            respond(json, headers = headers)
        }
        GitHubApiClient(engine = engine).use {
            assertEquals(listOf(TreeFile("dir/run", "100755", "file", 12)), it.treeFiles("a", "b", "root"))
        }
    }

    @Test
    fun `incomplete non recursive page fails closed`() = runBlocking<Unit> {
        val engine = MockEngine { respond("""{"tree":[],"truncated":true}""", headers = headers) }
        GitHubApiClient(engine = engine).use {
            assertFailsWith<HttpFailureException> { it.treeFiles("a", "b", "root") }
        }
    }
}
