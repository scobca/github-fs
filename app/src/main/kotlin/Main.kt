package org.scobca.app

import core.NodeProvider
import core.configs.GitHubFsConfig
import mountFileSystem
import org.scobca.app.core.LaunchOptions
import org.scobca.githubclient.api.GitHubApiClient
import java.nio.file.Files
import java.nio.file.Path

private const val USAGE = "Usage: ghfs [<mount-directory>] [--owner <github-user>]"

fun main(args: Array<String>) {
    val (mountPoint, config) = parseArguments(args)
    Files.createDirectories(mountPoint)

    val token = System.getenv("GITHUB_TOKEN")?.takeIf { it.isNotBlank() }
    GitHubApiClient(token = token).use { client ->
        println("GitHub API: " + if (token == null) "anonymous" else "authenticated")
        val nodeProvider = NodeProvider(config = config, client = client)

        println("Mounting GitHubFS for " + config.owner + " at " + mountPoint)
        mountFileSystem(mountPoint, nodeProvider)

        println("GitHubFS unmounted")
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
        GitHubFsConfig(owner ?: "scobca"),
    )
}
