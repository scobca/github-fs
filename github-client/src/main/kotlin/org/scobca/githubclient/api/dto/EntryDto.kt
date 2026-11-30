package org.scobca.githubclient.api.dto

import kotlinx.serialization.Serializable
import org.scobca.githubclient.contracts.RepositoryEntry
import org.scobca.githubclient.contracts.enums.EntryType

@Serializable
data class EntryDto(
    val name: String,
    val path: String,
    val type: String,
    val size: Long = 0,
    val sha: String? = null,
) {
    fun toModel() = RepositoryEntry(
        name,
        path,
        when (type) {
            "file" -> EntryType.FILE
            "dir" -> EntryType.DIRECTORY
            "symlink" -> EntryType.SYMLINK
            "submodule" -> EntryType.SUBMODULE
            else -> EntryType.OTHER
        },
        size,
        sha,
    )
}