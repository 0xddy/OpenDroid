package io.opendroid.image

import io.opendroid.engine.api.EngineErrorCode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Built-in downloadable/cacheable ROM or system add-on definition.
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
    val coreGappsRangeTrim: Boolean = false,
    val pageSizes: List<Int> = listOf(4096),
    val fullArchiveSha256: String = "",
) {
    val apiLevel: Int get() = androidVersion.toInt() + 20

    internal fun matchesRom(file: File): Boolean {
        val manifest = DefaultImageManager.peekManifest(file) ?: return false
        return manifest.kind == "waydroid" && manifest.apiLevel == apiLevel &&
            manifest.androidVersion == androidVersion && manifest.pageSizes.toSet() == pageSizes.toSet()
    }
}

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

    const val ID_GAPPS_CORE = "gapps_13_play_core"
    const val ID_GAPPS_FULL = "mindthegapps_13_arm64"
    const val ID_BUILTIN_GAPPS = ID_GAPPS_CORE

    const val ID_APP_AURORA_STORE = "app_aurora_store"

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

    private const val MINDTHEGAPPS_URL =
        "https://github.com/MindTheGapps/13.0.0-arm64/releases/download/MindTheGapps-13.0.0-arm64-20231025_200931/MindTheGapps-13.0.0-arm64-20231025_200931.zip"

    /** Built-in slim Google Play Store + Play Services + GSF core package (~89 MB via HTTP Range). */
    val builtInGappsCore: BuiltInRomSpec = BuiltInRomSpec(
        id = ID_GAPPS_CORE,
        title = "Google Play 核心包 · Android 13",
        subtitle = "Play 商店 · Play 服务 · GSF",
        badge = "推荐",
        androidVersion = "13",
        defaultInstanceName = "Google Play 核心包",
        defaultPresetId = "host",
        includesGoogleServices = true,
        fileName = "MindTheGapps-13-Core-PlayStore.zip",
        downloadUrl = MINDTHEGAPPS_URL,
        fallbackUrls = emptyList(),
        expectedBytes = 93_000_000L,
        expectedSha256 = "",
        allowLocalVanillaReuse = false,
        coreGappsRangeTrim = true,
    )

    /** Official full MindTheGapps Android 13 ARM64 package (367 MB). */
    val builtInGappsFull: BuiltInRomSpec = BuiltInRomSpec(
        id = ID_GAPPS_FULL,
        title = "MindTheGapps 13 完整包",
        subtitle = "完整 Google 套件 · 语音与助手",
        badge = "完整",
        androidVersion = "13",
        defaultInstanceName = "MindTheGapps 13",
        defaultPresetId = "host",
        includesGoogleServices = true,
        fileName = "MindTheGapps-13.0.0-arm64-20231025_200931.zip",
        downloadUrl = MINDTHEGAPPS_URL,
        fallbackUrls = emptyList(),
        expectedBytes = 385_146_857L,
        expectedSha256 = "",
        allowLocalVanillaReuse = false,
        coreGappsRangeTrim = false,
    )

    /** Default GApps package used when enabling Google Services automatically. */
    val builtInGapps: BuiltInRomSpec = builtInGappsCore

    private fun corePackage(
        release: Int,
        build: String,
        assetId: Long,
        coreBytes: Long,
        fullSha256: String,
    ): BuiltInRomSpec {
        val repo = "MindTheGapps/$release.0.0-arm64"
        val tag = "MindTheGapps-$release.0.0-arm64-$build"
        return builtInGappsCore.copy(
            id = "gapps_${release}_play_core",
            title = "Google Play 核心包 · Android $release",
            androidVersion = release.toString(),
            fileName = "MindTheGapps-$release-Core-PlayStore.zip",
            downloadUrl = "https://github.com/$repo/releases/download/$tag/$tag.zip",
            fallbackUrls = listOf("https://api.github.com/repos/$repo/releases/assets/$assetId"),
            expectedBytes = coreBytes,
            fullArchiveSha256 = fullSha256,
        )
    }

    val builtInGappsPackages: List<BuiltInRomSpec> = listOf(
        builtInGappsCore,
        builtInGappsFull,
        corePackage(
            15, "20260915_032013", 564782336, 136_952_677L,
            "e979601ef70b03d9214ea24ca7a103cb408ab102718fff38ec170a6ca03e263d",
        ),
        corePackage(
            16, "20261023_034858", 667884217, 159_164_189L,
            "6929593937cd85541228e4e5db9cbb5455338bf33c75eabf610de632ac155810",
        ),
    )

    fun coreGappsFor(apiLevel: Int): BuiltInRomSpec? =
        builtInGappsPackages.firstOrNull { it.coreGappsRangeTrim && it.apiLevel == apiLevel }

    /** Open-source GPL-3.0 Aurora Store (anonymous Google Play Market client, 9.5 MB). */
    val builtInAuroraStore: BuiltInRomSpec = BuiltInRomSpec(
        id = ID_APP_AURORA_STORE,
        title = "Aurora Store（免登录谷歌市场）",
        subtitle = "开源直连 Google Play · 无需谷歌账号",
        badge = "应用市场",
        androidVersion = "13",
        defaultInstanceName = "Aurora Store",
        defaultPresetId = "host",
        includesGoogleServices = false,
        fileName = "AuroraStore-4.8.6.apk",
        downloadUrl = "https://f-droid.org/repo/com.aurora.store_78.apk",
        fallbackUrls = emptyList(),
        expectedBytes = 10_000_518L,
        expectedSha256 = "",
        allowLocalVanillaReuse = false,
    )

    val builtInPresetApps: List<BuiltInRomSpec> = listOf(
        builtInAuroraStore,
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

    fun preferredRom(hostPageSize: Int): BuiltInRomSpec? =
        entries.firstOrNull { hostPageSize in it.pageSizes }

    fun findById(id: String): BuiltInRomSpec? =
        entries.firstOrNull { it.id == id }
            ?: builtInGappsPackages.firstOrNull { it.id == id }
            ?: builtInPresetApps.firstOrNull { it.id == id }

    /**
     * Resolves an already-cached local .vrom file matching [spec] inside [searchDirs] so users
     * never re-download an image already present on device.
     */
    fun findCachedFile(spec: BuiltInRomSpec, searchDirs: List<File>): File? {
        for (dir in searchDirs) {
            val exact = File(dir, spec.fileName)
            if (exact.isFile && exact.length() > MIN_VROM_BYTES && spec.matchesRom(exact)) {
                return exact
            }
        }
        if (spec.includesGoogleServices) {
            for (dir in searchDirs) {
                val match = dir.listFiles { f ->
                    f.isFile && f.name.endsWith(".vrom", ignoreCase = true) &&
                        f.name.contains("gapps", ignoreCase = true) &&
                        f.length() > MIN_VROM_BYTES && spec.matchesRom(f)
                }.orEmpty().firstOrNull()
                if (match != null) return match
            }
        } else if (spec.allowLocalVanillaReuse) {
            for (dir in searchDirs) {
                val match = dir.listFiles { f ->
                    f.isFile && f.name.endsWith(".vrom", ignoreCase = true) &&
                        !f.name.contains("gapps", ignoreCase = true) &&
                        f.length() > MIN_VROM_BYTES && spec.matchesRom(f)
                }.orEmpty().sortedBy { it.name }.firstOrNull()
                if (match != null) return match
            }
        }
        return null
    }

    fun findCachedAddonFile(spec: BuiltInRomSpec, searchDirs: List<File>): File? {
        for (dir in searchDirs) {
            val exact = File(dir, spec.fileName)
            if (exact.isFile && exact.length() > 1024L * 1024L &&
                (!spec.includesGoogleServices || GappsVersion.apiLevel(exact) == spec.apiLevel)
            ) {
                return exact
            }
        }
        return null
    }

    internal fun isCoreGappsEntry(entryName: String): Boolean {
        val low = entryName.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)
        if (entryName == "build.prop") return true
        if (low.isEmpty() || low.endsWith("/") || low.contains("..")) return false
        if (CORE_EXCLUDED_TOKENS.any { it in low }) return false
        return CORE_ALLOWED_PREFIXES.any { low.startsWith(it) }
    }

    private val CORE_ALLOWED_PREFIXES = listOf(
        "system/product/priv-app/",
        "system/product/app/",
        "system/product/etc/permissions/",
        "system/product/etc/default-permissions/",
        "system/product/etc/sysconfig/",
        "system/product/etc/security/",
        "system/product/framework/",
        "system/product/overlay/",
        "system/product/lib/",
        "system/product/lib64/",
        "system/system_ext/priv-app/",
        "system/system_ext/app/",
        "system/system_ext/etc/permissions/",
        "system/system_ext/etc/sysconfig/",
        "system/system_ext/framework/",
        "system/priv-app/",
        "system/app/",
        "system/etc/permissions/",
    )

    private val CORE_EXCLUDED_TOKENS = listOf(
        "velvet",
        "speechservicesbygoogle",
        "talkback",
        "markupgoogle",
        "androidautostub",
        "setupwizard",
        "prebuiltexchange",
    )

    private const val MIN_VROM_BYTES = 100L * 1024L * 1024L
}

