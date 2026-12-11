package org.scobca.githubclient.exception

/** Actual blob IDs in a single captured tree. Null means the path was removed. */
class ChangedFilesException(val revisions: Map<String, String?>) :
    HttpFailureException(409, "Changed files: ${revisions.keys.joinToString()}")
