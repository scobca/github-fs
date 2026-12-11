package org.scobca.githubclient.exception

open class HttpFailureException(val status: Int, detail: String? = null) :
    GitHubClientException("GitHub API returned HTTP $status" + (detail?.let { ": $it" } ?: ""))
