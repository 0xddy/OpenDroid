package io.opendroid.engine.api

import java.security.MessageDigest
import java.util.Locale

/**
 * Shared lowercase SHA-256 hex digest helpers used across image verification,
 * guest overlays, incident fingerprinting, and diagnostic anonymization.
 */
object Digests {
    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()

    fun sha256Hex(text: String): String =
        sha256Hex(text.toByteArray(Charsets.UTF_8))

    fun sha256Short(text: String, byteCount: Int = 10): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .take(byteCount)
            .joinToString("") { "%02x".format(Locale.ROOT, it) }

    fun ByteArray.toLowerHex(): String =
        joinToString("") { "%02x".format(Locale.ROOT, it) }

    fun MessageDigest.finishHex(): String = digest().toLowerHex()
}
