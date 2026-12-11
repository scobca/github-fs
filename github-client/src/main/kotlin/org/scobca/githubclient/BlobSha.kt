package org.scobca.githubclient

import java.security.MessageDigest
import java.util.HexFormat

fun blobSha(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-1")
    digest.update("blob ${bytes.size}\u0000".toByteArray())
    return HexFormat.of().formatHex(digest.digest(bytes))
}
