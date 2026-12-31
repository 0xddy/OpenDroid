package io.opendroid.image

import java.io.DataInputStream
import java.io.File
import java.util.Properties
import java.util.zip.ZipFile

/** MindTheGapps declares its target SDK and ABI in the archive's top-level build.prop. */
object GappsVersion {
    fun apiLevel(file: File): Int? = runCatching { ZipFile(file).use { read(it, file.name) } }.getOrNull()

    fun read(zip: ZipFile, fileName: String): Int? {
        val entry = zip.getEntry("build.prop")
        // The original Android 13 Range downloader discarded build.prop. Only that legacy
        // cache name has a known default. An embedded declaration always takes precedence.
        if (entry == null) return if (fileName == "MindTheGapps-13-Core-PlayStore.zip") 33 else null
        if (entry.size !in 1L..4096L) return null
        val bytes = ByteArray(entry.size.toInt())
        DataInputStream(zip.getInputStream(entry)).use { input ->
            input.readFully(bytes)
            if (input.read() != -1) return null
        }
        val props = Properties().apply { load(bytes.inputStream()) }
        if (props.getProperty("arch") != "arm64") return null
        val api = props.getProperty("version")?.toIntOrNull() ?: return null
        val release = props.getProperty("version_nice")?.substringBefore('.')
        if (release != null && release != (api - 20).toString()) return null
        return api.takeIf { it in 33..37 }
    }
}
