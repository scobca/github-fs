package org.scobca.githubclient.api.requests

import kotlinx.serialization.Serializable

@Serializable
data class UpdateReferenceRequest(val sha: String, val force: Boolean)
