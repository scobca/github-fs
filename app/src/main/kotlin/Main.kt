package org.scobca.app

import core.configs.GitHubFsConfig
import org.scobca.app.commands.Command
import org.scobca.app.commands.CreateBranch
import org.scobca.app.commands.DeleteBranch
import org.scobca.app.commands.Help
import org.scobca.app.commands.Mount
import org.scobca.app.core.GlobalStorage
import org.scobca.app.core.LaunchOptions
import org.scobca.app.handlers.CreateBranchCommandHandler
import org.scobca.app.handlers.DeleteBranchCommandHandler
import org.scobca.app.handlers.MountCommandHandler
import org.scobca.githubclient.api.GitHubApiClient
import org.scobca.githubclient.exception.GitHubClientException
import java.nio.file.Path
import kotlin.system.exitProcess

private const val DEFAULT_OWNER = "scobca"
private val USAGE = """Usage:
  ghfs [<mount-directory>] [--owner <github-user>]
  ghfs create branch <repository> <branch> [--from <source-branch>] [--owner <github-user>]
  ghfs delete branch <repository> <branch> [--owner <github-user>]
""".trimIndent()

fun main(args: Array<String>) {
    try {
        run(parseCommand(args))
    } catch (cause: IllegalArgumentException) {
        System.err.println(cause.message ?: USAGE)
        exitProcess(2)
    } catch (cause: GitHubClientException) {
        System.err.println(cause.message)
        exitProcess(1)
    }
}

private fun run(command: Command) {
    if (command == Help) {
        println(USAGE)
        return
    }

    GlobalStorage.setToken(System.getenv("GITHUB_TOKEN")?.takeIf { it.isNotBlank() })
    if (command !is Mount) {
        require(GlobalStorage.getToken() != null) { "GITHUB_TOKEN is required to create or delete branches" }
    }

    GitHubApiClient(token = GlobalStorage.getToken()).use { client ->
        when (command) {
            is Mount -> MountCommandHandler.execute(command, client)
            is CreateBranch -> CreateBranchCommandHandler.execute(command, client)
            is DeleteBranch -> DeleteBranchCommandHandler.execute(command, client)
            Help -> Unit
        }
    }
}

private fun parseCommand(args: Array<String>): Command = when (args.firstOrNull()) {
    "--help", "-h", "help" -> Help
    "create", "delete" -> parseBranchCommand(args)
    else -> Mount(parseArguments(args))
}

private fun parseBranchCommand(args: Array<String>): Command {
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
                require(!argument.startsWith("-") && positionals.size < 2) { USAGE }
                positionals += argument
            }
        }
        index++
    }

    require(positionals.size == 2) { USAGE }
    return if (create) {
        CreateBranch(owner ?: DEFAULT_OWNER, positionals[0], positionals[1], from)
    } else {
        DeleteBranch(owner ?: DEFAULT_OWNER, positionals[0], positionals[1])
    }
}

private fun parseArguments(args: Array<String>): LaunchOptions {
    var mountDirectory: String? = null
    var owner: String? = null
    var index = 0

    while (index < args.size) {
        when (val argument = args[index]) {
            "--owner", "-u" -> {
                require(owner == null && index + 1 < args.size) { USAGE }
                owner = args[++index].also {
                    require(it.isNotBlank() && !it.startsWith("-")) { USAGE }
                }
            }
            else -> {
                require(!argument.startsWith("-") && mountDirectory == null) { USAGE }
                mountDirectory = argument
            }
        }
        index++
    }

    return LaunchOptions(
        Path.of(mountDirectory ?: "mnt").toAbsolutePath().normalize(),
        GitHubFsConfig(owner ?: DEFAULT_OWNER),
    )
}
