package org.scobca.githubclient.contracts

data class Repository(
    val name: String,
    val fullName: String,
    val description: String?,
    val defaultBranch: String,
)
