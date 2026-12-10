package core.configs

sealed interface FsPath {
    data object Root : FsPath

    data object Metadata : FsPath

    data class Repository(val repo: String) : FsPath

    data class Branches(val repo: String) : FsPath

    data class BranchRoot(val repo: String, val branch: String) : FsPath

    data class Content(
        val repo: String,
        val branch: String,
        val path: String,
    ) : FsPath
}
