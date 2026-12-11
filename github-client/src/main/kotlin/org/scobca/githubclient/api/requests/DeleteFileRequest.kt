package org.scobca.githubclient.api.requests

import kotlinx.serialization.Serializable

@Serializable
data class DeleteFileRequest(val message: String, val sha: String, val branch: String)
