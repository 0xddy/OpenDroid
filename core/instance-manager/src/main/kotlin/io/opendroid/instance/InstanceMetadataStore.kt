package io.opendroid.instance

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Atomic metadata persistence, symlink-safe disk cleanup, and provisioned rootfs.stamp verification
 * for OpenDroid instance directories.
 *
 * Guarantees:
 * - Metadata replacement uses temp sibling + Files.move(..., REPLACE_EXISTING), never truncating the
 *   previous metadata file when replacement fails.
 * - Deletion commits by moving the instance directory into `.trash/` before purging files so an
 *   aborted delete never leaves an active instance half-deleted or poisoned with `pendingCleanup`.
 */
internal class InstanceMetadataStore(
    private val instancesRootDir: File,
    private val metadataFilename: String = DefaultInstanceController.METADATA_FILENAME,
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun metadataFile(instanceDir: File): File = File(instanceDir, metadataFilename)

    fun read(instanceDir: File): InstanceMetadata? {
        val file = metadataFile(instanceDir)
        if (!file.isFile) return null
        return runCatching {
            json.decodeFromString(InstanceMetadata.serializer(), file.readText())
        }.getOrNull()
    }

    @Throws(IOException::class)
    fun writeAtomic(instanceDir: File, meta: InstanceMetadata) {
        if (!instanceDir.isDirectory && !instanceDir.mkdirs()) {
            throw IOException("无法创建实例目录：${instanceDir.name}")
        }
        val tmp = File(instanceDir, "$metadataFilename.${UUID.randomUUID()}.tmp")
        val target = metadataFile(instanceDir)
        try {
            tmp.writeText(json.encodeToString(meta), Charsets.UTF_8)
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
            if (e is IOException) throw e
            throw IOException("写入实例元数据失败：${e.message}", e)
        }
    }

    fun cleanupLeftoverArtifacts() {
        val stagingDirs = instancesRootDir.listFiles { f ->
            f.name.startsWith(".") && f.name.endsWith(".staging")
        }.orEmpty()
        for (dir in stagingDirs) {
            runCatching { deleteTreeNoFollow(dir) }
        }
        val trashDir = File(instancesRootDir, TRASH_DIR_NAME)
        if (Files.exists(trashDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            runCatching { deleteTreeNoFollow(trashDir) }
        }
    }

    /**
     * Atomically moves [instanceDir] into `.trash/` as the deletion commit point.
     * Throws [IOException] while leaving [instanceDir] intact if the move fails.
     */
    @Throws(IOException::class)
    fun moveToTrash(instanceDir: File): File? {
        val srcPath = instanceDir.toPath()
        if (!Files.exists(srcPath, LinkOption.NOFOLLOW_LINKS)) return null
        val trashRoot = File(instancesRootDir, TRASH_DIR_NAME)
        if (!trashRoot.isDirectory && !trashRoot.mkdirs()) {
            throw IOException("无法创建清理回收目录")
        }
        val trashTarget = File(trashRoot, "${instanceDir.name}-${System.nanoTime()}")
        try {
            Files.move(srcPath, trashTarget.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            try {
                Files.move(srcPath, trashTarget.toPath())
            } catch (e: Exception) {
                throw IOException("无法将实例目录移入回收站：${e.message}", e)
            }
        }
        return trashTarget
    }

    fun moveToTrashAndPurge(instanceDir: File) {
        val trashed = runCatching { moveToTrash(instanceDir) }.getOrNull()
        if (trashed != null) {
            deleteTreeNoFollow(trashed)
        } else if (Files.exists(instanceDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            deleteTreeNoFollow(instanceDir)
        }
    }

    fun deleteTreeNoFollow(root: File) {
        val rootPath = root.toPath()
        if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(
            rootPath,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isSymbolicLink) {
                        dir.toFile().setReadable(true, true)
                        dir.toFile().setWritable(true, true)
                        dir.toFile().setExecutable(true, true)
                    }
                    return FileVisitResult.CONTINUE
                }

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

    fun estimateSizeBytes(instanceDir: File): Long {
        val rootPath = instanceDir.toPath()
        if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) return 0L
        var total = 0L
        runCatching {
            Files.walkFileTree(
                rootPath,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isRegularFile) {
                            total += attrs.size()
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                        FileVisitResult.CONTINUE
                },
            )
        }
        return total
    }

    /**
     * Read-only integrity check against Wayondroid's rootfs.stamp before launch.
     * Prevents Wayondroid's extract_rootfs() from wiping existing guest /data if rootfs.stamp
     * is missing or out of sync with system.img / vendor.img.
     */
    fun checkProvisionedIntegrity(instanceDir: File): String? {
        val manifestFile = File(instanceDir, "manifest.json")
        val systemImg = File(instanceDir, "system.img")
        val vendorImg = File(instanceDir, "vendor.img")

        if (manifestFile.isFile && (!systemImg.isFile || systemImg.length() <= 0L)) {
            return "实例缺少有效的 system.img，原数据已保留且未修改。"
        }

        val rootlessDir = File(instanceDir, "rootless")
        val guestDataDir = File(rootlessDir, "data")
        val tawcrootDir = File(rootlessDir, "tawcroot")
        val hasProvisionedData = Files.exists(guestDataDir.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            Files.exists(tawcrootDir.toPath(), LinkOption.NOFOLLOW_LINKS)
        if (!hasProvisionedData) return null

        if (!systemImg.isFile || systemImg.length() <= 0L) {
            return "检测到已有容器数据但缺少 system.img；为避免覆盖现有数据已拒绝启动。"
        }
        val rootfsDir = File(rootlessDir, "rootfs")
        val stampFile = File(rootlessDir, "rootfs.stamp")
        if (!rootfsDir.isDirectory || !stampFile.isFile) {
            return "检测到已有容器数据但根文件系统标记（rootfs.stamp）缺失；为防止重建覆盖现有应用与数据，已拒绝启动并保留原文件。"
        }

        val expectedLines = buildList {
            add("vine-rootfs 1")
            add(formatStampEntry("system.img", systemImg))
            if (vendorImg.isFile) {
                add(formatStampEntry("vendor.img", vendorImg))
            }
        }
        val actualLines = runCatching {
            stampFile.readLines().map { it.trim() }.filter { it.isNotEmpty() }
        }.getOrNull() ?: return "无法读取 rootfs.stamp，为保护现有容器数据已拒绝启动。"

        if (actualLines != expectedLines) {
            return "检测到镜像文件与现有根文件系统校验标记不一致；为防止引擎自动重建并清除容器内应用与数据，已拒绝启动并保留原文件。"
        }
        return null
    }

    private fun formatStampEntry(name: String, file: File): String {
        val mtimeSec = Files.getLastModifiedTime(file.toPath(), LinkOption.NOFOLLOW_LINKS)
            .to(TimeUnit.SECONDS)
        return "$name ${file.length()} $mtimeSec"
    }

    companion object {
        private const val TRASH_DIR_NAME = ".trash"
    }
}
