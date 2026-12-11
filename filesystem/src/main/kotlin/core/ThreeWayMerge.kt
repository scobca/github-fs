package core

import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

internal data class MergeResult(val content: ByteArray?, val conflict: Boolean, val markers: Boolean = false)

internal object ThreeWayMerge {
    // Limit the cost of line-based merging. Other files still support explicit side selection.
    private const val TEXT_LIMIT = 8 * 1024 * 1024
    private val marker = Regex("(?m)^(<<<<<<< LOCAL|[|]{7} BASE|=======|>>>>>>> REMOTE)\\r?$")

    fun hasMarkers(bytes: ByteArray) = marker.containsMatchIn(bytes.decodeToString())

    fun merge(base: ByteArray?, local: ByteArray?, remote: ByteArray?): MergeResult {
        if (local.contentEquals(remote) || remote.contentEquals(base)) return MergeResult(local, false)
        if (local.contentEquals(base)) return MergeResult(remote, false)
        val unresolved = MergeResult(local, true)
        if (base == null || local == null || remote == null) return unresolved
        if (listOf(base, local, remote).any { !isText(it) }) return unresolved
        return try {
            mergeText(base, local, remote) ?: unresolved
        } catch (_: IOException) {
            // Git may be unavailable. Never guess which version to discard.
            unresolved
        }
    }

    private fun isText(bytes: ByteArray): Boolean {
        if (bytes.size > TEXT_LIMIT || 0.toByte() in bytes) return false
        return try {
            bytes.decodeToString(throwOnInvalidSequence = true)
            true
        } catch (_: java.nio.charset.CharacterCodingException) {
            false
        }
    }

    private fun mergeText(base: ByteArray, local: ByteArray, remote: ByteArray): MergeResult? {
        val dir = Files.createTempDirectory("ghfs-merge-")
        val ours = dir.resolve("local")
        val ancestor = dir.resolve("base")
        val theirs = dir.resolve("remote")
        try {
            Files.write(ours, local)
            Files.write(ancestor, base)
            Files.write(theirs, remote)
            val process = ProcessBuilder(
                "git", "merge-file", "--diff3", "-L", "LOCAL", "-L", "BASE", "-L", "REMOTE",
                "local", "base", "remote",
            ).directory(dir.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                if (!process.waitFor(15, TimeUnit.SECONDS)) return null
                val status = process.exitValue()
                if (status !in 0..127) return null
                val result = Files.readAllBytes(ours)
                if (status > 0 && !hasMarkers(result)) return null
                return MergeResult(result, status > 0, status > 0)
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } finally {
            listOf(ours, ancestor, theirs, dir).forEach { Files.deleteIfExists(it) }
        }
    }
}
