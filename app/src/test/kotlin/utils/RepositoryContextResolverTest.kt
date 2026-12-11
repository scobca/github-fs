package org.scobca.app.utils

import core.configs.MountMetadata
import org.scobca.app.commands.Sync
import org.junit.jupiter.api.io.TempDir
import org.scobca.app.core.RepositoryContext
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RepositoryContextResolverTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `resolves repository from every supported directory level`() {
        val mount = mount()
        for (relative in listOf("repo", "repo/branches", "repo/branches/main", "repo/branches/feat%2Fexample/src/deep")) {
            val directory = Files.createDirectories(mount.resolve(relative))
            assertEquals(RepositoryContext("mounted-owner", "repo"), RepositoryContextResolver.resolve(directory))
        }
    }

    @Test
    fun `does not infer repository at mount root or outside the mount`() {
        val mount = mount()
        for (directory in listOf(mount, temporaryDirectory, Files.createDirectory(temporaryDirectory.resolve("custom-mount-other")))) {
            val error = assertFailsWith<IllegalArgumentException> { RepositoryContextResolver.resolve(directory) }
            assertTrue(error.message.orEmpty().contains("specify <repository> explicitly"))
        }
    }

    @Test
    fun `rejects directories that do not follow the mounted layout`() {
        val directory = Files.createDirectories(mount().resolve("repo/not-branches/main"))
        assertFailsWith<IllegalArgumentException> { RepositoryContextResolver.resolve(directory) }
    }

    @Test
    fun `resolves a symlink to a mounted directory using its real path`() {
        val directory = Files.createDirectories(mount().resolve("repo/branches/main/src"))
        val link = Files.createSymbolicLink(temporaryDirectory.resolve("shortcut"), directory)
        assertEquals(RepositoryContext("mounted-owner", "repo"), RepositoryContextResolver.resolve(link))
    }

    @Test
    fun `repository content named ghfs json does not shadow mount metadata`() {
        val branch = Files.createDirectories(mount().resolve("repo/branches/main"))
        val directory = Files.createDirectories(branch.resolve("src/deep"))
        for (content in listOf("not mount metadata", MountMetadata("wrong-owner").toJson())) {
            Files.writeString(branch.resolve(MountMetadata.FILE_NAME), content)
            assertEquals(RepositoryContext("mounted-owner", "repo"), RepositoryContextResolver.resolve(directory))
        }
    }

    @Test
    fun `reports malformed or missing owner metadata`() {
        val mount = mount()
        val directory = Files.createDirectories(mount.resolve("repo"))
        for (content in listOf("not json", "{}", "{\"owner\":null}", "{\"owner\":42}", "{\"owner\":\" \"}")) {
            Files.writeString(mount.resolve(MountMetadata.FILE_NAME), content)
            val error = assertFailsWith<IllegalArgumentException> { RepositoryContextResolver.resolve(directory) }
            assertTrue(error.message.orEmpty().contains("Invalid GitHubFS metadata"))
        }
    }

    @Test
    fun `repo mount resolves commands at root and sync only inside a branch`() {
        val root = mount().toRealPath()
        Files.writeString(root.resolve(MountMetadata.FILE_NAME), MountMetadata("owner", "repo").toJson())
        assertEquals(RepositoryContext("owner", "repo"), RepositoryContextResolver.resolve(root))
        assertFailsWith<IllegalArgumentException> { RepositoryContextResolver.syncCommand(root) }
        val dir = Files.createDirectories(root.resolve("branches/feat%2Fexample/src"))
        assertEquals(Sync(root, "feat%2Fexample"), RepositoryContextResolver.syncCommand(dir))
    }

    @Test
    fun `flat mount resolves branch even in a directory resembling another repository`() {
        val root = mount().toRealPath()
        Files.writeString(root.resolve(MountMetadata.FILE_NAME), MountMetadata("owner", "repo", "feat/example").toJson())
        for (dir in listOf(root, Files.createDirectories(root.resolve("other/branches/main")))) {
            assertEquals(RepositoryContext("owner", "repo"), RepositoryContextResolver.resolve(dir))
            assertEquals(Sync(root, "feat%2Fexample"), RepositoryContextResolver.syncCommand(dir))
        }
    }

    private fun mount(): Path = Files.createDirectory(temporaryDirectory.resolve("custom-mount")).also {
        Files.writeString(it.resolve(MountMetadata.FILE_NAME), MountMetadata("mounted-owner").toJson())
    }
}
