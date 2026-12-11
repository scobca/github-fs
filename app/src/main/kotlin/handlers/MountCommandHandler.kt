package org.scobca.app.handlers

import core.NodeProvider
import mountFileSystem
import org.scobca.app.commands.Mount
import org.scobca.app.core.GlobalStorage
import org.scobca.githubclient.api.GitHubApiClient
import java.nio.file.Files

object MountCommandHandler : CommandHandler<Mount> {

    override fun execute(command: Mount, client: GitHubApiClient) {
        val (mountPoint, config, mode) = command.options
        Files.createDirectories(mountPoint)

        println("GitHub API: " + if (GlobalStorage.getToken() == null) "anonymous" else "authenticated")
        val target = listOfNotNull(config.owner, config.repository, config.branch).joinToString("/")
        println("Mounting GitHubFS for $target at $mountPoint")

        val writable = GlobalStorage.getToken() != null
        println("File operations: " + if (writable) "writable (commit mode: $mode)" else "read-only (set GITHUB_TOKEN to enable writes)")
        mountFileSystem(mountPoint, NodeProvider(config = config, client = client), writable = writable, mode = mode)

        println("GitHubFS unmounted")
    }
}
