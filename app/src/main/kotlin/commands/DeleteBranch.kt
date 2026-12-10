package org.scobca.app.commands

data class DeleteBranch(val owner: String, val repository: String, val branch: String) : Command
