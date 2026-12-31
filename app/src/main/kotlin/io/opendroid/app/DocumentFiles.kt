package io.opendroid.app

import android.content.ContentResolver
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

internal fun ContentResolver.displayNameOf(uri: Uri): String? = runCatching {
    query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull()

internal fun PackageManager.archivePackageName(apk: File): String? = runCatching {
    val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getPackageArchiveInfo(apk.absolutePath, PackageManager.PackageInfoFlags.of(0L))
    } else {
        @Suppress("DEPRECATION")
        getPackageArchiveInfo(apk.absolutePath, 0)
    }
    info?.packageName
}.getOrNull()

private val unsafeFileName = Regex("[^A-Za-z0-9._-]")

internal fun String.asLibraryFileName(extension: String): String {
    val name = replace(unsafeFileName, "_")
    return if (name.endsWith(".$extension", ignoreCase = true)) name else "$name.$extension"
}

/** Call on IO. The caller owns the temporary destination until validation succeeds. */
internal suspend fun ContentResolver.copyDocumentTo(uri: Uri, target: File, readError: String) {
    val input = openInputStream(uri) ?: throw IOException(readError)
    input.use { it.copyCancellableTo(target) }
}

internal suspend fun InputStream.copyCancellableTo(target: File) {
    val buffer = ByteArray(256 * 1024)
    target.outputStream().buffered(buffer.size).use { output ->
        while (true) {
            coroutineContext.ensureActive()
            val count = read(buffer)
            if (count == -1) break
            output.write(buffer, 0, count)
        }
    }
}

/** Only publish a complete, validated file. Keep the original if copying or validation fails. */
internal suspend inline fun <T> File.replaceFromStaging(prepare: (File) -> T): T {
    // Keep the archive name visible for legacy add-on version detection.
    val staging = File.createTempFile(".$name.", ".part", requireNotNull(parentFile))
    try {
        val result = prepare(staging)
        coroutineContext.ensureActive()
        if (!staging.renameTo(this)) throw IOException("无法替换 $name，已保留原文件")
        return result
    } finally {
        staging.delete()
    }
}

/** Reuse the same Downloads snapshot for every library in a refresh. */
internal fun File.libraryFiles(
    extension: String,
    downloads: List<File>,
    includeDownload: (File) -> Boolean = { true },
): List<File> = (listFiles().orEmpty().asSequence() + downloads.asSequence().filter(includeDownload))
    .filter { it.name.endsWith(".$extension", ignoreCase = true) && it.isFile }
    .distinct()
    .sortedBy { it.name }
    .toList()
