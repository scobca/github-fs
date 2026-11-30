package org.scobca.githubclient.contracts

data class Issue(
    val number: Int,
    val title: String,
    val body: String?,
    val state: String,
    val htmlUrl: String,
)