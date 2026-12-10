package org.scobca.app.handlers

import kotlinx.coroutines.runBlocking
import org.scobca.app.commands.DeleteBranch
import org.scobca.githubclient.api.GitHubApiClient

object DeleteBranchCommandHandler : CommandHandler<DeleteBranch> {
    override fun execute(
        command: DeleteBranch,
        client: GitHubApiClient
    ) {
        runBlocking {
            val defaultBranch = client.getRepository(command.owner, command.repository).defaultBranch

            require(command.branch != defaultBranch) { "Cannot delete the default branch '$defaultBranch'" }

            client.deleteBranch(command.owner, command.repository, command.branch)
            println("Deleted ${command.owner}/${command.repository}: ${command.branch}")
        }
    }
}