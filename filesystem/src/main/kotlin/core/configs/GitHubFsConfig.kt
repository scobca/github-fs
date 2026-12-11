package core.configs

import helpers.encodeBranchName

data class GitHubFsConfig(
    val owner: String,
    val repository: String? = null,
    val branch: String? = null,
) {
    init {
        require(repository == null || repository.matches(Regex("[a-zA-Z0-9._-]+")) &&
            repository !in setOf(".", "..", MountMetadata.FILE_NAME)) { "Invalid repository name" }
        require(branch == null || repository != null) { "--branch requires --repo <owner>/<repository>" }
        require(branch == null || branch.split('/').all { it.isNotBlank() && it != "." && it != ".." } &&
            branch.none { it.isISOControl() }) { "Invalid branch name" }
    }

    val root: String = when {
        repository == null -> "/"
        branch == null -> "/$repository"
        else -> "/$repository/branches/${encodeBranchName(branch)}"
    }
}
