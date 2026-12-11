package org.scobca.githubclient.api.dto

import kotlinx.serialization.Serializable

@Serializable
data class GitTreeDto(val tree: List<GitTreeEntryDto>, val truncated: Boolean = false)
