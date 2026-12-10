package org.scobca.app.utils

import org.scobca.app.commands.Command
import org.scobca.app.commands.CreateBranch
import org.scobca.app.commands.DeleteBranch
import org.scobca.app.commands.Help
import org.scobca.app.commands.Mount
import org.scobca.app.core.Constants.DEFAULT_OWNER
import org.scobca.app.core.Constants.USAGE
import org.scobca.app.utils.ArgumentsParser.parseArguments

object CommandParser {
    fun parseCommand(args: Array<String>): Command = when (args.firstOrNull()) {
        "--help", "-h", "help" -> Help
        "create", "delete" -> parseBranchCommand(args)
        else -> Mount(parseArguments(args))
    }

    fun parseBranchCommand(args: Array<String>): Command {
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
            CreateBranch(owner ?: DEFAULT_OWNER, positionals[0], positionals[1], from)
        } else {
            DeleteBranch(owner ?: DEFAULT_OWNER, positionals[0], positionals[1])
        }
    }
}