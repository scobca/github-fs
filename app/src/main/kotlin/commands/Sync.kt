package org.scobca.app.commands

import core.FileMutationService
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

data class Sync(val repository: Path, val encodedBranch: String) : Command {
    fun execute() {
        val control = repository.resolve(FileMutationService.SYNC_FILE)
        require(Files.isRegularFile(control, LinkOption.NOFOLLOW_LINKS)) { "Sync requires a writable --commit-mode manual mount" }
        Files.writeString(control, "$encodedBranch\n", StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
    }
}
