package org.scobca.githubclient.api.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class GitReferenceDto(@SerialName("object") val target: GitObjectDto)
