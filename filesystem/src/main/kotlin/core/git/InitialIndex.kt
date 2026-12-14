package core.git

import org.scobca.githubclient.contracts.TreeFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Seed only the stat cache of Git's freshly created v2 index. Git owns it after initialization. */
internal object InitialIndex {
    const val BASE_TIME = 946684800
    const val PREFIX = "ghfs-blob:"
    private const val ENTRY_HEADER = 62
    private const val SHA_LENGTH = 20

    fun populate(index: Path, root: Path, entries: List<TreeFile>) {
        val bytes = Files.readAllBytes(index)
        val buffer = ByteBuffer.wrap(bytes)
        require(buffer.int == 0x44495243 && buffer.int == 2) { "Expected Git index v2 (SHA-1)" }
        val count = buffer.int
        val files = entries.associateBy { it.path }
        require(count == entries.size && count == files.size) { "Tree listing differs from Git index" }
        var offset = buffer.position()
        repeat(count) {
            val start = offset + ENTRY_HEADER
            var end = start
            while (bytes[end] != 0.toByte()) end++
            val name = bytes.decodeToString(start, end, throwOnInvalidSequence = true)
            val file = requireNotNull(files[name]) { "Missing tree entry: $name" }
            val sha = HexFormat.of().formatHex(bytes, offset + 40, offset + 60)
            val mode = buffer.getInt(offset + 24).toString(8)
            require(file.sha == sha && file.mode == mode && file.size >= 0) { "Git tree mismatch: $name" }
            require(name.split('/').none { it == ".." || it == "." || it.isEmpty() || it.equals(".git", true) })
            val path = root.resolve(name)
            Files.createDirectories(path.parent)
            when (mode) {
                "160000" -> Files.createDirectory(path)
                "100644", "100755", "120000" ->
                    Files.createSymbolicLink(path, Path.of("$PREFIX$mode:${file.size}:$sha"))
                else -> throw IllegalArgumentException("Unsupported Git mode $mode at $name")
            }
            // gitformat-index(5): mtime seconds at +8, size at +36, entries padded to 8 bytes.
            buffer.putInt(offset + 8, BASE_TIME)
            buffer.putInt(offset + 36, file.size.toInt())
            offset += (end - offset + 8) and -8
        }
        val checksum = MessageDigest.getInstance("SHA-1")
        checksum.update(bytes, 0, bytes.size - SHA_LENGTH)
        checksum.digest().copyInto(bytes, bytes.size - SHA_LENGTH)
        Files.write(index, bytes)
    }
}
