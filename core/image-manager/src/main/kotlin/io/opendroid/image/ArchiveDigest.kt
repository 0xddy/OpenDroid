package io.opendroid.image

import io.opendroid.engine.api.Digests.finishHex as sharedFinishHex
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/** Call from the IO dispatcher. Cancelling an inspection must also stop hashing a large ROM. */
internal suspend fun File.sha256Hex(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(256 * 1024)
    inputStream().use { input ->
        while (true) {
            coroutineContext.ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.finishHex()
}

internal fun MessageDigest.finishHex(): String = sharedFinishHex()
