package core

import core.configs.GitHubFsConfig
import core.configs.MountMetadata
import jnr.constants.platform.OpenFlags
import kotlinx.coroutines.runBlocking
import org.scobca.githubclient.GitHubClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MountLayoutTest {
    private val client = InMemoryGitHubClient()
    private val flags = OpenFlags.O_RDWR.intValue()

    @Test
    fun `repository mount uses direct lookup and exposes only its branches`() = runBlocking<Unit> {
        val config = GitHubFsConfig("owner", "repo")
        val provider = NodeProvider(object : GitHubClient by client {
            override suspend fun getRepositories(owner: String) = error("Unexpected owner listing")
        }, config)
        val layout = MountLayout(config)
        layout.validate(provider)
        val files = FileMutationService(provider, true)
        assertEquals(listOf(".ghfs.json", "branches"), layout.list(files, "/").map { it.name })
        assertEquals(listOf("main", "feat%2Fslash"), layout.list(files, "/branches").map { it.name })
        assertNull(files.lookup(layout.internalPath("/repo/branches/main")))
        val h = files.create(layout.internalPath("/branches/feat%2Fslash/new"), flags)
        files.release(h)
        assertEquals("feat/slash", client.creations.single().branch)
    }

    @Test
    fun `flat branch mounts map reads moves and manual sync to the same encoded branch`() = runBlocking<Unit> {
        val config = GitHubFsConfig("owner", "repo", "feat/slash")
        client.put("feat/slash", "existing.txt", "test".toByteArray())
        val layout = MountLayout(config)
        val provider = NodeProvider(client, config)
        layout.validate(provider)
        val files = FileMutationService(provider, true, CommitMode.MANUAL)
        assertEquals(listOf(".ghfs.json", "existing.txt"), layout.list(files, "/").map { it.name })
        val metadata = provider.readFile(layout.internalPath("/.ghfs.json"))
        assertEquals(MountMetadata("owner", "repo", "feat/slash"), MountMetadata.fromJson(metadata.decodeToString()))
        assertNull(files.lookup(layout.internalPath("/branches/main/existing.txt")))
        val handle = files.open(layout.internalPath("/existing.txt"), flags)
        assertEquals("test", files.read(handle, 4, 0).decodeToString())
        files.write(handle, "T".toByteArray(), 0)
        files.release(handle)
        files.mkdir(layout.internalPath("/src"))
        files.rename(layout.internalPath("/existing.txt"), layout.internalPath("/src/moved"))
        assertEquals(0, client.batches.size)
        val control = files.open(layout.internalPath("/.ghfs-sync"), OpenFlags.O_WRONLY.intValue())
        files.write(control, "feat%2Fslash\n".toByteArray(), 0)
        files.release(control)
        assertEquals(setOf("existing.txt", "src/moved"), client.batches.single())
        assertEquals("Test", client.files.getValue("feat/slash" to "src/moved").content.decodeToString())
        assertEquals("original", client.files.getValue("main" to "existing.txt").content.decodeToString())
    }

    @Test
    fun `missing targets and reserved root names fail before mounting`() = runBlocking<Unit> {
        val restricted = object : GitHubClient by client {
            override suspend fun getRepository(owner: String, name: String) =
                client.getRepositories(owner).firstOrNull { it.name == name }
                    ?: throw org.scobca.githubclient.exception.NotFoundException()
        }
        for (config in listOf(GitHubFsConfig("owner", "missing"), GitHubFsConfig("owner", "repo", "missing"))) {
            assertFailsWith<IllegalArgumentException> { MountLayout(config).validate(NodeProvider(restricted, config)) }
        }
        val config = GitHubFsConfig("owner", "repo", "main")
        for (name in listOf(".ghfs.json", ".ghfs-sync", ".ghfs-conflicts")) {
            client.put("main", name, byteArrayOf())
            assertFailsWith<IllegalArgumentException> { MountLayout(config).validate(NodeProvider(client, config)) }
            client.files.remove("main" to name)
        }
    }

    @Test
    fun `owner layout preserves all paths and nested metadata names remain ordinary content`() {
        val owner = MountLayout(GitHubFsConfig("owner"))
        val flat = MountLayout(GitHubFsConfig("owner", "repo", "main"))
        val path = "/repo/branches/main/src/.ghfs.json"
        assertEquals(path, owner.internalPath(path))
        assertEquals("/repo/.ghfs-conflicts/main/status", flat.internalPath("/.ghfs-conflicts/main/status"))
        assertEquals(path, flat.internalPath("/src/.ghfs.json"))
    }
}
