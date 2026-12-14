package org.scobca.app

import org.scobca.app.commands.Command
import org.scobca.app.commands.CreateBranch
import org.scobca.app.commands.DeleteBranch
import org.scobca.app.commands.GitCommand
import org.scobca.app.commands.Help
import org.scobca.app.commands.Mount
import org.scobca.app.commands.Sync
import org.scobca.app.core.Constants.USAGE
import org.scobca.app.core.GlobalStorage
import org.scobca.app.handlers.CreateBranchCommandHandler
import org.scobca.app.handlers.DeleteBranchCommandHandler
import org.scobca.app.handlers.MountCommandHandler
import org.scobca.app.utils.CommandParser.parseCommand
import org.scobca.githubclient.api.GitHubApiClient
import org.scobca.githubclient.exception.GitHubClientException
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    try {
        run(parseCommand(args))
    } catch (cause: IllegalArgumentException) {
        System.err.println(cause.message ?: USAGE)
        exitProcess(2)
    } catch (cause: java.io.IOException) {
        System.err.println(cause.message)
        exitProcess(1)
    } catch (cause: GitHubClientException) {
        System.err.println(cause.message)
        exitProcess(1)
    }
}

private fun run(command: Command) {
    if (command is GitCommand) exitProcess(command.execute())
    if (command == Help) {
        println(USAGE)
        return
    }

    if (command is Sync) {
        try {
            println(command.execute())
        } catch (cause: java.io.IOException) {
            System.err.println("GitHubFS operation failed: ${cause.message}. Check the mounting terminal for details.")
            runCatching { command.status() }.onSuccess { System.err.println(it) }
            exitProcess(1)
        }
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