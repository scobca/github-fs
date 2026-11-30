package org.scobca.githubclient.api.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlin.Int
import kotlin.String

@Serializable
data class IssueDto(
    val number: Int,
    val title: String,
    val body: String? = null,
    val state: String,
    @SerialName("html_url") val htmlUrl: String,
    @SerialName("pull_request") val pullRequest: JsonElement? = null,
)