class RomDownloader(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
) {
    /**
     * Downloads [spec] into [targetDir]/[spec.fileName] atomically via `.part` staging.
     * When [spec.coreGappsRangeTrim] is true, uses HTTP Range requests to fetch ONLY the core
     * Google Play Store + Play Services + GSF entries (~89 MB instead of 367 MB), falling back
     * to a full download cleanly if the server does not support HTTP Range.
     */
    suspend fun download(
        spec: BuiltInRomSpec,
        targetDir: File,
        onProgress: (RomDownloadProgress) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        targetDir.mkdirs()
        val destFile = File(targetDir, spec.fileName)
        if (destFile.isFile && destFile.length() > 0L) {
            val matchesGapps = !spec.coreGappsRangeTrim || GappsVersion.apiLevel(destFile) == spec.apiLevel
            if (matchesGapps && (spec.expectedSha256.isBlank() || sha256File(destFile).equals(spec.expectedSha256, ignoreCase = true))) {
                return@withContext Result.success(destFile)
            }
            destFile.delete()
        }

        val freeBytes = targetDir.usableSpace
        val margin = if (spec.expectedBytes < 100L * MB) 24L * MB else DOWNLOAD_MARGIN_BYTES
        if (spec.expectedBytes > 0L && freeBytes in 1L until (spec.expectedBytes + margin)) {
            return@withContext Result.failure(
                ImageException(
                    EngineErrorCode.NO_SPACE,
                    "存储空间不足：下载需约 ${(spec.expectedBytes + margin) / MB} MB，当前可用 ${freeBytes / MB} MB",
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
                if (spec.coreGappsRangeTrim) {
                    val rangeOk = tryDownloadCoreGappsViaRange(
                        romId = spec.id,
                        urlString = urlStr,
                        partFile = partFile,
                        onProgress = onProgress,
                    )
                    if (!rangeOk) {
                        partFile.delete()
                        downloadSingleUrl(
                            romId = spec.id,
                            urlString = urlStr,
                            partFile = partFile,
                            fallbackTotalBytes = spec.expectedBytes,
                            expectedSha256 = spec.fullArchiveSha256.ifBlank { expectedHash },
                            onProgress = onProgress,
                        )
                    }
                } else {
                    downloadSingleUrl(
                        romId = spec.id,
                        urlString = urlStr,
                        partFile = partFile,
                        fallbackTotalBytes = spec.expectedBytes,
                        expectedSha256 = expectedHash,
                        onProgress = onProgress,
                    )
                }
                if (spec.coreGappsRangeTrim && GappsVersion.apiLevel(partFile) != spec.apiLevel) {
                    throw ImageException(EngineErrorCode.IMAGE_INVALID, "Google 服务包与 Android ${spec.androidVersion} 不匹配")
                }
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

    private data class RemoteZipEntryMeta(
        val name: String,
        val method: Int,
        val crc32: Long,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHeaderOffset: Long,
    )

    /**
     * Fetches the ZIP Central Directory via HTTP Range, selects only the core Google Play Store &
     * Play Services entries (~89 MB), downloads each entry's byte slice with CRC-32 verification,
     * and writes a valid clean ZIP into [partFile]. Returns false if server doesn't support Range.
     */
    private suspend fun tryDownloadCoreGappsViaRange(
        romId: String,
        urlString: String,
        partFile: File,
        onProgress: (RomDownloadProgress) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val (resolvedUrl, totalRemoteBytes) = resolveRedirectAndLength(urlString) ?: return@withContext false
        if (totalRemoteBytes <= 64L) return@withContext false

        val tailSize = minOf(65_536L, totalRemoteBytes)
        val tailStart = totalRemoteBytes - tailSize
        val tailBytes = fetchRangeBytes(resolvedUrl, tailStart, totalRemoteBytes - 1L) ?: return@withContext false

        val eocdIdx = findLastSignature(tailBytes, 0x06054b50)
        if (eocdIdx < 0 || eocdIdx + 22 > tailBytes.size) return@withContext false

        val eocdBuf = ByteBuffer.wrap(tailBytes, eocdIdx, 22).slice().order(ByteOrder.LITTLE_ENDIAN)
        val cdSize = eocdBuf.getInt(12).toLong() and 0xFFFF_FFFFL
        val cdOffset = eocdBuf.getInt(16).toLong() and 0xFFFF_FFFFL
        if (cdSize <= 0L || cdSize == 0xFFFF_FFFFL || cdOffset == 0xFFFF_FFFFL ||
            cdSize > 4L * MB || cdOffset + cdSize > totalRemoteBytes
        ) {
            return@withContext false
        }

        val cdBytes = if (cdOffset >= tailStart && (cdOffset - tailStart + cdSize) <= tailBytes.size) {
            tailBytes.copyOfRange((cdOffset - tailStart).toInt(), (cdOffset - tailStart + cdSize).toInt())
        } else {
            fetchRangeBytes(resolvedUrl, cdOffset, cdOffset + cdSize - 1L) ?: return@withContext false
        }

        val kept = parseCentralDirectory(cdBytes).filter { BuiltInRomCatalog.isCoreGappsEntry(it.name) }
        if (kept.any { it.name == "build.prop" && it.uncompressedSize !in 1L..4096L }) return@withContext false
        if (kept.isEmpty() || kept.any { it.method != ZipEntry.STORED && it.method != ZipEntry.DEFLATED }) {
            return@withContext false
        }

        val totalSelectedBytes = kept.sumOf { it.compressedSize.coerceAtLeast(0L) }
        var downloaded = 0L
        var lastTickNs = System.nanoTime()
        var lastTickBytes = 0L
        var speedBps = 0L

        ZipOutputStream(partFile.outputStream().buffered(BUFFER_BYTES)).use { zos ->
            zos.setLevel(Deflater.BEST_SPEED)
            for (entry in kept) {
                ensureActive()
                // Read 30-byte local file header to find exact local filename + extra length.
                val lfhBytes = fetchRangeBytes(resolvedUrl, entry.localHeaderOffset, entry.localHeaderOffset + 29L)
                    ?: throw IOException("读取本地头失败：${entry.name}")
                if (lfhBytes.size < 30) throw IOException("本地头长度异常：${entry.name}")
                val lfh = ByteBuffer.wrap(lfhBytes).order(ByteOrder.LITTLE_ENDIAN)
                if (lfh.getInt(0) != 0x04034b50) throw IOException("本地头签名无效：${entry.name}")
                val localNameLen = lfh.getShort(26).toInt() and 0xFFFF
                val localExtraLen = lfh.getShort(28).toInt() and 0xFFFF
                val dataStart = entry.localHeaderOffset + 30L + localNameLen + localExtraLen
                val dataEnd = dataStart + entry.compressedSize - 1L

                zos.putNextEntry(ZipEntry(entry.name))
                val crc = CRC32()

                if (entry.compressedSize > 0L) {
                    val conn = openRangeStream(resolvedUrl, dataStart, dataEnd)
                        ?: throw IOException("Range 下载失败：${entry.name}")
                    try {
                        val inflater = if (entry.method == ZipEntry.DEFLATED) Inflater(true) else null
                        try {
                            conn.inputStream.buffered(BUFFER_BYTES).use { input ->
                                val inBuf = ByteArray(BUFFER_BYTES)
                                val outBuf = ByteArray(BUFFER_BYTES)
                                while (true) {
                                    ensureActive()
                                    val n = input.read(inBuf)
                                    if (n < 0) break
                                    if (n == 0) continue
                                    downloaded += n
                                    if (inflater != null) {
                                        inflater.setInput(inBuf, 0, n)
                                        while (true) {
                                            val produced = inflater.inflate(outBuf)
                                            if (produced > 0) {
                                                crc.update(outBuf, 0, produced)
                                                zos.write(outBuf, 0, produced)
                                            } else {
                                                break
                                            }
                                        }
                                    } else {
                                        crc.update(inBuf, 0, n)
                                        zos.write(inBuf, 0, n)
                                    }
                                    val nowNs = System.nanoTime()
                                    val elapsedNs = nowNs - lastTickNs
                                    if (elapsedNs >= PROGRESS_INTERVAL_NS) {
                                        val deltaBytes = downloaded - lastTickBytes
                                        speedBps = (deltaBytes * 1_000_000_000L) / elapsedNs.coerceAtLeast(1L)
                                        lastTickNs = nowNs
                                        lastTickBytes = downloaded
                                        onProgress(RomDownloadProgress(romId, downloaded, totalSelectedBytes, speedBps))
                                    }
                                }
                            }
                        } finally {
                            inflater?.end()
                        }
                    } finally {
                        conn.disconnect()
                    }
                }
                if (crc.value != entry.crc32) {
                    throw ImageException(EngineErrorCode.IMAGE_INVALID, "核心组件校验失败：${entry.name}")
                }
                zos.closeEntry()
            }
            zos.flush()
        }
        onProgress(RomDownloadProgress(romId, totalSelectedBytes, totalSelectedBytes, speedBps))
        true
    }

    private fun resolveRedirectAndLength(urlString: String): Pair<String, Long>? {
        var currentUrl = urlString
        var redirects = 0
        while (true) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                requestMethod = "GET"
                setRequestProperty("User-Agent", "OpenDroid/1.0")
                setRequestProperty("Accept", "application/octet-stream")
                setRequestProperty("Range", "bytes=0-0")
            }
            try {
                val code = conn.responseCode
                if (code in 301..308 && code != 304) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    if (redirects >= MAX_REDIRECTS) return null
                    currentUrl = URL(URL(currentUrl), loc).toString()
                    redirects++
                    continue
                }
                if (code != HttpURLConnection.HTTP_PARTIAL) return null
                // Drain the single probe byte so persistent connections stay clean.
                runCatching { conn.inputStream.use { it.read() } }
                // Parse exact total length from `Content-Range: bytes 0-0/<total>`
                val contentRange = conn.getHeaderField("Content-Range") ?: return null
                val total = contentRange.substringAfter('/', "").trim().toLongOrNull() ?: return null
                return if (total > 0L) currentUrl to total else null
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun openRangeStream(urlString: String, start: Long, endInclusive: Long): HttpURLConnection? {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            requestMethod = "GET"
            setRequestProperty("User-Agent", "OpenDroid/1.0")
            setRequestProperty("Accept", "application/octet-stream")
            setRequestProperty("Range", "bytes=$start-$endInclusive")
        }
        val code = conn.responseCode
        if (code != HttpURLConnection.HTTP_PARTIAL) {
            conn.disconnect()
            return null
        }
        return conn
    }

    private fun fetchRangeBytes(urlString: String, start: Long, endInclusive: Long): ByteArray? {
        val conn = openRangeStream(urlString, start, endInclusive) ?: return null
        return try {
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream((endInclusive - start + 1L).coerceAtMost(4L * MB).toInt())
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun findLastSignature(bytes: ByteArray, sigLe: Int): Int {
        val b0 = (sigLe and 0xFF).toByte()
        val b1 = ((sigLe ushr 8) and 0xFF).toByte()
        val b2 = ((sigLe ushr 16) and 0xFF).toByte()
        val b3 = ((sigLe ushr 24) and 0xFF).toByte()
        for (i in (bytes.size - 22) downTo 0) {
            if (bytes[i] == b0 && bytes[i + 1] == b1 && bytes[i + 2] == b2 && bytes[i + 3] == b3) {
                return i
            }
        }
        return -1
    }

    private fun parseCentralDirectory(cdBytes: ByteArray): List<RemoteZipEntryMeta> {
        val out = mutableListOf<RemoteZipEntryMeta>()
        val buf = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 0
        while (pos + 46 <= cdBytes.size) {
            if (buf.getInt(pos) != 0x02014b50) break
            val method = buf.getShort(pos + 10).toInt() and 0xFFFF
            val crc = buf.getInt(pos + 16).toLong() and 0xFFFF_FFFFL
            val compSize = buf.getInt(pos + 20).toLong() and 0xFFFF_FFFFL
            val uncompSize = buf.getInt(pos + 24).toLong() and 0xFFFF_FFFFL
            val nameLen = buf.getShort(pos + 28).toInt() and 0xFFFF
            val extraLen = buf.getShort(pos + 30).toInt() and 0xFFFF
            val commentLen = buf.getShort(pos + 32).toInt() and 0xFFFF
            val localOffset = buf.getInt(pos + 42).toLong() and 0xFFFF_FFFFL
            if (pos + 46 + nameLen > cdBytes.size) break
            val name = String(cdBytes, pos + 46, nameLen, Charsets.UTF_8)
            out.add(RemoteZipEntryMeta(name, method, crc, compSize, uncompSize, localOffset))
            pos += 46 + nameLen + extraLen + commentLen
        }
        return out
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
                    setRequestProperty("Accept", "application/octet-stream")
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
