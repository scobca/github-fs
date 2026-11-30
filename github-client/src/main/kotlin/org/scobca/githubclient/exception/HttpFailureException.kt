package org.scobca.githubclient.exception

class HttpFailureException(val status: Int) : GitHubClientException("GitHub API returned HTTP $status")