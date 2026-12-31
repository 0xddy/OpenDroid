package io.opendroid.guest

import io.opendroid.image.GappsVersion
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.Properties
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

data class GappsArchiveInfo(
    val valid: Boolean,
    val fileName: String,
    val sizeBytes: Long,
    val apkCount: Int,
    val permissionXmlCount: Int,
    val hasPlayStore: Boolean,
    val hasPlayServices: Boolean,
    val hasGsf: Boolean,
    val reason: String = "",
    val apiLevel: Int? = null,
)

/**
 * Privileged Android system add-on overlay injector for MindTheGapps / standard GApps ZIPs.
 *
 * Extracts privileged APKs (`PrebuiltGmsCore`, `Phonesky`, `GoogleServicesFramework`),
 * `privapp-permissions-*.xml`, `sysconfig`, and framework jars into the guest `rootfs/system/`
 * before `init` boots, recording an atomic manifest outside `rootfs` (`rootless/.gapps_overlay_manifest`)
 * so disabling Google services or swapping packages cleanly rolls back every injected file.
 */
class GappsOverlayInstaller(
    private val chmodFn: (File, Int) -> Unit,
    private val openAsset: ((String) -> InputStream)?,
) {
    constructor(chmodFn: (File, Int) -> Unit) : this(chmodFn, null)
    fun apply(
        instanceDir: File,
        rootfs: File,
        enabled: Boolean,
        gappsArchivePath: String,
        apiLevel: Int = 33,
    ) {
        val manifestFile = File(instanceDir, MANIFEST_REL_PATH)
        val trimmedPath = gappsArchivePath.trim()

        if (!enabled) {
            rollbackInjectedFiles(rootfs, manifestFile)
            return
        }

        // 1. Explicit local GApps ZIP file on disk (custom/user-imported override).
        val localZip = trimmedPath.takeIf { it.isNotEmpty() && !it.startsWith(ASSET_URI_PREFIX) }?.let(::File)
        if (localZip != null && localZip.isFile) {
            applyFromZipFile(rootfs, manifestFile, localZip, apiLevel)
            return
        }

        // 2. Offline APK-bundled GApps Core asset (`addons/gapps/gapps-api<apiLevel>.zip`).
        val assetPath = if (trimmedPath.startsWith(ASSET_URI_PREFIX)) {
            trimmedPath.removePrefix(ASSET_URI_PREFIX)
        } else {
            bundledAssetPathFor(apiLevel)
        }
        val opener = openAsset
        if (opener != null && hasAsset(opener, assetPath)) {
            applyFromBundledAsset(rootfs, manifestFile, opener, assetPath, apiLevel)
            return
        }

        // 3. If the ROM already contains built-in GMS (no overlay needed), keep it intact.
        if (hasGmsInRootfs(instanceDir)) {
            return
        }

        rollbackInjectedFiles(rootfs, manifestFile)
    }

    private fun hasAsset(opener: (String) -> InputStream, assetPath: String): Boolean =
        runCatching { opener(assetPath).use { true } }.getOrDefault(false)

    private fun applyFromZipFile(
        rootfs: File,
        manifestFile: File,
        zipFile: File,
        apiLevel: Int,
    ) {
        if (GappsVersion.apiLevel(zipFile) != apiLevel) {
            throw IOException("Google 服务包与当前系统（API $apiLevel）不匹配，请重新选择同版本 ARM64 包。")
        }
        val sourceSig = "source=${zipFile.absolutePath}|${zipFile.length()}|${zipFile.lastModified()}"
        if (isAlreadyApplied(rootfs, manifestFile, sourceSig)) {
            return
        }

        rollbackInjectedFiles(rootfs, manifestFile)

        val rootfsCanon = rootfs.toPath().toAbsolutePath().normalize()
        val extractedRelPaths = mutableListOf<String>()
        try {
            ZipFile(zipFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val mappedRel = mapEntryToRootfsRelPath(entry.name) ?: continue
                    extractStreamEntry(rootfs, rootfsCanon, mappedRel, zip.getInputStream(entry), extractedRelPaths)
                }
            }
            if (extractedRelPaths.isNotEmpty()) {
                writeManifestAtomically(manifestFile, sourceSig, extractedRelPaths)
            }
        } catch (e: Exception) {
            for (rel in extractedRelPaths.asReversed()) {
                runCatching { Files.deleteIfExists(rootfsCanon.resolve(rel)) }
            }
            throw e
        }
    }

    private fun applyFromBundledAsset(
        rootfs: File,
        manifestFile: File,
        opener: (String) -> InputStream,
        assetPath: String,
        apiLevel: Int,
    ) {
        val sourceSig = "asset=$assetPath|api=$apiLevel"
        if (isAlreadyApplied(rootfs, manifestFile, sourceSig)) {
            return
        }

        rollbackInjectedFiles(rootfs, manifestFile)

        val rootfsCanon = rootfs.toPath().toAbsolutePath().normalize()
        val extractedRelPaths = mutableListOf<String>()
        var declaredApi: Int? = null
        try {
            opener(assetPath).buffered(128 * 1024).use { raw ->
                ZipInputStream(raw).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        if (entry.isDirectory) {
                            zis.closeEntry()
                            continue
                        }
                        if (entry.name == "build.prop") {
                            val propBytes = zis.readBytes()
                            val props = Properties().apply { load(propBytes.inputStream()) }
                            if (props.getProperty("arch") == "arm64") {
                                declaredApi = props.getProperty("version")?.toIntOrNull()
                            }
                            if (declaredApi != null && declaredApi != apiLevel) {
                                throw IOException("内置 Google 服务包（API $declaredApi）与当前系统（API $apiLevel）不匹配")
                            }
                            zis.closeEntry()
                            continue
                        }
                        val mappedRel = mapEntryToRootfsRelPath(entry.name)
                        if (mappedRel != null) {
                            extractZipInputEntry(rootfs, rootfsCanon, mappedRel, zis, extractedRelPaths)
                        }
                        zis.closeEntry()
                    }
                }
            }
            if (declaredApi != null && declaredApi != apiLevel) {
                throw IOException("内置 Google 服务包（API $declaredApi）与当前系统（API $apiLevel）不匹配")
            }
            if (extractedRelPaths.isNotEmpty()) {
                writeManifestAtomically(manifestFile, sourceSig, extractedRelPaths)
            }
        } catch (e: Exception) {
            for (rel in extractedRelPaths.asReversed()) {
                runCatching { Files.deleteIfExists(rootfsCanon.resolve(rel)) }
            }
            throw e
        }
    }

    private fun extractStreamEntry(
        rootfs: File,
        rootfsCanon: java.nio.file.Path,
        mappedRel: String,
        input: InputStream,
        extractedRelPaths: MutableList<String>,
    ) {
        val targetPath = rootfsCanon.resolve(mappedRel).normalize()
        if (!targetPath.startsWith(rootfsCanon)) {
            throw IOException("拒绝越界 GApps 条目：$mappedRel")
        }
        val targetFile = targetPath.toFile()
        ensureDirWithMode(targetFile.parentFile, rootfs, GuestOverlayProvisioner.MODE_EXEC)
        val tmp = File(targetFile.parentFile, ".${targetFile.name}.tmp.${System.nanoTime()}")
        try {
            input.use { src ->
                tmp.outputStream().buffered(128 * 1024).use { output ->
                    src.copyTo(output, bufferSize = 128 * 1024)
                }
            }
            chmodFn(tmp, GuestOverlayProvisioner.MODE_FILE)
            moveReplacing(tmp, targetFile)
            chmodFn(targetFile, GuestOverlayProvisioner.MODE_FILE)
            extractedRelPaths.add(mappedRel)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
            throw e
        }
    }

    private fun extractZipInputEntry(
        rootfs: File,
        rootfsCanon: java.nio.file.Path,
        mappedRel: String,
        zis: ZipInputStream,
        extractedRelPaths: MutableList<String>,
    ) {
        val targetPath = rootfsCanon.resolve(mappedRel).normalize()
        if (!targetPath.startsWith(rootfsCanon)) {
            throw IOException("拒绝越界 GApps 条目：$mappedRel")
        }
        val targetFile = targetPath.toFile()
        ensureDirWithMode(targetFile.parentFile, rootfs, GuestOverlayProvisioner.MODE_EXEC)
        val tmp = File(targetFile.parentFile, ".${targetFile.name}.tmp.${System.nanoTime()}")
        try {
            tmp.outputStream().buffered(128 * 1024).use { output ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    val n = zis.read(buf)
                    if (n < 0) break
                    if (n > 0) output.write(buf, 0, n)
                }
            }
            chmodFn(tmp, GuestOverlayProvisioner.MODE_FILE)
            moveReplacing(tmp, targetFile)
            chmodFn(targetFile, GuestOverlayProvisioner.MODE_FILE)
            extractedRelPaths.add(mappedRel)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
            throw e
        }
    }

    private fun isAlreadyApplied(rootfs: File, manifestFile: File, expectedSourceSig: String): Boolean {
        if (!manifestFile.isFile) return false
        val lines = runCatching { manifestFile.readLines(Charsets.UTF_8) }.getOrNull() ?: return false
        if (lines.size < 2 || lines.first().trim() != expectedSourceSig) return false
        // Spot-check first, middle, and last extracted files exist so a wiped rootfs re-extracts cleanly.
        val rels = lines.drop(1).filter { it.isNotBlank() }
        if (rels.isEmpty()) return false
        val indices = listOf(0, rels.size / 2, rels.lastIndex).distinct()
        return indices.all { File(rootfs, rels[it]).isFile }
    }

    private fun rollbackInjectedFiles(rootfs: File, manifestFile: File) {
        if (!manifestFile.isFile) return
        val lines = runCatching { manifestFile.readLines(Charsets.UTF_8) }.getOrNull().orEmpty()
        val rootfsCanon = rootfs.toPath().toAbsolutePath().normalize()
        val touchedParents = linkedSetOf<File>()
        for (rel in lines.drop(1)) {
            val clean = rel.trim()
            if (clean.isEmpty()) continue
            val targetPath = rootfsCanon.resolve(clean).normalize()
            if (!targetPath.startsWith(rootfsCanon)) continue
            val file = targetPath.toFile()
            runCatching { Files.deleteIfExists(targetPath) }
            file.parentFile?.let { touchedParents.add(it) }
        }
        // Prune empty directories created solely for the overlay (deepest first).
        for (dir in touchedParents.sortedByDescending { it.absolutePath.length }) {
            var cur: File? = dir
            while (cur != null && cur.toPath().toAbsolutePath().normalize() != rootfsCanon) {
                val children = cur.list()
                if (children != null && children.isEmpty()) {
                    runCatching { Files.deleteIfExists(cur.toPath()) }
                    cur = cur.parentFile
                } else {
                    break
                }
            }
        }
        runCatching { Files.deleteIfExists(manifestFile.toPath()) }
    }

    private fun ensureDirWithMode(dir: File?, rootfs: File, mode: Int) {
        if (dir == null) return
        val chain = mutableListOf<File>()
        var cur: File? = dir
        val rootCanon = rootfs.toPath().toAbsolutePath().normalize()
        while (cur != null && !cur.exists() && cur.toPath().toAbsolutePath().normalize() != rootCanon) {
            chain.add(cur)
            cur = cur.parentFile
        }
        for (d in chain.asReversed()) {
            d.mkdir()
            chmodFn(d, mode)
        }
    }

    private fun writeManifestAtomically(dest: File, sourceSig: String, relPaths: List<String>) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, ".${dest.name}.tmp.${System.nanoTime()}")
        try {
            tmp.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(sourceSig)
                writer.newLine()
                for (rel in relPaths) {
                    writer.write(rel)
                    writer.newLine()
                }
            }
            moveReplacing(tmp, dest)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
            throw e
        }
    }

    private fun moveReplacing(tmp: File, dest: File) {
        try {
            Files.move(
                tmp.toPath(),
                dest.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val ASSET_URI_PREFIX = "asset://"
        private const val MANIFEST_REL_PATH = "rootless/.gapps_overlay_manifest"

        fun bundledAssetPathFor(apiLevel: Int): String = "addons/gapps/gapps-api$apiLevel.zip"

        private val ALLOWED_SUBTREES = listOf(
            "system/product/priv-app/",
            "system/product/app/",
            "system/product/etc/permissions/",
            "system/product/etc/default-permissions/",
            "system/product/etc/preferred-apps/",
            "system/product/etc/security/",
            "system/product/etc/sysconfig/",
            "system/product/framework/",
            "system/product/overlay/",
            "system/product/lib/",
            "system/product/lib64/",
            "system/system_ext/priv-app/",
            "system/system_ext/app/",
            "system/system_ext/etc/permissions/",
            "system/system_ext/etc/sysconfig/",
            "system/system_ext/framework/",
            "system/system_ext/lib/",
            "system/system_ext/lib64/",
            "system/priv-app/",
            "system/app/",
            "system/etc/permissions/",
            "system/etc/default-permissions/",
            "system/etc/preferred-apps/",
            "system/etc/sysconfig/",
            "system/framework/",
            "system/lib/",
            "system/lib64/",
        )

        /**
         * Normalizes MindTheGapps / standard GApps ZIP entry paths into guest rootfs relative paths.
         * Returns null for installer metadata (`META-INF/`, `install/`, scripts), SetupWizard (which
         * blocks launcher access on already-provisioned container rootfs), or unsafe paths.
         */
        fun mapEntryToRootfsRelPath(entryName: String): String? {
            val normalized = entryName.replace('\\', '/').trimStart('/')
            if (normalized.isEmpty() || normalized.contains("..") || normalized.endsWith("/")) return null
            val candidate = when {
                normalized.startsWith("system/") -> normalized
                normalized.startsWith("product/") -> "system/$normalized"
                normalized.startsWith("system_ext/") -> "system/$normalized"
                else -> return null
            }
            if (candidate.contains("/SetupWizard/", ignoreCase = true)) return null
            return if (ALLOWED_SUBTREES.any { candidate.startsWith(it) }) candidate else null
        }

        fun inspectArchive(zipFile: File): GappsArchiveInfo {
            if (!zipFile.isFile || !zipFile.canRead()) {
                return GappsArchiveInfo(
                    valid = false,
                    fileName = zipFile.name,
                    sizeBytes = 0L,
                    apkCount = 0,
                    permissionXmlCount = 0,
                    hasPlayStore = false,
                    hasPlayServices = false,
                    hasGsf = false,
                    reason = "无法读取所选 GApps 压缩包",
                )
            }
            return try {
                var apks = 0
                var xmls = 0
                var playStore = false
                var playServices = false
                var gsf = false
                val apiLevel = ZipFile(zipFile).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val e = entries.nextElement()
                        if (e.isDirectory) continue
                        val mapped = mapEntryToRootfsRelPath(e.name) ?: continue
                        val lower = mapped.lowercase(Locale.ROOT)
                        if (lower.endsWith(".apk")) {
                            apks++
                            if ("phonesky" in lower || "vending" in lower) playStore = true
                            if ("gmscore" in lower || "prebuiltgms" in lower) playServices = true
                            if ("googleservicesframework" in lower || "/gsf" in lower) gsf = true
                        } else if (lower.endsWith(".xml") && "/etc/permissions/" in lower) {
                            xmls++
                        }
                    }
                    GappsVersion.read(zip, zipFile.name)
                }
                val valid = apks > 0 && apiLevel != null
                GappsArchiveInfo(
                    valid = valid,
                    fileName = zipFile.name,
                    sizeBytes = zipFile.length(),
                    apkCount = apks,
                    permissionXmlCount = xmls,
                    hasPlayStore = playStore,
                    hasPlayServices = playServices,
                    hasGsf = gsf,
                    apiLevel = apiLevel,
                    reason = when {
                        apiLevel == null -> "无法确认 Google 服务包的 ARM64 架构和系统版本，请选择包含 build.prop 的 MindTheGapps ZIP。"
                        apks == 0 -> "未在压缩包内找到标准系统 APK。"
                        else -> ""
                    },
                )
            } catch (e: Exception) {
                GappsArchiveInfo(
                    valid = false,
                    fileName = zipFile.name,
                    sizeBytes = zipFile.length(),
                    apkCount = 0,
                    permissionXmlCount = 0,
                    hasPlayStore = false,
                    hasPlayServices = false,
                    hasGsf = false,
                    reason = "解析 GApps ZIP 失败：${e.message}",
                )
            }
        }

        /** Host-side zero-exec check whether the container rootfs contains Play Services / Play Store. */
        fun hasGmsInRootfs(instanceDir: File): Boolean {
            val rootfs = File(instanceDir, "rootless/rootfs")
            if (!rootfs.isDirectory) return false
            val dirs = listOf(
                "system/product/priv-app",
                "system/priv-app",
                "system/system_ext/priv-app",
            )
            for (rel in dirs) {
                val names = File(rootfs, rel).list().orEmpty()
                if (names.any { n ->
                        val l = n.lowercase(Locale.ROOT)
                        "gmscore" in l || "phonesky" in l || "googleservicesframework" in l
                    }
                ) {
                    return true
                }
            }
            return false
        }
    }
}
