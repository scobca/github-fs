package org.scobca.app.utils

import core.CommitMode
import org.scobca.app.commands.Sync
import core.configs.MountMetadata
import org.junit.jupiter.api.io.TempDir
import org.scobca.app.commands.CreateBranch
import org.scobca.app.commands.DeleteBranch
import org.scobca.app.core.Constants.DEFAULT_OWNER
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CommandParserTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `short commands use mount owner and repository without inferring source branch`() {
        val directory = mountedDirectory()
        assertEquals(
            CreateBranch("mounted-owner", "repo", "feat/new", null),
            CommandParser.parseCommand(arrayOf("create", "branch", "feat/new"), directory),
        )
        assertEquals(
            DeleteBranch("mounted-owner", "repo", "feat/new"),
            CommandParser.parseCommand(arrayOf("delete", "branch", "feat/new"), directory),
        )
    }

    @Test
    fun `short commands preserve explicit owner and source overrides`() {
        val directory = mountedDirectory()
        assertEquals(
            CreateBranch("other-owner", "repo", "feat/new", "release/stable"),
            CommandParser.parseCommand(
                arrayOf("create", "branch", "--from", "release/stable", "feat/new", "--owner", "other-owner"),
                directory,
            ),
        )
        assertEquals(
            DeleteBranch("other-owner", "repo", "feat/new"),
            CommandParser.parseCommand(arrayOf("delete", "branch", "feat/new", "-u", "other-owner"), directory),
        )
    }

    @Test
    fun `explicit commands work without mount metadata or even a valid current directory`() {
        val missingDirectory = temporaryDirectory.resolve("missing")
        assertEquals(
            CreateBranch(DEFAULT_OWNER, "explicit-repo", "feat/new", null),
            CommandParser.parseCommand(arrayOf("create", "branch", "explicit-repo", "feat/new"), missingDirectory),
        )
        assertEquals(
            DeleteBranch("explicit-owner", "explicit-repo", "feat/new"),
            CommandParser.parseCommand(
                arrayOf("delete", "branch", "explicit-repo", "feat/new", "--owner", "explicit-owner"),
                missingDirectory,
            ),
        )
    }

    @Test
    fun `explicit commands ignore mounted context and preserve from`() {
        val directory = mountedDirectory()
        assertEquals(
            CreateBranch(DEFAULT_OWNER, "explicit-repo", "feat/new", "develop"),
            CommandParser.parseCommand(
                arrayOf("create", "branch", "explicit-repo", "feat/new", "--from", "develop"),
                directory,
            ),
        )
        assertEquals(
            DeleteBranch(DEFAULT_OWNER, "explicit-repo", "feat/new"),
            CommandParser.parseCommand(arrayOf("delete", "branch", "explicit-repo", "feat/new"), directory),
        )
    }

    @Test
    fun `short commands require repository context even with explicit owner`() {
        for (action in listOf("create", "delete")) {
            assertFailsWith<IllegalArgumentException> {
                CommandParser.parseCommand(arrayOf(action, "branch", "feat/new", "--owner", "owner"), temporaryDirectory)
            }
        }
    }

    @Test
    fun `invalid branch syntax and delete from option remain rejected`() {
        val directory = mountedDirectory()
        for (args in listOf(
            arrayOf("create", "branch"),
            arrayOf("delete", "branch"),
            arrayOf("create", "branch", "repo", "new", "extra"),
            arrayOf("create", "branch", "new", "--from"),
            arrayOf("delete", "branch", "new", "--from", "main"),
            arrayOf("delete", "branch", "repo", "new", "--from", "main"),
        )) {
            assertFailsWith<IllegalArgumentException> { CommandParser.parseCommand(args, directory) }
        }
    }

    @Test
    fun `git mode requires a repo and accepts an optional starting branch`() {
        assertFailsWith<IllegalArgumentException> { ArgumentsParser.parseArguments(arrayOf("--commit-mode", "git")) }
        val options = ArgumentsParser.parseArguments(arrayOf("--repo", "a/b", "--commit-mode", "git"))
        assertEquals(CommitMode.GIT, options.commitMode)
        assertEquals(null, options.config.branch)
    }

    @Test
    fun `repository and branch options accept a raw branch name in either order`() {
        val options = ArgumentsParser.parseArguments(arrayOf(
            "--branch", "feature/one", "mnt", "--repo", "other/a.repo", "--commit-mode", "manual",
        ))
        assertEquals("other", options.config.owner)
        assertEquals("a.repo", options.config.repository)
        assertEquals("feature/one", options.config.branch)
        assertEquals(CommitMode.MANUAL, options.commitMode)
        assertEquals("/a.repo", ArgumentsParser.parseArguments(arrayOf("--repo", "other/a.repo")).config.root)
    }

    @Test
    fun `mount options reject ambiguous or invalid targets`() {
        for (args in listOf(
            arrayOf("--repo"), arrayOf("--repo", "repo"), arrayOf("--repo", "/repo"),
            arrayOf("--repo", "owner/.."), arrayOf("--repo", "owner/repo/path"),
            arrayOf("--repo", "a/b", "--owner", "a"), arrayOf("--repo", "a/b", "--repo", "a/c"),
            arrayOf("--branch", "main"), arrayOf("--repo", "a/b", "--branch", "../other"),
            arrayOf("--repo", "a/b", "--branch", "a", "--branch", "b"),
        )) {
            assertFailsWith<IllegalArgumentException> { ArgumentsParser.parseArguments(args) }
        }
    }

    @Test
    fun `mount flags default to auto and reject ambiguous modes`() {
        assertEquals(CommitMode.AUTO, ArgumentsParser.parseArguments(emptyArray()).commitMode)
        assertEquals(CommitMode.AUTO, ArgumentsParser.parseArguments(arrayOf("--commit-mode", "auto")).commitMode)
        assertEquals(CommitMode.MANUAL, ArgumentsParser.parseArguments(arrayOf("mnt", "--commit-mode", "manual")).commitMode)
        for (args in listOf(arrayOf("--commit-mode"), arrayOf("--commit-mode", "other"),
            arrayOf("--commit-mode", "auto", "--commit-mode", "manual"))) {
            assertFailsWith<IllegalArgumentException> { ArgumentsParser.parseArguments(args) }
        }
    }

    @Test
    fun `sync resolves the current branch and rejects repository root`() {
        val directory = mountedDirectory()
        val repo = directory.toRealPath().parent.parent.parent
        assertEquals(Sync(repo, "current"), CommandParser.parseCommand(arrayOf("sync"), directory))
        assertFailsWith<IllegalArgumentException> { CommandParser.parseCommand(arrayOf("sync"), repo) }
        assertFailsWith<IllegalArgumentException> { CommandParser.parseCommand(arrayOf("sync", "other"), directory) }
    }

    @Test
    fun `conflict commands resolve deleted files and keep paths within the branch`() {
        val dir = mountedDirectory()
        val repo = dir.toRealPath().parent.parent.parent
        assertEquals(Sync(repo, "current", "conflicts"), CommandParser.parseCommand(arrayOf("conflicts"), dir))
        assertEquals(
            Sync(repo, "current", "theirs", "deleted file"),
            CommandParser.parseCommand(arrayOf("resolve", "--theirs", "../deleted file"), dir),
        )
        for (args in listOf(
            arrayOf("resolve", "--ours", "../../other/secret"),
            arrayOf("resolve", "--merged", ".."),
            arrayOf("resolve", "--force", "file"),
            arrayOf("resolve", "--ours"),
            arrayOf("conflicts", "other"),
        )) {
            assertFailsWith<IllegalArgumentException> { CommandParser.parseCommand(args, dir) }
        }
    }

    private fun mountedDirectory(): Path {
        val mount = Files.createDirectory(temporaryDirectory.resolve("mount"))
        Files.writeString(mount.resolve(MountMetadata.FILE_NAME), MountMetadata("mounted-owner").toJson())
        return Files.createDirectories(mount.resolve("repo/branches/current/src"))
    }
}
