package org.scobca.githubclient.contracts

/** Metadata for one tracked path at an immutable revision. Gitlinks have no blob size. */
data class TreeFile(val path: String, val mode: String, val sha: String, val size: Long)
