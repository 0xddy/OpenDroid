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
    val pageSizes: List<Int> = listOf(4096),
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

                    if (manifest.kind != "waydroid") {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "首版仅支持 Waydroid 免 Root 镜像（kind=waydroid），当前镜像类型为 ${manifest.kind}。",
                        )
                    }
                    if (manifest.apiLevel !in 33..37 || manifest.androidVersion != (manifest.apiLevel - 20).toString()) {
                        return@withContext ImageCheckResult.Invalid(
                            EngineErrorCode.IMAGE_INVALID,
                            "镜像须为 Android 13–17（API 33–37），且版本号与 API 一致。当前为 Android ${manifest.androidVersion}（API ${manifest.apiLevel}）。",
                        )
                    }
                    ImageCompatibility.pageSizeError(manifest.pageSizes, env.pageSizeBytes)?.let { reason ->
                        return@withContext ImageCheckResult.Invalid(EngineErrorCode.IMAGE_INVALID, reason)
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
        private val json = Json { ignoreUnknownKeys = true }

        private fun decodeManifest(text: String) = json.decodeFromString(VromManifest.serializer(), text)

        // Catalog lookup must not hash gigabytes of payload just to identify a cached ROM.
        internal fun peekManifest(file: File): VromManifest? = runCatching {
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
