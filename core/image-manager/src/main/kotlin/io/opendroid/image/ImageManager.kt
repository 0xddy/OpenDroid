package io.opendroid.image

import io.opendroid.engine.api.EngineErrorCode
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class VromManifest(
    val kind: String,
    val displayName: String,
    val androidVersion: String,
    val apiLevel: Int,
    val description: String = "",
    val supportedAbis: List<String>,
    val sha256: Map<String, String>,
    val pageSizes: List<Int> = listOf(ImageCompatibility.PAGE_4K),
)

data class VromInspection(
    val filePath: String,
    val fileName: String,
    val fileSizeBytes: Long,
    val estimatedUnpackBytes: Long,
    val requiredFreeBytes: Long,
    val manifest: VromManifest,
    val archiveSha256: String,
)

data class UnpackProgress(
    val fraction: Float,
    val stepName: String,
)

sealed interface ImageCheckResult {
    data class Valid(val inspection: VromInspection) : ImageCheckResult

    data class Invalid(
        val errorCode: EngineErrorCode,
        val reason: String,
    ) : ImageCheckResult
}

data class HostImageEnvironment(
    val supportedAbis: Set<String>,
    val pageSizeBytes: Int,
    val freeStorageBytes: Long,
)

interface ImageManager {
    suspend fun inspect(vromFile: File, env: HostImageEnvironment): ImageCheckResult

    suspend fun unpackToInstance(
        vromFile: File,
        instanceDir: File,
        env: HostImageEnvironment,
        onProgress: (UnpackProgress) -> Unit = {},
        beforeCommit: (stagingDir: File, inspection: VromInspection) -> Unit = { _, _ -> },
    ): Result<VromInspection>

    /**
     * Streams a bundled `.vrom` directly from an APK asset (`asset://addons/roms/...`) into
     * [instanceDir] in a single pass with SHA-256 verification and zero intermediate archive copy.
     */
    suspend fun unpackAssetToInstance(
        assetUri: String,
        instanceDir: File,
        env: HostImageEnvironment,
        expectedUnpackBytes: Long = 0L,
        archiveSha256Hint: String = "",
        onProgress: (UnpackProgress) -> Unit = {},
        beforeCommit: (stagingDir: File, inspection: VromInspection) -> Unit = { _, _ -> },
    ): Result<VromInspection> = Result.failure(
        ImageException(EngineErrorCode.IMAGE_INVALID, "当前运行环境不支持内置镜像流式解包"),
    )
}

