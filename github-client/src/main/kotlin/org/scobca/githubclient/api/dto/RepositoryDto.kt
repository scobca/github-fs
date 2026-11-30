package org.scobca.githubclient.api.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.scobca.githubclient.contracts.Repository

@Serializable
data class RepositoryDto(
    val name: String,
    @SerialName("full_name") val fullName: String,
    val description: String? = null,
    @SerialName("default_branch") val defaultBranch: String,
) {
    fun toModel() = Repository(name, fullName, description, defaultBranch)
}