package org.scobca.app

import core.git.GitWorkspace
import core.git.mountGitWorkspace
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.scobca.githubclient.contracts.TreeFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Requires a working FUSE installation. Uses only a temporary file:// remote. */
@EnabledIfEnvironmentVariable(named = "GHFS_FUSE_TEST", matches = "1")
class GitMountIntegrationTest {
    @TempDir lateinit var temp: Path

    private val mount get() = temp.resolve("mount")
    private val origin get() = temp.resolve("origin")
    private val launcher = Path.of("build/install/ghfs/bin/ghfs").toAbsolutePath().toString()

    private fun run(dir: Path, vararg args: String, expected: Int = 0): String {
        val process = ProcessBuilder(*args).directory(dir.toFile()).redirectErrorStream(true).apply {
            environment().putAll(mapOf(
                "XDG_DATA_HOME" to temp.toString(), "GIT_CONFIG_GLOBAL" to "/dev/null",
                "GIT_CONFIG_NOSYSTEM" to "1", "GIT_TERMINAL_PROMPT" to "0", "GIT_ALLOW_PROTOCOL" to "file",
                "GIT_AUTHOR_NAME" to "Test", "GIT_AUTHOR_EMAIL" to "test@example.org",
                "GIT_COMMITTER_NAME" to "Test", "GIT_COMMITTER_EMAIL" to "test@example.org",
            ))
        }.start()
        val output = process.inputStream.bufferedReader().readText().trimEnd()
        assertEquals(expected, process.waitFor(), "${args.toList()}: $output")
        return output
    }

    private fun git(vararg args: String) = run(origin, "git", *args)
    private fun ghfs(vararg args: String, expected: Int = 0) = run(mount, launcher, *args, expected = expected)

    private fun mounted(block: () -> Unit) {
        val id = GitWorkspace.at(mount).home.fileName
        val workspace = GitWorkspace(mount.toRealPath(), temp.resolve("ghfs/workspaces").resolve(id))
        val process = CompletableFuture.runAsync {
            workspace.exclusive {
                runBlocking {
                    workspace.prepare(origin.toUri().toString(), "main") { tree ->
                        git("ls-tree", "-rl", tree).lines().map { line ->
                            val (mode, _, sha, size) = line.substringBefore('\t').trim().split(Regex("\\s+"))
                            TreeFile(line.substringAfter('\t'), mode, sha, size.toLong())
                        }
                    }
                }
                mountGitWorkspace(workspace)
            }
        }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (!Files.exists(mount.resolve("seed"))) {
                if (process.isDone) process.get()
                check(System.nanoTime() < deadline) { "Mount timed out" }
                Thread.sleep(100)
            }
            block()
        } finally {
            if (Files.exists(mount.resolve("seed"))) {
                if (System.getProperty("os.name").startsWith("Mac")) run(temp, "/sbin/umount", mount.toString())
                else run(temp, "fusermount", "-u", mount.toString())
            }
            process.get(10, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `Git workflow round trips through FUSE and survives remount`() {
        Files.createDirectory(origin)
        Files.createDirectory(mount)
        git("init", "-b", "main")
        git("config", "uploadpack.allowFilter", "true")
        Files.writeString(origin.resolve("seed"), "original\n")
        Files.writeString(origin.resolve("untouched"), "lazy\n")
        git("add", ".")
        git("commit", "-m", "seed")
        val file = mount.resolve("seed")
        mounted {
            assertEquals("", ghfs("status", "--porcelain"))
            assertEquals(2, ghfs("rev-list", "--objects", "HEAD", "--missing=print").lines().count { it.startsWith('?') })
            assertEquals("original\n", Files.readString(file))
            assertEquals(1, ghfs("rev-list", "--objects", "HEAD", "--missing=print").lines().count { it.startsWith('?') })
            assertEquals("main", run(temp, launcher, "-C", mount.toString(), "branch", "--show-current"))
            assertEquals("main", ghfs("-c", "alias.which-branch=branch --show-current", "which-branch"))
            ghfs("switch", "-c", "feature/local")
            Files.writeString(file, "local\n")
            assertTrue("+local" in ghfs("diff", "--exit-code", expected = 1))
            ghfs("add", "seed")
            assertEquals("seed", ghfs("diff", "--cached", "--name-only"))
            ghfs("commit", "-m", "local change")
            Files.writeString(file, "LOCAL\n")
            assertTrue("+LOCAL" in ghfs("diff", "--exit-code", expected = 1))
            ghfs("restore", "seed")
            ghfs("tag", "checkpoint")
            ghfs("push", "origin", "feature/local")
            assertEquals(git("rev-parse", "feature/local"), ghfs("rev-parse", "HEAD"))
            ghfs("switch", "main")
            Files.writeString(origin.resolve("seed"), "upstream\n")
            git("commit", "-am", "remote change")
            ghfs("fetch", "origin")
            ghfs("pull", "--ff-only")
            assertEquals("upstream\n", Files.readString(file))
            ghfs("merge", "feature/local", expected = 1)
            assertTrue("<<<<<<<" in Files.readString(file))
            ghfs("merge", "--abort")
            assertEquals("upstream\n", Files.readString(file))
            ghfs("switch", "feature/local")
            ghfs("rebase", "main", expected = 1)
            Files.writeString(file, "combined\n")
            ghfs("add", "seed")
            ghfs("-c", "core.editor=true", "rebase", "--continue")
            assertEquals("combined\n", Files.readString(file))
            Files.writeString(file, "uncommitted\n")
            ghfs("stash", "push")
            ghfs("stash", "pop")
            ghfs("restore", "seed")
            Files.createDirectory(mount.resolve("dir"))
            Files.writeString(mount.resolve("dir/new file"), "pending")
            run(mount.resolve("dir"), launcher, "add", "--", "new file")
        }
        mounted {
            assertEquals("feature/local", ghfs("branch", "--show-current"))
            assertEquals("dir/new file", ghfs("diff", "--cached", "--name-only"))
            ghfs("mv", "dir/new file", "renamed")
            ghfs("commit", "-m", "move")
            ghfs("rm", "renamed")
            ghfs("reset", "--hard", "HEAD")
            assertEquals("pending", Files.readString(mount.resolve("renamed")))
            assertEquals("move", ghfs("log", "-1", "--format=%s"))
            val executable = mount.resolve("renamed")
            assertTrue(executable.toFile().setExecutable(true))
            Files.createSymbolicLink(mount.resolve("link"), Path.of("renamed"))
            ghfs("add", "renamed", "link")
            assertTrue(ghfs("ls-files", "-s", "renamed").startsWith("100755"))
            assertTrue(ghfs("ls-files", "-s", "link").startsWith("120000"))
            ghfs("commit", "-m", "permissions")
            ghfs("switch", "main")
            ghfs("switch", "feature/local")
            assertEquals("pending", Files.readString(mount.resolve("link")))
            assertTrue(Files.isExecutable(executable))
            assertEquals("", ghfs("status", "--porcelain"))
        }
    }
}