class DefaultImageManager(
    private val openAsset: ((String) -> InputStream)? = null,
) : ImageManager {
    constructor() : this(null)

    private fun validateManifest(manifest: VromManifest, env: HostImageEnvironment): String? {
        if (manifest.kind != "waydroid") {
            return "首版仅支持 Waydroid 免 Root 镜像（kind=waydroid），当前镜像类型为 ${manifest.kind}。"
        }
        if (manifest.apiLevel !in 33..37 || manifest.androidVersion != (manifest.apiLevel - 20).toString()) {
            return "镜像须为 Android 13–17（API 33–37），且版本号与 API 一致。当前为 Android ${manifest.androidVersion}（API ${manifest.apiLevel}）。"
        }
        ImageCompatibility.pageSizeError(manifest.pageSizes, env.pageSizeBytes)?.let { return it }
        if (manifest.displayName.isBlank()) {
            return "manifest.json 缺少镜像名称（displayName）。"
        }
        val abis = manifest.supportedAbis.toSet()
        if ("arm64-v8a" !in abis) {
            return "镜像未声明支持 arm64-v8a（声明 ABI：${abis.ifEmpty { setOf("无") }.joinToString()}）。"
        }
        if ("arm64-v8a" !in env.supportedAbis) {
            return "当前设备不支持 64 位 ARM64（arm64-v8a）。"
        }
        return null
    }

    override suspend fun inspect(vromFile: File, env: HostImageEnvironment): ImageCheckResult =
        withContext(Dispatchers.IO) {
            if (!vromFile.isFile || !vromFile.canRead()) {
                return@withContext ImageCheckResult.Invalid(
                    EngineErrorCode.IMAGE_INVALID,
                    "镜像文件不存在或无法读取：${vromFile.name}",
                )
            }
            try {
                ZipFile(vromFile).use { zip ->
                    val manifest = decodeManifest(readManifestText(zip))

                    validateManifest(manifest, env)?.let { reason ->
                        return@withContext ImageCheckResult.Invalid(EngineErrorCode.IMAGE_INVALID, reason)
                    }

                    val systemEntry = zip.getEntry("system.img")
                        ?: return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "镜像缺少 system.img。",
                        )
                    if (systemEntry.size <= 0L) {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "system.img 体积无效。",
                        )
                    }

                    val entries = PAYLOAD_ENTRIES.mapNotNull { name -> zip.getEntry(name)?.let { name to it } }
                    for ((name, _) in entries) {
                        val expectedSha = manifest.sha256[name]
                        if (expectedSha == null || !SHA256_REGEX.matches(expectedSha)) {
                            return@withContext ImageCheckResult.Invalid(
                                EngineErrorCode.IMAGE_INVALID,
                                "manifest.json 缺少有效的 $name SHA-256 校验值。",
                            )
                        }
                    }

                    // Check each ZIP64 size before adding so even a forged Long.MAX_VALUE cannot wrap.
                    if (entries.any { (_, entry) -> entry.size !in 1L..MAX_UNPACK_BYTES }) {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "镜像分区大小无效或超过解包上限。",
                        )
                    }
                    val unpackBytes = entries.sumOf { (_, e) -> e.size }
                    if (unpackBytes > MAX_UNPACK_BYTES) {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "镜像展开体积超过上限（${unpackBytes / MB} MB），已拒绝解包。",
                        )
                    }

                    // Peak storage covers unpacked system/vendor images + extracted ext4 rootfs + initial guest data.
                    val requiredBytes = unpackBytes * 2L + SAFETY_MARGIN_BYTES
                    if (env.freeStorageBytes in 0L until requiredBytes) {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.NO_SPACE,
                            "可用存储空间不足：首次创建与解包根文件系统至少需要 ${requiredBytes / MB} MB，当前可用 ${env.freeStorageBytes / MB} MB。",
                        )
                    }
                    val archiveSha = vromFile.sha256Hex()
                    ImageCheckResult.Valid(
                        VromInspection(
                            filePath = vromFile.absolutePath,
                            fileName = vromFile.name,
                            fileSizeBytes = vromFile.length(),
                            estimatedUnpackBytes = unpackBytes,
                            requiredFreeBytes = requiredBytes,
                            manifest = manifest,
                            archiveSha256 = archiveSha,
                        ),
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                ImageCheckResult.Invalid(
                    EngineErrorCode.IMAGE_INVALID,
                    "镜像校验失败：${e.message ?: "压缩包损坏或清单格式无效"}",
                )
            }
        }

    override suspend fun unpackToInstance(
        vromFile: File,
        instanceDir: File,
        env: HostImageEnvironment,
        onProgress: (UnpackProgress) -> Unit,
        beforeCommit: (stagingDir: File, inspection: VromInspection) -> Unit,
    ): Result<VromInspection> = withContext(Dispatchers.IO) {
        val check = inspect(vromFile, env)
        if (check is ImageCheckResult.Invalid) {
            return@withContext Result.failure(ImageException(check.errorCode, check.reason))
        }
        val inspection = (check as ImageCheckResult.Valid).inspection
        val parent = instanceDir.parentFile ?: return@withContext Result.failure(
            ImageException(EngineErrorCode.IMAGE_INVALID, "实例父目录无效"),
        )
        parent.mkdirs()

        val stagingDir = File(parent, ".${instanceDir.name}.staging")
        if (stagingDir.exists()) deleteTreeNoFollow(stagingDir)
        if (!stagingDir.mkdirs()) {
            return@withContext Result.failure(
                ImageException(EngineErrorCode.IMAGE_INVALID, "无法创建暂存目录：${stagingDir.name}"),
            )
        }

        try {
            ZipFile(vromFile).use { zip ->
                val manifestText = readManifestText(zip)
                if (decodeManifest(manifestText) != inspection.manifest) {
                    throw ImageException(EngineErrorCode.IMAGE_INVALID, "校验后镜像清单发生变化，请重新选择文件。")
                }
                File(stagingDir, MANIFEST_NAME).writeText(manifestText)

                val wanted = PAYLOAD_ENTRIES.mapNotNull { name -> zip.getEntry(name)?.let { name to it } }
                val totalBytes = inspection.estimatedUnpackBytes
                if (wanted.none { it.first == "system.img" } ||
                    wanted.any { it.second.size !in 1L..MAX_UNPACK_BYTES } ||
                    wanted.sumOf { it.second.size } != totalBytes
                ) {
                    throw ImageException(EngineErrorCode.IMAGE_INVALID, "校验后镜像分区发生变化，请重新选择文件。")
                }
                var writtenTotal = 0L
                var lastReported = 0L

                for ((name, entry) in wanted) {
                    requireSafeEntryName(name)
                    val target = File(stagingDir, name)
                    val part = File(stagingDir, "$name.part")
                    val digest = MessageDigest.getInstance("SHA-256")
                    var entryBytes = 0L

                    zip.getInputStream(entry).use { input ->
                        part.outputStream().buffered(COPY_BUFFER_BYTES).use { output ->
                            val buf = ByteArray(COPY_BUFFER_BYTES)
                            while (true) {
                                val read = input.read(buf)
                                if (read < 0) break
                                entryBytes += read
                                if (entryBytes > entry.size || writtenTotal + entryBytes > totalBytes) {
                                    throw ImageException(EngineErrorCode.IMAGE_INVALID, "镜像解包体积超过上限")
                                }
                                digest.update(buf, 0, read)
                                output.write(buf, 0, read)
                                val current = writtenTotal + entryBytes
                                if (current - lastReported >= PROGRESS_STEP_BYTES || current == totalBytes) {
                                    lastReported = current
                                    val fraction = if (totalBytes > 0L) current.toFloat() / totalBytes else 1f
                                    onProgress(UnpackProgress(fraction.coerceIn(0f, 1f), "正在解包 $name"))
                                    ensureActive()
                                }
                            }
                        }
                    }
                    if (entryBytes != entry.size) {
                        throw ImageException(EngineErrorCode.IMAGE_INVALID, "$name 实际大小与 ZIP 目录不一致，已保留原镜像。")
                    }
                    writtenTotal += entryBytes

                    val actualSha = digest.finishHex()
                    val expectedSha = inspection.manifest.sha256[name]
                        ?: throw ImageException(EngineErrorCode.IMAGE_INVALID, "manifest.json 缺少 $name 校验值")
                    if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                        throw ImageException(
                            EngineErrorCode.IMAGE_INVALID,
                            "$name 校验和不一致（文件可能已损坏），已保留外部原镜像。",
                        )
                    }
                    if (!part.renameTo(target)) {
                        throw IOException("无法提交解包文件 $name")
                    }
                }
            }

            // Allow caller to write complete instance metadata inside staging before atomic directory switch.
            beforeCommit(stagingDir, inspection)

            if (instanceDir.exists()) {
                throw ImageException(EngineErrorCode.IMAGE_INVALID, "目标实例目录已存在，拒绝覆盖")
            }
            if (!stagingDir.renameTo(instanceDir)) {
                throw IOException("无法切换暂存目录到实例目录")
            }
            Result.success(inspection)
        } catch (e: Exception) {
            deleteTreeNoFollow(stagingDir)
            if (e is CancellationException) throw e
            val mapped = if (e is IOException && isNoSpaceError(e)) {
                ImageException(EngineErrorCode.NO_SPACE, "解包过程中存储空间不足，已清理暂存文件并保留原镜像。")
            } else {
                e
            }
            Result.failure(mapped)
        }
    }

    override suspend fun unpackAssetToInstance(
        assetUri: String,
        instanceDir: File,
        env: HostImageEnvironment,
        expectedUnpackBytes: Long,
        archiveSha256Hint: String,
        onProgress: (UnpackProgress) -> Unit,
        beforeCommit: (stagingDir: File, inspection: VromInspection) -> Unit,
    ): Result<VromInspection> = withContext(Dispatchers.IO) {
        if (!assetUri.startsWith(ASSET_URI_PREFIX)) {
            return@withContext Result.failure(
                ImageException(EngineErrorCode.IMAGE_INVALID, "非法的内置镜像路径：$assetUri"),
            )
        }
        val opener = openAsset ?: return@withContext Result.failure(
            ImageException(EngineErrorCode.IMAGE_INVALID, "内置镜像资源读取器未初始化"),
        )
        if (expectedUnpackBytes > MAX_UNPACK_BYTES) {
            return@withContext Result.failure(
                ImageException(
                    EngineErrorCode.IMAGE_INVALID,
                    "镜像展开体积超过上限（${expectedUnpackBytes / MB} MB），已拒绝解包。",
                ),
            )
        }
        if (expectedUnpackBytes > 0L) {
            val preRequired = expectedUnpackBytes * 2L + SAFETY_MARGIN_BYTES
            if (env.freeStorageBytes in 0L until preRequired) {
                return@withContext Result.failure(
                    ImageException(
                        EngineErrorCode.NO_SPACE,
                        "可用存储空间不足：首次创建与解包根文件系统至少需要 ${preRequired / MB} MB，当前可用 ${env.freeStorageBytes / MB} MB。",
                    ),
                )
            }
        }

        val assetRel = assetUri.removePrefix(ASSET_URI_PREFIX)
        val fileName = assetRel.substringAfterLast('/').ifBlank { "bundled.vrom" }
        val parent = instanceDir.parentFile ?: return@withContext Result.failure(
            ImageException(EngineErrorCode.IMAGE_INVALID, "实例父目录无效"),
        )
        parent.mkdirs()

        val stagingDir = File(parent, ".${instanceDir.name}.staging")
        if (stagingDir.exists()) deleteTreeNoFollow(stagingDir)
        if (!stagingDir.mkdirs()) {
            return@withContext Result.failure(
                ImageException(EngineErrorCode.IMAGE_INVALID, "无法创建暂存目录：${stagingDir.name}"),
            )
        }

        try {
            var manifestText: String? = null
            var manifest: VromManifest? = null
            val extractedShas = linkedMapOf<String, String>()
            val extractedParts = linkedMapOf<String, File>()
            var writtenTotal = 0L
            var lastReported = 0L
            val progressDenom = expectedUnpackBytes.takeIf { it > 0L } ?: (2L * 1024L * MB)

            opener(assetRel).use { raw ->
                ZipInputStream(BufferedInputStream(raw, COPY_BUFFER_BYTES)).use { zis ->
                    val buf = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        ensureActive()
                        val entry = zis.nextEntry ?: break
                        val name = entry.name
                        if (entry.isDirectory) {
                            zis.closeEntry()
                            continue
                        }
                        when {
                            name == MANIFEST_NAME -> {
                                val out = ByteArrayOutputStream()
                                var readTotal = 0L
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n < 0) break
                                    readTotal += n
                                    if (readTotal > MAX_MANIFEST_BYTES) {
                                        throw ImageException(EngineErrorCode.IMAGE_INVALID, "manifest.json 大小异常。")
                                    }
                                    out.write(buf, 0, n)
                                }
                                val text = out.toByteArray().toString(Charsets.UTF_8)
                                val decoded = decodeManifest(text)
                                validateManifest(decoded, env)?.let { reason ->
                                    throw ImageException(EngineErrorCode.IMAGE_INVALID, reason)
                                }
                                manifestText = text
                                manifest = decoded
                            }

                            name in PAYLOAD_ENTRIES -> {
                                requireSafeEntryName(name)
                                if (name in extractedParts) {
                                    throw ImageException(EngineErrorCode.IMAGE_INVALID, "镜像包含重复分区：$name")
                                }
                                val part = File(stagingDir, "$name.part")
                                val digest = MessageDigest.getInstance("SHA-256")
                                var entryBytes = 0L
                                part.outputStream().buffered(COPY_BUFFER_BYTES).use { out ->
                                    while (true) {
                                        val n = zis.read(buf)
                                        if (n < 0) break
                                        entryBytes += n
                                        if (entryBytes > MAX_UNPACK_BYTES || writtenTotal + entryBytes > MAX_UNPACK_BYTES) {
                                            throw ImageException(EngineErrorCode.IMAGE_INVALID, "镜像解包体积超过上限")
                                        }
                                        digest.update(buf, 0, n)
                                        out.write(buf, 0, n)
                                        val current = writtenTotal + entryBytes
                                        if (current - lastReported >= PROGRESS_STEP_BYTES) {
                                            lastReported = current
                                            val frac = (current.toFloat() / progressDenom.toFloat()).coerceIn(0f, 0.99f)
                                            onProgress(UnpackProgress(frac, "正在解包 $name"))
                                            ensureActive()
                                        }
                                    }
                                }
                                if (entryBytes <= 0L) {
                                    throw ImageException(EngineErrorCode.IMAGE_INVALID, "$name 体积无效。")
                                }
                                if (entry.size > 0L && entryBytes != entry.size) {
                                    throw ImageException(EngineErrorCode.IMAGE_INVALID, "$name 实际大小与 ZIP 目录不一致。")
                                }
                                writtenTotal += entryBytes
                                extractedShas[name] = digest.finishHex()
                                extractedParts[name] = part
                            }
                        }
                        zis.closeEntry()
                    }
                }
            }

            val finalManifestText = manifestText
                ?: throw ImageException(EngineErrorCode.IMAGE_INVALID, "镜像缺少 manifest.json。")
            val finalManifest = manifest
                ?: throw ImageException(EngineErrorCode.IMAGE_INVALID, "镜像清单无效。")
            if ("system.img" !in extractedParts) {
                throw ImageException(EngineErrorCode.IMAGE_INVALID, "镜像缺少 system.img。")
            }
            val requiredBytes = writtenTotal * 2L + SAFETY_MARGIN_BYTES
            if (env.freeStorageBytes in 0L until requiredBytes) {
                throw ImageException(
                    EngineErrorCode.NO_SPACE,
                    "可用存储空间不足：首次创建与解包根文件系统至少需要 ${requiredBytes / MB} MB，当前可用 ${env.freeStorageBytes / MB} MB。",
                )
            }

            for ((name, actualSha) in extractedShas) {
                val expectedSha = finalManifest.sha256[name]
                if (expectedSha == null || !SHA256_REGEX.matches(expectedSha)) {
                    throw ImageException(EngineErrorCode.IMAGE_INVALID, "manifest.json 缺少有效的 $name SHA-256 校验值。")
                }
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    throw ImageException(EngineErrorCode.IMAGE_INVALID, "$name 校验和不一致（内置镜像可能已损坏）。")
                }
                val part = extractedParts.getValue(name)
                if (!part.renameTo(File(stagingDir, name))) {
                    throw IOException("无法提交解包文件 $name")
                }
            }

            File(stagingDir, MANIFEST_NAME).writeText(finalManifestText)
            onProgress(UnpackProgress(1f, "镜像校验完成"))

            val archiveSha = archiveSha256Hint.takeIf { SHA256_REGEX.matches(it) } ?: run {
                val md = MessageDigest.getInstance("SHA-256")
                md.update(finalManifestText.toByteArray(Charsets.UTF_8))
                for (name in extractedShas.keys.sorted()) {
                    md.update(name.toByteArray(Charsets.UTF_8))
                    md.update(extractedShas.getValue(name).toByteArray(Charsets.UTF_8))
                }
                md.finishHex()
            }
            val inspection = VromInspection(
                filePath = assetUri,
                fileName = fileName,
                fileSizeBytes = 0L,
                estimatedUnpackBytes = writtenTotal,
                requiredFreeBytes = requiredBytes,
                manifest = finalManifest,
                archiveSha256 = archiveSha,
            )

            beforeCommit(stagingDir, inspection)

            if (instanceDir.exists()) {
                throw ImageException(EngineErrorCode.IMAGE_INVALID, "目标实例目录已存在，拒绝覆盖")
            }
            if (!stagingDir.renameTo(instanceDir)) {
                throw IOException("无法切换暂存目录到实例目录")
            }
            Result.success(inspection)
        } catch (e: Exception) {
            deleteTreeNoFollow(stagingDir)
            if (e is CancellationException) throw e
            val mapped = if (e is IOException && isNoSpaceError(e)) {
                ImageException(EngineErrorCode.NO_SPACE, "解包过程中存储空间不足，已清理暂存文件。")
            } else {
                e
            }
            Result.failure(mapped)
        }
    }

    private fun isNoSpaceError(e: IOException): Boolean {
        val msg = e.message.orEmpty()
        return msg.contains("ENOSPC", ignoreCase = true) ||
            msg.contains("No space left", ignoreCase = true)
    }

    private fun requireSafeEntryName(name: String) {
        if (name.contains('/') || name.contains('\\') || name == "." || name == ".." || name.contains("..")) {
            throw ImageException(EngineErrorCode.IMAGE_INVALID, "非法镜像路径：$name")
        }
    }

    private fun deleteTreeNoFollow(root: File) {
        val rootPath = root.toPath()
        if (!Files.exists(rootPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(
            rootPath,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    companion object {
        const val MANIFEST_NAME = "manifest.json"
        const val ASSET_URI_PREFIX = "asset://"
        private val json = Json { ignoreUnknownKeys = true }

        private fun decodeManifest(text: String) = json.decodeFromString(VromManifest.serializer(), text)

        // Catalog lookup must not hash gigabytes of payload just to identify a cached ROM.
        fun peekManifest(file: File): VromManifest? = runCatching {
            ZipFile(file).use { decodeManifest(readManifestText(it)) }
        }.getOrNull()

        private fun readManifestText(zip: ZipFile): String {
            val entry = zip.getEntry(MANIFEST_NAME)
                ?: throw ImageException(EngineErrorCode.IMAGE_INVALID, "镜像缺少 manifest.json。")
            if (entry.size !in 1L..MAX_MANIFEST_BYTES) {
                throw ImageException(EngineErrorCode.IMAGE_INVALID, "manifest.json 大小异常（${entry.size} B）。")
            }
            zip.getInputStream(entry).use { input ->
                val bytes = ByteArray(entry.size.toInt())
                java.io.DataInputStream(input).readFully(bytes)
                if (input.read() != -1) throw ImageException(EngineErrorCode.IMAGE_INVALID, "manifest.json 超过声明大小")
                return bytes.toString(Charsets.UTF_8)
            }
        }

        private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")
        private val PAYLOAD_ENTRIES = listOf("vendor.img", "system.img")
        private const val COPY_BUFFER_BYTES = 256 * 1024
        private const val PROGRESS_STEP_BYTES = 4L * 1024L * 1024L
        private const val MB = 1024L * 1024L
        private const val SAFETY_MARGIN_BYTES = 256L * MB
        private const val MAX_MANIFEST_BYTES = 256L * 1024L
        private const val MAX_UNPACK_BYTES = 16L * 1024L * MB
    }
}

class ImageException(
    val errorCode: EngineErrorCode,
    override val message: String,
) : IOException(message)
