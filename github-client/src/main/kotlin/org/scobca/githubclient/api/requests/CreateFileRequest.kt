package org.scobca.githubclient.api.requests

import kotlinx.serialization.Serializable

@Serializable
data class CreateFileRequest(val message: String, val content: String, val branch: String)
