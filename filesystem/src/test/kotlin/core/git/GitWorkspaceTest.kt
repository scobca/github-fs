package core.git

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import org.scobca.githubclient.contracts.TreeFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class GitWorkspaceTest {
    @TempDir lateinit var dir: Path

    private fun git(vararg args: String): String {
        val process = GitWorkspace.command(dir, *args).start()
        val out = process.inputStream.bufferedReader().readText().trimEnd()
        assertEquals(0, process.waitFor())
        return out
    }

    private fun seed(): List<TreeFile> {
        git("init", "-b", "test/branch")
        git("config", "uploadpack.allowFilter", "true")
        Files.writeString(dir.resolve("aa"), "hello")
        Files.writeString(dir.resolve("with spaces"), "world")
        git("add", "aa", "with spaces")
        git("-c", "user.name=Test", "-c", "user.email=test@example.org", "-c", "commit.gpgsign=false", "commit", "-m", "seed")
        return listOf("aa", "with spaces").map { TreeFile(it, "100644", git("rev-parse", "HEAD:$it"), 5) }
    }

    @Test
    fun `partial clone starts without blobs and reopens without another checkout`() = runBlocking<Unit> {
        val entries = seed()
        val ws = GitWorkspace(dir.resolve("mnt"), Files.createDirectory(dir.resolve("data")))
        ws.prepare(dir.toUri().toString(), "test/branch") { tree ->
            assertEquals(git("rev-parse", "HEAD^{tree}"), tree)
            entries
        }
        fun missing() = git("--git-dir=${ws.database}", "rev-list", "--objects", "--all", "--missing=print")
            .lines().count { it.startsWith("?") }
        assertEquals(2, missing())
        assertTrue(Files.isSymbolicLink(ws.files.resolve("aa")))
        val checkout = LazyCheckout(ws)
        val output = checkout.hydrate(checkout.path("/aa"))
        assertEquals("hello", Files.readString(output))
        assertEquals(1, missing())
        assertEquals(5L, checkout.blob(checkout.path("/with spaces"))?.size)
        val truncated = checkout.hydrate(checkout.path("/with spaces"), truncate = true)
        assertEquals(0, Files.size(truncated))
        assertEquals(1, missing())
        checkout.link("../aa", checkout.path("/link"))
        assertEquals("../aa", checkout.readLink(checkout.path("/link")).decodeToString())
        assertFailsWith<java.nio.file.NotDirectoryException> { checkout.path("/link/child") }
        assertFailsWith<IllegalArgumentException> { checkout.path("/../escape") }
        ws.prepare(dir.toUri().toString(), "test/branch") { error("Unexpected reload") }
        assertFailsWith<IllegalArgumentException> { ws.prepare("other", null) { emptyList() } }
    }

    @Test
    fun `mismatched metadata cannot install a partial workspace`() = runBlocking<Unit> {
        val entries = seed()
        val ws = GitWorkspace(dir.resolve("mnt"), Files.createDirectory(dir.resolve("data")))
        assertFailsWith<IllegalArgumentException> {
            ws.prepare(dir.toUri().toString(), null) { entries.reversed().map { it.copy(sha = "wrong") } }
        }
        assertFalse(Files.exists(ws.database))
    }
}
