package core.git

import org.scobca.githubclient.contracts.TreeFile
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat

/** Private Git database and persistent FUSE backing files, scoped to one canonical mount point. */
class GitWorkspace(val mount: Path, val home: Path) {
    val database = home.resolve("state/repo/.git")
    val files = home.resolve("state/files")
    private val lock = home.resolve("mount.lock")
    private val identity = home.resolve("state/origin")

    fun <T> exclusive(block: () -> T): T {
        require(!home.startsWith(mount)) { "Git storage must be outside the mount" }
        Files.createDirectories(home, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        return FileChannel.open(lock, CREATE, WRITE).use { channel ->
            val lease = requireNotNull(channel.tryLock()) { "Workspace is already mounted at $mount" }
            lease.use { block() }
        }
    }

    private fun active(): Boolean {
        if (!Files.isDirectory(database) || !Files.isRegularFile(lock)) return false
        return FileChannel.open(lock, WRITE).use { channel ->
            val lease = channel.tryLock() ?: return@use true
            lease.release()
            false
        }
    }

    suspend fun prepare(url: String, branch: String?, metadata: suspend (String) -> List<TreeFile>) {
        val key = "$url\n${branch.orEmpty()}\n"
        if (Files.exists(identity)) {
            require(Files.readString(identity) == key) {
                "This mount point has a saved Git workspace for a different target. Choose another directory."
            }
            return
        }

        val temp = Files.createTempDirectory(home, "initial-")
        try {
            val args = mutableListOf("clone", "--no-checkout", "--filter=blob:none", "--no-local")
            if (branch != null) args.addAll(listOf("--branch", branch))
            git(temp, *(args + listOf("--", url, "repo")).toTypedArray())
            val repo = temp.resolve("repo")
            if (branch != null) require(git(repo, "symbolic-ref", "--short", "HEAD") == branch) {
                "Expected a branch named $branch"
            }
            git(repo, "config", "core.checkStat", "minimal")
            git(repo, "config", "core.trustctime", "false")
            git(repo, "config", "core.filemode", "true")
            git(repo, "config", "index.version", "2")
            val root = Files.createDirectory(temp.resolve("files"))
            if (git(repo, "show-ref", "--head", "--hash", "HEAD", allowEmpty = true).isNotBlank()) {
                val tree = git(repo, "rev-parse", "HEAD^{tree}")
                val entries = metadata(tree)
                git(repo, "read-tree", "HEAD")
                InitialIndex.populate(repo.resolve(".git/index"), root, entries)
            }
            Files.writeString(temp.resolve("origin"), key)
            Files.move(temp, home.resolve("state"), ATOMIC_MOVE)
        } finally {
            if (Files.exists(temp)) temp.toFile().deleteRecursively()
        }
    }

    fun materialize(sha: String, destination: Path) {
        require(sha.matches(Regex("[0-9a-f]{40}")))
        val process = command(database.parent, "cat-file", "blob", sha)
            .redirectOutput(destination.toFile()).start()
        if (process.waitFor() != 0) throw IOException("Could not load Git blob $sha")
    }

    private fun git(dir: Path, vararg args: String, allowEmpty: Boolean = false): String {
        val process = command(dir, *args).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val exit = process.waitFor()
        require(exit == 0 || allowEmpty && exit == 1) { "git ${args.first()} failed (exit $exit)" }
        return output.trimEnd()
    }

    companion object {
        fun at(mount: Path): GitWorkspace {
            val root = mount.toRealPath()
            val hash = MessageDigest.getInstance("SHA-256").digest(root.toString().toByteArray())
            val data = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }?.let(Path::of)
                ?: Path.of(System.getProperty("user.home"), ".local", "share")
            return GitWorkspace(root, data.resolve("ghfs/workspaces").resolve(HexFormat.of().formatHex(hash)))
        }

        fun find(directory: Path): GitWorkspace? =
            generateSequence(directory.toRealPath()) { it.parent }.map { at(it) }.firstOrNull { it.active() }

        fun command(directory: Path, vararg args: String): ProcessBuilder =
            ProcessBuilder("git", *args).directory(directory.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).apply {
                environment().keys.removeAll(setOf("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR",
                    "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES", "GIT_PREFIX"))
            }
    }
}
