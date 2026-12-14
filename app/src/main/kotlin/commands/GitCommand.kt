package org.scobca.app.commands

import core.git.GitWorkspace
import java.nio.file.Path

/** Forward argv without a shell or a command allowlist, including aliases and Git extensions. */
class GitCommand(
    val workspace: GitWorkspace,
    val arguments: List<String>,
    private val directory: Path,
) : Command {
    fun process(): ProcessBuilder = GitWorkspace.command(directory, *arguments.toTypedArray()).apply {
        environment()["GIT_DIR"] = workspace.database.toString()
        environment()["GIT_WORK_TREE"] = workspace.mount.toString()
    }

    fun execute(): Int = process().inheritIO().start().waitFor()

    companion object {
        fun fromMount(args: Array<String>, directory: Path): GitCommand? {
            if (args.isEmpty()) return null
            var cwd = directory.toAbsolutePath()
            var index = 0
            // Resolve leading -C options for discovery, then let Git process the original argv.
            while (index < args.size && args[index].startsWith("-C")) {
                val value = if (args[index] == "-C") args.getOrNull(++index) ?: return null
                    else args[index].substring(2)
                cwd = cwd.resolve(value)
                index++
            }
            if (!java.nio.file.Files.isDirectory(cwd)) return null
            val workspace = GitWorkspace.find(cwd) ?: return null
            return GitCommand(workspace, args.toList(), directory.toAbsolutePath())
        }

        // Preserve positional mount paths, but never silently mount a directory named "status".
        fun isGitCommand(name: String): Boolean {
            if (name.startsWith("-") || '/' in name) return false
            return try {
                val child = ProcessBuilder("git", "--list-cmds=main,others,alias")
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start()
                val commands = child.inputStream.bufferedReader().use { it.readLines() }
                child.waitFor() == 0 && name in commands
            } catch (_: java.io.IOException) {
                false
            }
        }
    }
}
