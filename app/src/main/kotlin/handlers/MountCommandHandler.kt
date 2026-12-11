package org.scobca.app.handlers

import core.CommitMode
import core.NodeProvider
import core.git.mountGitWorkspace
import core.git.GitWorkspace
import kotlinx.coroutines.runBlocking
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

        if (mode == CommitMode.GIT) {
            val repo = requireNotNull(config.repository)
            val workspace = GitWorkspace.at(mountPoint)
            require(Files.newDirectoryStream(mountPoint).use { !it.iterator().hasNext() }) {
                "Git mode requires an empty mount directory"
            }
            workspace.exclusive {
                runBlocking {
                    workspace.prepare("https://github.com/${config.owner}/$repo.git", config.branch) { tree ->
                        client.treeFiles(config.owner, repo, tree)
                    }
                }
                println("Git workspace: ${workspace.home}. Changes stay local until push.")
                mountGitWorkspace(workspace)
            }
            return
        }

        val writable = GlobalStorage.getToken() != null
        println("File operations: " + if (writable) "writable (commit mode: $mode)" else "read-only (set GITHUB_TOKEN to enable writes)")
        mountFileSystem(mountPoint, NodeProvider(config = config, client = client), writable = writable, mode = mode)

        println("GitHubFS unmounted")
    }
}
