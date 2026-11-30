package org.scobca.githubclient.exception

class HttpFailureException(val status: Int, detail: String? = null) :
    GitHubClientException("GitHub API returned HTTP $status" + (detail?.let { ": $it" } ?: ""))
