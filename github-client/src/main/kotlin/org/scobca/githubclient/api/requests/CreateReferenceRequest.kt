package org.scobca.githubclient.api.requests

import kotlinx.serialization.Serializable

@Serializable
data class CreateReferenceRequest(val ref: String, val sha: String)
