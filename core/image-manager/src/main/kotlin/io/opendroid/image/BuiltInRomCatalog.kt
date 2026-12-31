package io.opendroid.image

import io.opendroid.engine.api.EngineErrorCode
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Built-in downloadable/cacheable ROM definition shown in the Create Instance flow.
 */
data class BuiltInRomSpec(
    val id: String,
    val title: String,
    val subtitle: String,
    val badge: String,
    val androidVersion: String,
    val defaultInstanceName: String,
    val defaultPresetId: String,
    val includesGoogleServices: Boolean,
    val fileName: String,
    val downloadUrl: String,
    val fallbackUrls: List<String> = emptyList(),
    val expectedBytes: Long,
    val expectedSha256: String,
    val allowLocalVanillaReuse: Boolean = false,
)

data class RomDownloadProgress(
    val romId: String,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val bytesPerSecond: Long,
) {
    val fraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

object BuiltInRomCatalog {
    const val ID_COLOROS_13 = "coloros13_oppo"
    const val ID_ANDROID13_GAPPS = "a13_gapps"
    const val ID_ANDROID13_VANILLA = "a13_vanilla"
    const val ID_BUILTIN_GAPPS = "mindthegapps_13_arm64"

    private const val VANILLA_FILE = "waydroid-lineage20-vanilla.vrom"
    private const val VANILLA_URL = "https://github.com/GreyCodeNetwork/VOS/releases/download/rom-vanilla/waydroid-lineage20-vanilla.vrom"
    private const val VANILLA_MIRROR = "https://github.com/GreyCodeNetwork/VOS/releases/download/roms-a16-a17/VOS-Custom-a13lite64.vrom"
    private const val VANILLA_BYTES = 745_868_272L
    private const val VANILLA_SHA256 = "c3472800dad8a91eb57bf001e89b362c3a1854042c9cbe10a40866bf497d1dfa"

    private const val GAPPS_FILE = "waydroid-lineage20-gapps.vrom"
    private const val GAPPS_URL = "https://github.com/yoro1836/wayondroid/releases/download/rom-GAPPS/waydroid-lineage20-gapps.vrom"
    private const val GAPPS_MIRROR = "https://github.com/GreyCodeNetwork/VOS/releases/download/roms-a16-a17/VOS-Custom-a13gapps64.vrom"
    private const val GAPPS_BYTES = 1_157_079_790L
    private const val GAPPS_SHA256 = "2c5fed8e18a9c8b5857c12bc4f0b564a7501df1ba02163c7cd052bbe6a48cc57"

    /** Official MindTheGapps Android 13 ARM64 package — downloadable in-app without manual file hunting. */
    val builtInGapps: BuiltInRomSpec = BuiltInRomSpec(
        id = ID_BUILTIN_GAPPS,
        title = "MindTheGapps 13",
        subtitle = "Play 商店 · Play 服务 · GSF",
        badge = "GMS",
        androidVersion = "13",
        defaultInstanceName = "MindTheGapps 13",
        defaultPresetId = "host",
        includesGoogleServices = true,
        fileName = "MindTheGapps-13.0.0-arm64-20231025_200931.zip",
        downloadUrl = "https://github.com/MindTheGapps/13.0.0-arm64/releases/download/MindTheGapps-13.0.0-arm64-20231025_200931/MindTheGapps-13.0.0-arm64-20231025_200931.zip",
        fallbackUrls = emptyList(),
        expectedBytes = 385_146_857L,
        expectedSha256 = "",
        allowLocalVanillaReuse = false,
    )

    val entries: List<BuiltInRomSpec> = listOf(
        BuiltInRomSpec(
            id = ID_COLOROS_13,
            title = "ColorOS 13",
            subtitle = "OPPO Find X8 深度仿真 · Android 13",
            badge = "OPPO",
            androidVersion = "13",
            defaultInstanceName = "ColorOS 13",
            defaultPresetId = "oppo_find_x8",
            includesGoogleServices = false,
            fileName = VANILLA_FILE,
            downloadUrl = VANILLA_URL,
            fallbackUrls = listOf(VANILLA_MIRROR),
            expectedBytes = VANILLA_BYTES,
            expectedSha256 = VANILLA_SHA256,
            allowLocalVanillaReuse = true,
        ),
        BuiltInRomSpec(
            id = ID_ANDROID13_GAPPS,
            title = "Android 13 + Google",
            subtitle = "含 Play 商店与服务",
            badge = "GMS",
            androidVersion = "13",
            defaultInstanceName = "Android 13 · GMS",
            defaultPresetId = "host",
            includesGoogleServices = true,
            fileName = GAPPS_FILE,
            downloadUrl = GAPPS_URL,
            fallbackUrls = listOf(GAPPS_MIRROR),
            expectedBytes = GAPPS_BYTES,
            expectedSha256 = GAPPS_SHA256,
            allowLocalVanillaReuse = false,
        ),
        BuiltInRomSpec(
            id = ID_ANDROID13_VANILLA,
            title = "Android 13 精简版",
            subtitle = "纯净无 GMS · 占用更低",
            badge = "纯净",
            androidVersion = "13",
            defaultInstanceName = "Android 13",
            defaultPresetId = "host",
            includesGoogleServices = false,
            fileName = VANILLA_FILE,
            downloadUrl = VANILLA_URL,
            fallbackUrls = listOf(VANILLA_MIRROR),
            expectedBytes = VANILLA_BYTES,
            expectedSha256 = VANILLA_SHA256,
            allowLocalVanillaReuse = true,
        ),
    )

    fun findById(id: String): BuiltInRomSpec? =
        if (id == ID_BUILTIN_GAPPS) builtInGapps else entries.firstOrNull { it.id == id }

    /**
     * Resolves an already-cached local .vrom file matching [spec] inside [searchDirs] so users
     * never re-download an image already present on device.
     */
    fun findCachedFile(spec: BuiltInRomSpec, searchDirs: List<File>): File? {
        for (dir in searchDirs) {
            val exact = File(dir, spec.fileName)
            if (exact.isFile && exact.length() > MIN_VROM_BYTES) {
                return exact
            }
        }
        if (spec.includesGoogleServices) {
            for (dir in searchDirs) {
                val match = dir.listFiles { f ->
                    f.isFile && f.name.endsWith(".vrom", ignoreCase = true) &&
                        f.name.contains("gapps", ignoreCase = true) &&
                        f.length() > MIN_VROM_BYTES
                }.orEmpty().firstOrNull()
                if (match != null) return match
            }
        } else if (spec.allowLocalVanillaReuse) {
            for (dir in searchDirs) {
                val match = dir.listFiles { f ->
                    f.isFile && f.name.endsWith(".vrom", ignoreCase = true) &&
                        !f.name.contains("gapps", ignoreCase = true) &&
                        f.length() > MIN_VROM_BYTES
                }.orEmpty().sortedBy { it.name }.firstOrNull()
                if (match != null) return match
            }
        }
        return null
    }

    private const val MIN_VROM_BYTES = 100L * 1024L * 1024L
}

class RomDownloader(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
) {
    /**
     * Downloads [spec] into [targetDir]/[spec.fileName] atomically via `.part` staging, verifying
     * SHA-256 on the primary URL (and falling back cleanly to mirror URLs if primary fails).
     */
    suspend fun download(
        spec: BuiltInRomSpec,
        targetDir: File,
        onProgress: (RomDownloadProgress) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        targetDir.mkdirs()
        val destFile = File(targetDir, spec.fileName)
        if (destFile.isFile && destFile.length() > 0L) {
            if (spec.expectedSha256.isBlank() || sha256File(destFile).equals(spec.expectedSha256, ignoreCase = true)) {
                return@withContext Result.success(destFile)
            }
            destFile.delete()
        }

        val freeBytes = targetDir.usableSpace
        if (spec.expectedBytes > 0L && freeBytes in 1L until (spec.expectedBytes + DOWNLOAD_MARGIN_BYTES)) {
            return@withContext Result.failure(
                ImageException(
                    EngineErrorCode.NO_SPACE,
                    "存储空间不足：下载需约 ${(spec.expectedBytes + DOWNLOAD_MARGIN_BYTES) / MB} MB，当前可用 ${freeBytes / MB} MB",
                ),
            )
        }

        val candidates = listOf(spec.downloadUrl to spec.expectedSha256) +
            spec.fallbackUrls.map { it to "" }
        var lastError: Throwable? = null

        for ((urlStr, expectedHash) in candidates) {
            if (urlStr.isBlank()) continue
            val partFile = File(targetDir, ".${spec.fileName}.part.${System.nanoTime()}")
            try {
                downloadSingleUrl(
                    romId = spec.id,
                    urlString = urlStr,
                    partFile = partFile,
                    fallbackTotalBytes = spec.expectedBytes,
                    expectedSha256 = expectedHash,
                    onProgress = onProgress,
                )
                if (destFile.exists()) destFile.delete()
                if (!partFile.renameTo(destFile)) {
                    partFile.copyTo(destFile, overwrite = true)
                    partFile.delete()
                }
                return@withContext Result.success(destFile)
            } catch (e: CancellationException) {
                partFile.delete()
                throw e
            } catch (e: Exception) {
                partFile.delete()
                lastError = e
            }
        }

        Result.failure(
            lastError ?: ImageException(EngineErrorCode.IMAGE_INVALID, "下载失败，请检查网络连接"),
        )
    }

    private suspend fun downloadSingleUrl(
        romId: String,
        urlString: String,
        partFile: File,
        fallbackTotalBytes: Long,
        expectedSha256: String,
        onProgress: (RomDownloadProgress) -> Unit,
    ) = withContext(Dispatchers.IO) {
        var currentUrl = urlString
        var redirects = 0
        var conn: HttpURLConnection? = null
        try {
            while (true) {
                ensureActive()
                val next = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "OpenDroid/1.0")
                }
                val code = next.responseCode
                if (code in 301..308 && code != 304) {
                    val location = next.getHeaderField("Location")
                    next.disconnect()
                    if (location.isNullOrBlank() || redirects >= MAX_REDIRECTS) {
                        throw IOException("重定向次数过多或目标无效（HTTP $code）")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    next.disconnect()
                    throw IOException("下载源返回 HTTP $code")
                }
                conn = next
                break
            }

            val connection = conn ?: throw IOException("无法建立下载连接")
            val contentLength = connection.contentLengthLong.takeIf { it > 0L } ?: fallbackTotalBytes
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastTickNs = System.nanoTime()
            var lastTickBytes = 0L
            var speedBps = 0L

            connection.inputStream.buffered(BUFFER_BYTES).use { input ->
                partFile.outputStream().buffered(BUFFER_BYTES).use { output ->
                    val buf = ByteArray(BUFFER_BYTES)
                    while (true) {
                        ensureActive()
                        val read = input.read(buf)
                        if (read < 0) break
                        if (read == 0) continue
                        output.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        downloaded += read

                        val nowNs = System.nanoTime()
                        val elapsedNs = nowNs - lastTickNs
                        if (elapsedNs >= PROGRESS_INTERVAL_NS) {
                            val deltaBytes = downloaded - lastTickBytes
                            speedBps = (deltaBytes * 1_000_000_000L) / elapsedNs.coerceAtLeast(1L)
                            lastTickNs = nowNs
                            lastTickBytes = downloaded
                            onProgress(RomDownloadProgress(romId, downloaded, contentLength, speedBps))
                        }
                    }
                    output.flush()
                }
            }
            onProgress(RomDownloadProgress(romId, downloaded, contentLength.coerceAtLeast(downloaded), speedBps))

            if (expectedSha256.isNotBlank()) {
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(expectedSha256, ignoreCase = true)) {
                    throw ImageException(EngineErrorCode.IMAGE_INVALID, "下载镜像校验失败（SHA-256 不匹配）")
                }
            }
        } finally {
            conn?.disconnect()
        }
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(BUFFER_BYTES).use { input ->
            val buf = ByteArray(BUFFER_BYTES)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val MAX_REDIRECTS = 8
        private const val BUFFER_BYTES = 256 * 1024
        private const val PROGRESS_INTERVAL_NS = 250_000_000L
        private const val MB = 1024L * 1024L
        private const val DOWNLOAD_MARGIN_BYTES = 128L * MB
    }
}
