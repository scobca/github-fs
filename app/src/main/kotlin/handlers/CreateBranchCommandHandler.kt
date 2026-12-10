package org.scobca.app.handlers

import kotlinx.coroutines.runBlocking
import org.scobca.app.commands.CreateBranch
import org.scobca.githubclient.api.GitHubApiClient

object CreateBranchCommandHandler : CommandHandler<CreateBranch> {
    override fun execute(
        command: CreateBranch,
        client: GitHubApiClient
    ) {
        runBlocking {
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
    }
}