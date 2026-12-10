package org.scobca.app.utils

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

    private fun mountedDirectory(): Path {
        val mount = Files.createDirectory(temporaryDirectory.resolve("mount"))
        Files.writeString(mount.resolve(MountMetadata.FILE_NAME), MountMetadata("mounted-owner").toJson())
        return Files.createDirectories(mount.resolve("repo/branches/current/src"))
    }
}
