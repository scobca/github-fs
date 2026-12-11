package org.scobca.githubclient.api.requests

import kotlinx.serialization.Serializable

@Serializable
data class CreateGitCommitRequest(val message: String, val tree: String, val parents: List<String>)
