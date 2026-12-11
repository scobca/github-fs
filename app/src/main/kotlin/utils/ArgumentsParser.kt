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
        var mode: CommitMode? = null
        var index = 0

        while (index < args.size) {
            when (val argument = args[index]) {
                "--commit-mode" -> {
                    require(mode == null && index + 1 < args.size) { USAGE }
                    mode = when (args[++index]) {
                        "auto" -> CommitMode.AUTO
                        "manual" -> CommitMode.MANUAL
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

        return LaunchOptions(
            Path.of(mountDirectory ?: "mnt").toAbsolutePath().normalize(),
            GitHubFsConfig(owner ?: DEFAULT_OWNER),
            mode ?: CommitMode.AUTO,
        )
    }
}