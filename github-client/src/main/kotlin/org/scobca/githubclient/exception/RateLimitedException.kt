package org.scobca.githubclient.exception

class RateLimitedException(val retryAfter: String?, val resetAt: String?) :
    GitHubClientException("GitHub API rate limit exceeded")