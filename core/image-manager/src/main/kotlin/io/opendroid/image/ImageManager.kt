package io.opendroid.image

import io.opendroid.engine.api.EngineErrorCode
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.ZipFile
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
}

class DefaultImageManager : ImageManager {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun inspect(vromFile: File, env: HostImageEnvironment): ImageCheckResult =
        withContext(Dispatchers.IO) {
            if (!vromFile.isFile || !vromFile.canRead()) {
                return@withContext ImageCheckResult.Invalid(
                    EngineErrorCode.IMAGE_INVALID,
                    "镜像文件不存在或无法读取：${vromFile.name}",
                )
            }
            if (env.pageSizeBytes != EXPECTED_PAGE_SIZE_BYTES) {
                return@withContext ImageCheckResult.Invalid(
                    EngineErrorCode.IMAGE_INVALID,
                    "当前镜像仅支持 4 KB 内存页，本机内存页为 ${env.pageSizeBytes / 1024} KB，请更换兼容镜像。",
                )
            }

            try {
                ZipFile(vromFile).use { zip ->
                    val manifestEntry = zip.getEntry(MANIFEST_NAME)
                        ?: return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "镜像缺少 manifest.json，不是有效的 .vrom 镜像包。",
                        )
                    if (manifestEntry.size <= 0L || manifestEntry.size > MAX_MANIFEST_BYTES) {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "manifest.json 大小异常（${manifestEntry.size} B），已拒绝加载。",
                        )
                    }
                    val manifestText = readBoundedUtf8(zip.getInputStream(manifestEntry), MAX_MANIFEST_BYTES)
                    val manifest = json.decodeFromString(VromManifest.serializer(), manifestText)

                    if (manifest.kind != "waydroid") {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "首版仅支持 Waydroid 免 Root 镜像（kind=waydroid），当前镜像类型为 ${manifest.kind}。",
                        )
                    }
                    if (manifest.androidVersion != SUPPORTED_ANDROID_VERSION || manifest.apiLevel != SUPPORTED_API_LEVEL) {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "首版仅支持 Android 13 (API 33) 镜像，当前镜像声明为 Android ${manifest.androidVersion} (API ${manifest.apiLevel})。",
                        )
                    }
                    if (manifest.displayName.isBlank()) {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "manifest.json 缺少镜像名称（displayName）。",
                        )
                    }
                    val abis = manifest.supportedAbis.toSet()
                    if ("arm64-v8a" !in abis) {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "镜像未声明支持 arm64-v8a（声明 ABI：${abis.ifEmpty { setOf("无") }.joinToString()}）。",
                        )
                    }
                    if ("arm64-v8a" !in env.supportedAbis) {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "当前设备不支持 64 位 ARM64（arm64-v8a）。",
                        )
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

                    val unpackBytes = entries.sumOf { (_, e) -> e.size.coerceAtLeast(0L) }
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
                    val archiveSha = sha256File(vromFile)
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
                val manifestEntry = zip.getEntry(MANIFEST_NAME)
                    ?: throw ImageException(EngineErrorCode.IMAGE_INVALID, "镜像缺少 manifest.json")
                val manifestText = readBoundedUtf8(zip.getInputStream(manifestEntry), MAX_MANIFEST_BYTES)
                File(stagingDir, MANIFEST_NAME).writeText(manifestText)

                val wanted = PAYLOAD_ENTRIES.mapNotNull { name -> zip.getEntry(name)?.let { name to it } }
                val totalBytes = wanted.sumOf { it.second.size.coerceAtLeast(0L) }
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
                                if (writtenTotal + entryBytes > MAX_UNPACK_BYTES) {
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
                    writtenTotal += entryBytes

                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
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

    private fun readBoundedUtf8(stream: java.io.InputStream, maxBytes: Long): String {
        stream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw ImageException(EngineErrorCode.IMAGE_INVALID, "manifest.json 超过允许大小上限")
                }
                out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8.name())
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

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(COPY_BUFFER_BYTES).use { input ->
            val buf = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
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
        const val EXPECTED_PAGE_SIZE_BYTES = 4096
        private const val SUPPORTED_ANDROID_VERSION = "13"
        private const val SUPPORTED_API_LEVEL = 33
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
