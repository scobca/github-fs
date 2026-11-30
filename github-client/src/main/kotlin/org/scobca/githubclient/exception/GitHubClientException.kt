package org.scobca.githubclient.exception

abstract class GitHubClientException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)