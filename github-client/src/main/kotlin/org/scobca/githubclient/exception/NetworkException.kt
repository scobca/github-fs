package org.scobca.githubclient.exception

class NetworkException(cause: Throwable) : GitHubClientException("GitHub API request failed", cause)