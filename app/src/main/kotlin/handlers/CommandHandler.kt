package org.scobca.app.handlers

import org.scobca.app.commands.Command
import org.scobca.githubclient.api.GitHubApiClient

interface CommandHandler<T: Command> {
    fun execute(command: T, client: GitHubApiClient)
}