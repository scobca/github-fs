package org.scobca.githubclient.contracts

import org.scobca.githubclient.contracts.enums.EntryType

data class RepositoryEntry(
    val name: String,
    val path: String,
    val type: EntryType,
    val size: Long,
    val sha: String?,
)