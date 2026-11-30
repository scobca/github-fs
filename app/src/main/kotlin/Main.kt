package org.scobca.app

import core.NodeProvider
import core.configs.GitHubFsConfig
import kotlinx.coroutines.runBlocking
import mountFileSystem
import org.scobca.app.core.LaunchOptions
import org.scobca.githubclient.api.GitHubApiClient
import org.scobca.githubclient.exception.GitHubClientException
import java.nio.file.Files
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
    if (command == Command.Help) {
        println(USAGE)
        return
    }
    val token = System.getenv("GITHUB_TOKEN")?.takeIf { it.isNotBlank() }
    if (command !is Command.Mount) {
        require(token != null) { "GITHUB_TOKEN is required to create or delete branches" }
    }

    GitHubApiClient(token = token).use { client ->
        when (command) {
            is Command.Mount -> {
                val (mountPoint, config) = command.options
                Files.createDirectories(mountPoint)
                println("GitHub API: " + if (token == null) "anonymous" else "authenticated")
                println("Mounting GitHubFS for " + config.owner + " at " + mountPoint)
                mountFileSystem(mountPoint, NodeProvider(config = config, client = client))
                println("GitHubFS unmounted")
            }

            is Command.CreateBranch -> runBlocking {
                val source = command.from ?: client.getRepository(command.owner, command.repository).defaultBranch
                val branches = client.getBranches(command.owner, command.repository)
                require(branches.none { it.name == command.branch }) {
                    "Branch '${command.branch}' already exists"
                }
                val sourceSha = branches.firstOrNull { it.name == source }?.commitSha
                    ?: throw IllegalArgumentException("Source branch '$source' was not found")
                client.createBranch(command.owner, command.repository, command.branch, sourceSha)
                println("Created ${command.owner}/${command.repository}: ${command.branch} from $source")
            }

            is Command.DeleteBranch -> runBlocking {
                val defaultBranch = client.getRepository(command.owner, command.repository).defaultBranch
                require(command.branch != defaultBranch) { "Cannot delete the default branch '$defaultBranch'" }
                client.deleteBranch(command.owner, command.repository, command.branch)
                println("Deleted ${command.owner}/${command.repository}: ${command.branch}")
            }

            Command.Help -> Unit
        }
    }
}

private fun parseCommand(args: Array<String>): Command = when (args.firstOrNull()) {
    "--help", "-h", "help" -> Command.Help
    "create", "delete" -> parseBranchCommand(args)
    else -> Command.Mount(parseArguments(args))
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
        Command.CreateBranch(owner ?: DEFAULT_OWNER, positionals[0], positionals[1], from)
    } else {
        Command.DeleteBranch(owner ?: DEFAULT_OWNER, positionals[0], positionals[1])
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

private sealed interface Command {
    data object Help : Command
    data class Mount(val options: LaunchOptions) : Command
    data class CreateBranch(val owner: String, val repository: String, val branch: String, val from: String?) : Command
    data class DeleteBranch(val owner: String, val repository: String, val branch: String) : Command
}
