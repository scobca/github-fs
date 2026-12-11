package org.scobca.githubclient.api.dto

import kotlinx.serialization.Serializable

@Serializable
data class GitTreeEntryDto(val path: String, val mode: String, val type: String, val sha: String, val size: Long = 0)
