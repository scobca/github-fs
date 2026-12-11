package org.scobca.githubclient.api.requests

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class CreateTreeRequest(@SerialName("base_tree") val baseTree: String, val tree: List<TreeChange>)

@Serializable
data class TreeChange(val path: String, val mode: String, val type: String, val sha: String?)
