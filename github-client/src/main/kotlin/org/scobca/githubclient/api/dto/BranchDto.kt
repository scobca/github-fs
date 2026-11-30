package org.scobca.githubclient.api.dto

import kotlinx.serialization.Serializable

@Serializable
data class BranchDto(val name: String, val commit: CommitDto)
