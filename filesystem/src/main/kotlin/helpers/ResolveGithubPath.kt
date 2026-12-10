package helpers

import core.configs.FsPath
import core.configs.MountMetadata

fun resolveGithubPath(path: String): FsPath? {
    if (path == "/") return FsPath.Root
    if (path == MountMetadata.PATH) return FsPath.Metadata
    if (!path.startsWith('/') || path.endsWith('/') || "//" in path) return null

    val parts = path.drop(1).split('/')
    if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
    if (parts[0] == MountMetadata.FILE_NAME) return null

    return when {
        parts.size == 1 ->
            FsPath.Repository(parts[0])

        parts.size == 2 && parts[1] == "branches" ->
            FsPath.Branches(parts[0])

        parts.size == 3 && parts[1] == "branches" ->
            FsPath.BranchRoot(parts[0], decodeBranchName(parts[2]) ?: return null)

        parts.size >= 4 && parts[1] == "branches" ->
            FsPath.Content(parts[0], decodeBranchName(parts[2]) ?: return null, parts.drop(3).joinToString("/"))

        else -> null
    }
}
