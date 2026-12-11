package org.scobca.app.utils

import org.scobca.app.commands.Command
import org.scobca.app.commands.CreateBranch
import org.scobca.app.commands.DeleteBranch
import org.scobca.app.commands.GitCommand
import org.scobca.app.commands.Help
import org.scobca.app.commands.Mount
import org.scobca.app.commands.Sync
import org.scobca.app.core.Constants.DEFAULT_OWNER
import org.scobca.app.core.Constants.USAGE
import org.scobca.app.core.RepositoryContext
import org.scobca.app.utils.ArgumentsParser.parseArguments
import java.nio.file.Path

object CommandParser {
    fun parseCommand(args: Array<String>, currentDirectory: Path = Path.of("")): Command =
        GitCommand.fromMount(args, currentDirectory) ?: parseGhfs(args, currentDirectory)

    private fun parseGhfs(args: Array<String>, currentDirectory: Path): Command = when (val name = args.firstOrNull()) {
        "--help", "-h", "help" -> Help
        "sync", "conflicts" -> {
            require(args.size == 1) { USAGE }
            RepositoryContextResolver.syncCommand(currentDirectory).copy(action = args[0])
        }
        "resolve" -> {
            require(args.size == 3 && args[1] in setOf("--ours", "--theirs", "--merged")) { USAGE }
            val sync = RepositoryContextResolver.syncCommand(currentDirectory)
            // A single-branch mount can sync directly from its root.
            val root = if (RepositoryContextResolver.branchAtRoot(sync)) sync.repository
                else sync.repository.resolve("branches").resolve(sync.encodedBranch)
            val path = currentDirectory.toRealPath().resolve(args[2]).normalize()
            require(args[2].isNotEmpty() && path.startsWith(root) && path != root) {
                "Resolve a file inside the current branch"
            }
            sync.copy(action = args[1].removePrefix("--"), relativePath = root.relativize(path).toString())
        }
        "create", "delete" -> parseBranchCommand(args, currentDirectory)
        else -> {
            require(name == null || !GitCommand.isGitCommand(name)) {
                "Run ghfs $name inside a --commit-mode git mount or use ghfs -C <mount> $name"
            }
            Mount(parseArguments(args))
        }
    }

    fun parseBranchCommand(args: Array<String>, currentDirectory: Path = Path.of("")): Command {
        require(args.size >= 2 && args[1] == "branch") { USAGE }
        val create = args[0] == "create"
        val positionals = mutableListOf<String>()
        var owner: String? = null
        var from: String? = null
        var index = 2

        while (index < args.size) {
            when (val argument = args[index]) {
                "--owner", "-u" -> {
                    require(owner == null && index + 1 < args.size) { USAGE }
                    owner = args[++index].also { require(it.isNotBlank() && !it.startsWith("-")) { USAGE } }
                }

                "--from" -> {
                    require(create && from == null && index + 1 < args.size) { USAGE }
                    from = args[++index].also { require(it.isNotBlank() && !it.startsWith("-")) { USAGE } }
                }

                else -> {
                    require(argument.isNotBlank() && !argument.startsWith("-") && positionals.size < 2) { USAGE }
                    positionals += argument
                }
            }
            index++
        }

        require(positionals.size in 1..2) { USAGE }
        val context = if (positionals.size == 2) {
            RepositoryContext(owner ?: DEFAULT_OWNER, positionals[0])
        } else {
            RepositoryContextResolver.resolve(currentDirectory).let { it.copy(owner = owner ?: it.owner) }
        }
        val branch = positionals.last()
        return if (create) {
            CreateBranch(context.owner, context.repository, branch, from)
        } else {
            DeleteBranch(context.owner, context.repository, branch)
        }
    }
}
