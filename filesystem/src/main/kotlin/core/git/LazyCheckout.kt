package core.git

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*
import java.nio.file.attribute.FileTime
import java.util.Base64

internal data class LazyBlob(val mode: String, val size: Long, val sha: String)

/** Only private backing paths contain placeholder links. Never follow one on the host. */
internal class LazyCheckout(private val workspace: GitWorkspace) {
    private val root = workspace.files
    private val linkPrefix = "ghfs-link:"

    fun path(name: String): Path {
        if (name == "/") return root
        require(name.startsWith('/'))
        var path = root
        for (part in name.drop(1).split('/')) {
            require(part.isNotEmpty() && part != "." && part != "..")
            if (Files.isSymbolicLink(path)) throw java.nio.file.NotDirectoryException(name)
            path = path.resolve(part)
        }
        return path
    }

    fun blob(path: Path): LazyBlob? {
        if (!Files.isSymbolicLink(path)) return null
        val target = Files.readSymbolicLink(path).toString()
        if (!target.startsWith(InitialIndex.PREFIX)) return null
        val (mode, size, sha) = target.removePrefix(InitialIndex.PREFIX).split(':')
        return LazyBlob(mode, size.toLong(), sha)
    }

    fun link(target: String, path: Path) {
        val encoded = Base64.getUrlEncoder().encodeToString(target.toByteArray())
        Files.createSymbolicLink(path, Path.of(linkPrefix + encoded))
    }

    fun readLink(path: Path): ByteArray {
        val entry = blob(path)
        if (entry == null) {
            val encoded = Files.readSymbolicLink(path).toString()
            require(encoded.startsWith(linkPrefix))
            return Base64.getUrlDecoder().decode(encoded.removePrefix(linkPrefix))
        }
        require(entry.mode == "120000")
        val temp = Files.createTempFile(workspace.home, "link-", ".tmp")
        return try {
            workspace.materialize(entry.sha, temp)
            Files.readAllBytes(temp)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    fun hydrate(path: Path, truncate: Boolean = false): Path {
        val entry = blob(path)
        if (entry == null) {
            require(!Files.isSymbolicLink(path))
            return path
        }
        require(entry.mode != "120000")
        val temp = Files.createTempFile(workspace.home, "blob-", ".tmp")
        try {
            if (!truncate) {
                workspace.materialize(entry.sha, temp)
                if (Files.size(temp) != entry.size) throw IOException("Blob size mismatch for $path")
                Files.setLastModifiedTime(temp, FileTime.fromMillis(InitialIndex.BASE_TIME * 1000L))
            }
            Files.setAttribute(temp, "unix:mode", entry.mode.toInt(8) and 511, NOFOLLOW_LINKS)
            Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
            return path
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
