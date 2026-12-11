package org.scobca.app.utils

import core.configs.FsPath
import core.configs.MountMetadata
import helpers.encodeBranchName
import helpers.resolveGithubPath
import org.scobca.app.commands.Sync
import org.scobca.app.core.RepositoryContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

object RepositoryContextResolver {
    fun resolve(currentDirectory: Path = Path.of("")): RepositoryContext {
        val (root, relative) = mountedPath(currentDirectory)
        val metadata = readMetadata(root.resolve(MountMetadata.FILE_NAME))
        metadata.repository?.let { return RepositoryContext(metadata.owner, it) }
        val repository = when (val path = resolveGithubPath("/$relative")) {
            is FsPath.Repository -> path.repo
            is FsPath.Branches -> path.repo
            is FsPath.BranchRoot -> path.repo
            is FsPath.Content -> path.repo
            else -> throw missingContext(currentDirectory)
        }
        return RepositoryContext(metadata.owner, repository)
    }

    fun syncCommand(currentDirectory: Path): Sync {
        val (root, relative) = mountedPath(currentDirectory)
        val metadata = readMetadata(root.resolve(MountMetadata.FILE_NAME))
        metadata.branch?.let { return Sync(root, encodeBranchName(it)) }
        val repository = metadata.repository
        val path = if (repository == null) relative else Path.of(repository).resolve(relative)
        require(path.nameCount >= 3 && resolveGithubPath("/${path.subpath(0, 3)}") is FsPath.BranchRoot) {
            "Run ghfs sync inside a mounted GitHubFS branch"
        }
        val repoRoot = if (repository == null) root.resolve(path.getName(0)) else root
        return Sync(repoRoot, path.getName(2).toString())
    }

    private fun mountedPath(currentDirectory: Path): Pair<Path, Path> {
        val directory = try {
            currentDirectory.toRealPath()
        } catch (cause: IOException) {
            throw IllegalArgumentException("Cannot resolve current directory '$currentDirectory'", cause)
        }
        var ancestor: Path? = directory
        var mountPoint: Path? = null

        while (ancestor != null) {
            // A repository can contain its own .ghfs.json. The mount's file is above it.
            if (Files.isRegularFile(ancestor.resolve(MountMetadata.FILE_NAME))) mountPoint = ancestor
            ancestor = ancestor.parent
        }

        val root = mountPoint ?: throw missingContext(directory)
        return root to root.relativize(directory)
    }

    private fun readMetadata(path: Path): MountMetadata = try {
        MountMetadata.fromJson(Files.readString(path))
    } catch (cause: IOException) {
        throw IllegalArgumentException("Cannot read GitHubFS metadata '$path'", cause)
    } catch (cause: IllegalArgumentException) {
        throw IllegalArgumentException("Invalid GitHubFS metadata '$path': ${cause.message}", cause)
    }

    fun branchAtRoot(sync: Sync): Boolean = try {
        syncCommand(sync.repository) == sync
    } catch (_: IllegalArgumentException) {
        false
    }

    private fun missingContext(directory: Path) = IllegalArgumentException(
        "Cannot determine repository from '$directory'. " +
            "Run this command inside a mounted GitHubFS repository or specify <repository> explicitly."
    )
}
