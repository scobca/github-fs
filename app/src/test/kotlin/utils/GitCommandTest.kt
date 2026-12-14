package org.scobca.app.utils

import core.git.GitWorkspace
import org.junit.jupiter.api.io.TempDir
import org.scobca.app.commands.GitCommand
import org.scobca.app.commands.Mount
import java.nio.file.Path
import kotlin.test.*

class GitCommandTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `preserves arguments including pathspecs options and spaces`() {
        val args = listOf("-c", "user.name=Test User", "diff", "--", "-with spaces", "x;echo")
        val workspace = GitWorkspace(dir, dir.resolve("state"))
        val process = GitCommand(workspace, args, dir).process()
        assertEquals(listOf("git") + args, process.command())
        assertEquals(dir.toFile(), process.directory())
        assertEquals(workspace.database.toString(), process.environment()["GIT_DIR"])
        assertEquals(dir.toString(), process.environment()["GIT_WORK_TREE"])
    }

    @Test
    fun `git commands outside a git mount cannot accidentally mount directories`() {
        for (command in listOf("status", "push", "pull", "diff", "log", "branch", "add", "commit", "restore")) {
            assertFailsWith<IllegalArgumentException> { CommandParser.parseCommand(arrayOf(command), dir) }
        }
        assertIs<Mount>(CommandParser.parseCommand(arrayOf("./status"), dir))
    }

    @Test
    fun `exit status is preserved`() {
        val workspace = GitWorkspace(dir, dir.resolve("state"))
        assertEquals(0, GitCommand(workspace, listOf("check-ref-format", "refs/heads/good"), dir).execute())
        assertEquals(1, GitCommand(workspace, listOf("check-ref-format", "refs/heads/bad..name"), dir).execute())
    }
}
