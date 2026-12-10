package org.scobca.app.commands

data class CreateBranch(val owner: String, val repository: String, val branch: String, val from: String?) : Command
