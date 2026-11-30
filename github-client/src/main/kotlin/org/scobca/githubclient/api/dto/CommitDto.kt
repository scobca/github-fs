package org.scobca.githubclient.api.dto

import kotlinx.serialization.Serializable

@Serializable
data class CommitDto(val sha: String)