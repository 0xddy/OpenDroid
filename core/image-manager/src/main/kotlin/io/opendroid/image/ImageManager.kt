package io.opendroid.image

import io.opendroid.engine.api.EngineErrorCode
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class VromManifest(
    val kind: String = "waydroid",
    val displayName: String = "OpenDroid Android 13",
    val androidVersion: String = "13",
    val apiLevel: Int = 33,
    val description: String = "",
    val supportedAbis: List<String> = emptyList(),
    val sha256: Map<String, String> = emptyMap(),
)

data class VromInspection(
    val filePath: String,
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
                    "当前镜像仅支持 4 KB 内存页设备，本机内存页为 ${env.pageSizeBytes / 1024} KB，请更换兼容镜像。",
                )
            }

            try {
                ZipFile(vromFile).use { zip ->
                    val manifestEntry = zip.getEntry(MANIFEST_NAME)
                        ?: return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "镜像缺少 manifest.json，不是有效的 .vrom 镜像包。",
                        )
                    val manifestText = zip.getInputStream(manifestEntry).bufferedReader().use { it.readText() }
                    val manifest = json.decodeFromString(VromManifest.serializer(), manifestText)

                    if (manifest.kind != "waydroid") {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "首版仅支持 Waydroid 免 Root 镜像（kind=waydroid），当前镜像类型为 ${manifest.kind}。",
                        )
                    }
                    val systemEntry = zip.getEntry("system.img")
                        ?: return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "镜像缺少 system.img。",
                        )
                    val abis = manifest.supportedAbis.toSet()
                    if (abis.isNotEmpty() && "arm64-v8a" !in abis) {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "镜像不支持 arm64-v8a（声明 ABI：${abis.joinToString()}）。",
                        )
                    }
                    if ("arm64-v8a" !in env.supportedAbis) {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "当前设备不支持 64 位 ARM64（arm64-v8a）。",
                        )
                    }

                    val entries = PAYLOAD_ENTRIES.mapNotNull { name -> zip.getEntry(name)?.let { name to it } }
                    val unpackBytes = entries.sumOf { (_, e) -> e.size.coerceAtLeast(0L) }
                    if (unpackBytes > MAX_UNPACK_BYTES || systemEntry.size <= 0L) {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "镜像展开体积异常（${unpackBytes / MB} MB），已拒绝解包。",
                        )
                    }
                    val requiredBytes = unpackBytes + SAFETY_MARGIN_BYTES
                    if (env.freeStorageBytes in 0L until requiredBytes) {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.NO_SPACE,
                            "可用存储空间不足：解包镜像至少需要 ${requiredBytes / MB} MB，当前可用 ${env.freeStorageBytes / MB} MB。",
                        )
                    }
                    val archiveSha = sha256File(vromFile)
                    ImageCheckResult.Valid(
                        VromInspection(
                            filePath = vromFile.absolutePath,
                            fileSizeBytes = vromFile.length(),
                            estimatedUnpackBytes = unpackBytes,
                            requiredFreeBytes = requiredBytes,
                            manifest = manifest,
                            archiveSha256 = archiveSha,
                        ),
                    )
                }
            } catch (e: Exception) {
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
        if (stagingDir.exists()) stagingDir.deleteRecursively()
        if (!stagingDir.mkdirs()) {
            return@withContext Result.failure(
                ImageException(EngineErrorCode.IMAGE_INVALID, "无法创建暂存目录：${stagingDir.absolutePath}"),
            )
        }

        try {
            ZipFile(vromFile).use { zip ->
                val manifestEntry = zip.getEntry(MANIFEST_NAME)
                    ?: throw ImageException(EngineErrorCode.IMAGE_INVALID, "镜像缺少 manifest.json")
                val manifestText = zip.getInputStream(manifestEntry).bufferedReader().use { it.readText() }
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
                    if (expectedSha != null && !actualSha.equals(expectedSha, ignoreCase = true)) {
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

            if (instanceDir.exists()) {
                throw ImageException(EngineErrorCode.IMAGE_INVALID, "目标实例目录已存在，拒绝覆盖")
            }
            if (!stagingDir.renameTo(instanceDir)) {
                throw IOException("无法切换暂存目录到实例目录")
            }
            Result.success(inspection)
        } catch (e: Exception) {
            stagingDir.deleteRecursively()
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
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

    companion object {
        const val MANIFEST_NAME = "manifest.json"
        const val EXPECTED_PAGE_SIZE_BYTES = 4096
        private val PAYLOAD_ENTRIES = listOf("vendor.img", "system.img")
        private const val COPY_BUFFER_BYTES = 256 * 1024
        private const val PROGRESS_STEP_BYTES = 4L * 1024L * 1024L
        private const val MB = 1024L * 1024L
        private const val SAFETY_MARGIN_BYTES = 256L * MB
        private const val MAX_UNPACK_BYTES = 16L * 1024L * MB
    }
}

class ImageException(
    val errorCode: EngineErrorCode,
    override val message: String,
) : IOException(message)
