package org.scobca.githubclient.api.dto

import kotlinx.serialization.Serializable

@Serializable
internal data class CreateFileResponseDto(val content: EntryDto)
