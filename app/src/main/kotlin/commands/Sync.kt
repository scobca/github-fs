package org.scobca.app.commands

import core.FileMutationService
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

data class Sync(
    val repository: Path,
    val encodedBranch: String,
    val action: String = "sync",
    val relativePath: String? = null,
) : Command {
    private val directory get() = repository.resolve(FileMutationService.CONFLICT_DIR).resolve(encodedBranch)

    fun status(): String {
        val status = directory.resolve("status")
        if (!Files.isRegularFile(status, LinkOption.NOFOLLOW_LINKS)) return "No unresolved conflicts"
        return "Conflict snapshots in $directory\n" + Files.readString(status).trimEnd() +
            "\nRun ghfs resolve --merged|--ours|--theirs <file>, then ghfs sync"
    }

    fun execute(): String {
        val control = repository.resolve(FileMutationService.SYNC_FILE)
        require(Files.isRegularFile(control, LinkOption.NOFOLLOW_LINKS)) { "Sync requires a writable --commit-mode manual mount" }
        if (action == "conflicts") return status()
        val request = if (relativePath == null) "$encodedBranch\n" else "$encodedBranch\n$action\n$relativePath\n"
        Files.writeString(control, request, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
        return if (relativePath == null) "Synced ${repository.fileName}/$encodedBranch"
        else "Resolved $relativePath. Run ghfs sync to publish."
    }
}
