package io.opendroid.engine.api

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Shared atomic temp-file-and-rename helpers ensuring partially written config,
 * descriptor, or guest overlay files never corrupt live state on disk.
 */
object AtomicFiles {
    @Throws(IOException::class)
    fun replace(
        dest: File,
        chmodFn: ((File, Int) -> Unit)? = null,
        mode: Int = 0,
        write: (OutputStream) -> Unit,
    ) {
        val dir = dest.parentFile ?: throw IOException("Missing parent directory for ${dest.absolutePath}")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Failed to create parent directory for ${dest.absolutePath}")
        }
        val tmp = File.createTempFile(".${dest.name}.", ".tmp", dir)
        try {
            tmp.outputStream().use(write)
            if (chmodFn != null && mode != 0) chmodFn(tmp, mode)
            moveReplacing(tmp, dest)
            if (chmodFn != null && mode != 0) chmodFn(dest, mode)
        } finally {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
        }
    }

    @Throws(IOException::class)
    fun writeBytes(
        dest: File,
        content: ByteArray,
        chmodFn: ((File, Int) -> Unit)? = null,
        mode: Int = 0,
    ) {
        replace(dest, chmodFn, mode) { it.write(content) }
    }

    @Throws(IOException::class)
    fun writeText(
        dest: File,
        content: String,
        chmodFn: ((File, Int) -> Unit)? = null,
        mode: Int = 0,
    ) {
        writeBytes(dest, content.toByteArray(Charsets.UTF_8), chmodFn, mode)
    }

    @Throws(IOException::class)
    fun moveReplacing(source: File, dest: File) {
        try {
            Files.move(
                source.toPath(),
                dest.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: UnsupportedOperationException) {
            Files.move(source.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
