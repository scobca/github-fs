package org.scobca.app.utils

import core.CommitMode
import core.configs.GitHubFsConfig
import org.scobca.app.core.Constants.DEFAULT_OWNER
import org.scobca.app.core.Constants.USAGE
import org.scobca.app.core.LaunchOptions
import java.nio.file.Path

object ArgumentsParser {
    fun parseArguments(args: Array<String>): LaunchOptions {
        var mountDirectory: String? = null
        var owner: String? = null
        var repo: String? = null
        var branch: String? = null
        var mode: CommitMode? = null
        var index = 0

        while (index < args.size) {
            when (val argument = args[index]) {
                "--repo" -> {
                    require(repo == null && index + 1 < args.size) { USAGE }
                    repo = args[++index]
                    require(repo.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9-]*/[^/]+"))) {
                        "Expected --repo <owner>/<repository>"
                    }
                }
                "--branch" -> {
                    require(branch == null && index + 1 < args.size) { USAGE }
                    branch = args[++index].also { require(!it.startsWith("-")) { USAGE } }
                }
                "--commit-mode" -> {
                    require(mode == null && index + 1 < args.size) { USAGE }
                    mode = when (args[++index]) {
                        "auto" -> CommitMode.AUTO
                        "manual" -> CommitMode.MANUAL
                        "git" -> CommitMode.GIT
                        else -> throw IllegalArgumentException(USAGE)
                    }
                }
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

        require(mode != CommitMode.GIT || repo != null) { "--commit-mode git requires --repo <owner>/<repository>" }
        require(owner == null || repo == null) { "Use either --owner or --repo" }
        return LaunchOptions(
            Path.of(mountDirectory ?: "mnt").toAbsolutePath().normalize(),
            GitHubFsConfig(repo?.substringBefore('/') ?: owner ?: DEFAULT_OWNER, repo?.substringAfter('/'), branch),
            mode ?: CommitMode.AUTO,
        )
    }
}