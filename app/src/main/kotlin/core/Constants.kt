package org.scobca.app.core

object Constants {
    const val DEFAULT_OWNER = "scobca"
    const val USAGE = """Usage:
      ghfs [<mount-directory>] --repo <owner>/<repository> [--branch <name>] [--commit-mode auto|manual|git]
      ghfs [<mount-directory>] [--owner <github-user>] [--commit-mode auto|manual]
      ghfs [-C <git-mount>] <git-command> [<args>...]
      ghfs sync    (inside a branch mounted in manual mode)
      ghfs conflicts
      ghfs resolve --merged|--ours|--theirs <file>
      ghfs create branch [<repository>] <branch> [--from <source-branch>] [--owner <github-user>]
      ghfs delete branch [<repository>] <branch> [--owner <github-user>]

    Omit <repository> inside a mounted GitHubFS repository to use its owner and repository.
    """
}
