package io.opendroid.guest

import android.content.res.AssetManager
import android.system.Os
import io.opendroid.engine.api.BridgeWireProtocol
import io.opendroid.engine.api.CameraLensFacing
import io.opendroid.engine.api.CameraLensInfo
import io.opendroid.engine.api.HostSensorDescriptor
import io.opendroid.instance.ResolvedDeviceEnvironment
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale

/**
 * Stages hardware, optional apps and supported product overlays before guest init.
 * Keep vendor HALs and the ROM's original framework and signatures intact.
 */
class GuestOverlayProvisioner(
    private val openAsset: (String) -> InputStream,
    private val chmodFn: (File, Int) -> Unit = { file, mode ->
        runCatching { Os.chmod(file.absolutePath, mode) }
    },
    private val symlinkFn: (String, File) -> Unit = { target, link ->
        runCatching {
            Files.deleteIfExists(link.toPath())
            Os.symlink(target, link.absolutePath)
        }
    },
) {
    constructor(assets: AssetManager) : this(openAsset = { path -> assets.open(path) })

    fun apply(
        instanceDir: File,
        containerRootEnabled: Boolean,
        hostLenses: List<CameraLensInfo>,
        hostSensors: List<HostSensorDescriptor> = emptyList(),
        environment: ResolvedDeviceEnvironment? = null,
        googleServicesEnabled: Boolean = false,
        gappsArchivePath: String = "",
        lsposedEnabled: Boolean = false,
        apiLevel: Int = 33,
    ) {
        // Clear any stale bridge descriptor & framebuffer from interrupted runs.
        runCatching { Files.deleteIfExists(File(instanceDir, BridgeWireProtocol.DESCRIPTOR_RELATIVE_PATH).toPath()) }
        runCatching { Files.deleteIfExists(File(instanceDir, "rootless/data/local/tmp/opendroid-hw-bridge.json").toPath()) }
        runCatching { Files.deleteIfExists(File(instanceDir, "shared/vinefb").toPath()) }

        val rootfs = File(instanceDir, "rootless/rootfs")
        if (!rootfs.isDirectory) return

        cleanupLegacyArtifacts(rootfs)
        ensureDefaultLegacyHalBindings(rootfs)
        applyRootOverlay(rootfs, containerRootEnabled)
        GappsOverlayInstaller(chmodFn, openAsset).apply(
            instanceDir = instanceDir,
            rootfs = rootfs,
            enabled = googleServicesEnabled,
            gappsArchivePath = gappsArchivePath,
            apiLevel = apiLevel,
        )
        LSPosedOverlayInstaller(openAsset, chmodFn).apply(
            instanceDir = instanceDir,
            rootfs = rootfs,
            enabled = lsposedEnabled,
        )
        installHardwareOverlays(rootfs, hostSensors, hostLenses)
        if (apiLevel == 33) {
            patchAndroid13LibvintfGkiCompat(rootfs)
            relaxLegacyCompatMatrixEntries(rootfs)
            patchAndroid13MdnsService(rootfs)
        }
        if (environment != null) {
            applyDeviceEnvironmentProps(instanceDir, rootfs, environment)
        }
        configureLineageServices(rootfs, apiLevel)
        removeWaydroidBloatApps(rootfs)
    }

    // The resource overlay replaces a complete service array. Never apply it
    // to an unrecognised platform resource APK, even on the same API level.
    internal fun configureLineageServices(rootfs: File, apiLevel: Int) {
        val root = rootfs.canonicalFile
        val framework = root.resolve("system/framework/org.lineageos.platform-res.apk")
        val overlays = root.resolve("system/product/overlay")
        val target = overlays.resolve("OpenDroidServices.apk")
        val marker = root.parentFile.resolve("lineage-services.sha256")
        // The marker lives outside the guest. Never replace an unrelated APK,
        // follow a guest symlink, or delete a file altered since installation.
        if (target.canonicalFile != target || Files.isSymbolicLink(target.toPath())) return
        val existing = if (target.exists()) {
            if (!target.isFile || target.length() > 1024 * 1024) return
            target.readBytes().sha256()
        } else null
        val managed = existing != null && Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) &&
            marker.length() == 64L && marker.readText() == existing
        val supported = apiLevel == 36 && framework.canonicalFile == framework &&
            framework.isFile && framework.length() == 317706L &&
            framework.readBytes().sha256() == LINEAGE_23_RES_SHA256 &&
            Files.notExists(overlays.resolve("config/config.xml").toPath(), NOFOLLOW_LINKS)
        if (!supported) {
            if (managed) {
                Files.delete(target.toPath())
                Files.delete(marker.toPath())
            }
            return
        }
        val apk = openAsset("guest/OpenDroidServices.apk").use { it.readBytes() }
        val digest = apk.sha256()
        if (existing != null && !managed && existing != digest) return
        if (existing != digest) writeBytesAtomically(target, apk)
        if (!managed || existing != digest) writeTextAtomically(marker, digest)
    }

    private fun ByteArray.sha256(): String = MessageDigest.getInstance("SHA-256")
        .digest(this).joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun cleanupLegacyArtifacts(rootfs: File) {
        val legacyPaths = listOf(
            "vendor/bin/opendroid-sensors",
            "vendor/etc/vintf/manifest/opendroid-sensors.xml",
            "system/bin/opendroid-camera",
            "system/etc/init/opendroid-camera.rc",
            "vendor/etc/vintf/manifest/opendroid-camera.xml",
            "system/etc/opendroid-cameras.conf",
            "vendor/lib64/hw/gralloc.opendroid.so",
        )
        for (rel in legacyPaths) {
            runCatching { Files.deleteIfExists(File(rootfs, rel).toPath()) }
        }
    }

    /**
     * Android's libhardware resolves legacy HAL .so modules via
     * `<id>.<ro.hardware>.so` -> `<id>.<ro.product.board>.so` -> `<id>.<ro.board.platform>.so` -> `<id>.default.so`.
     * Once `ro.board.platform` is rewritten away from `waydroid` to match the host or custom profile,
     * Waydroid's stock `*.waydroid.so` modules (`audio.primary`, `gatekeeper`, `hwcomposer`, `memtrack`)
     * must also exist under `*.default.so` so every platform identity boots cleanly without crashes.
     */
    private fun ensureDefaultLegacyHalBindings(rootfs: File) {
        val modules = listOf("audio.primary", "gatekeeper", "hwcomposer", "memtrack")
        for (libDirRel in listOf("vendor/lib64/hw", "vendor/lib/hw")) {
            val hwDir = File(rootfs, libDirRel)
            if (!hwDir.isDirectory) continue
            for (module in modules) {
                val src = File(hwDir, "$module.waydroid.so")
                if (!src.isFile) continue
                val dst = File(hwDir, "$module.default.so")
                // Older images can ship a stub of the same size as the real audio HAL.
                dst.installIfChanged(MODE_FILE, src::inputStream)
            }
        }
    }

    /**
     * Android 13's `libvintf.so::RuntimeInfo::gkiAndroidReleaseToLevel()` hard-aborts via
     * `LOG(FATAL)` when running a `user` build on Android 14/15/16/17 host GKI kernels
     * (`level = androidRelease - 6 >= 8`). When the exact 4-instruction ARM64 sequence is
     * present in `system/lib64/libvintf.so`, clamp `level >= 8` to `Level::T` (7) idempotently
     * so `ro.build.type=user` + `ro.treble.enabled=true` boot cleanly on modern host kernels.
     */
    private fun patchAndroid13LibvintfGkiCompat(rootfs: File) {
        val lib = File(rootfs, "system/lib64/libvintf.so")
        if (!lib.isFile) return
        val bytes = runCatching { lib.readBytes() }.getOrNull() ?: return
        val patched = patchLibvintfGkiLevelClamp(bytes) ?: return
        writeBytesAtomically(lib, patched, MODE_FILE)
    }

    private fun applyRootOverlay(rootfs: File, containerRootEnabled: Boolean) {
        val xbinSu = File(rootfs, "system/xbin/su")
        val binSu = File(rootfs, "system/bin/su")
        if (containerRootEnabled) {
            copyAsset("guest/su", xbinSu, MODE_SETUID_EXEC)
            binSu.parentFile?.mkdirs()
            symlinkFn("/system/xbin/su", binSu)
        } else {
            runCatching { Files.deleteIfExists(xbinSu.toPath()) }
            runCatching { Files.deleteIfExists(binSu.toPath()) }
        }
    }

    private fun installHardwareOverlays(
        rootfs: File,
        sensors: List<HostSensorDescriptor>,
        lenses: List<CameraLensInfo>,
    ) {
        fun install(path: String, mode: Int = MODE_FILE) {
            val dest = rootfs.resolve(path)
            val asset = "guest/${dest.name}"
            dest.installIfChanged(mode) { openAsset(asset) }
        }

        for (hal in guestHals) {
            install(hal.executable, MODE_EXEC)
            install(hal.initScript)
            install(hal.declaration)
        }
        install("vendor/lib64/hw/gralloc.sw_ext.so")
        install("vendor/bin/system_heap_probe", MODE_EXEC)

        val sensorDir = rootfs.resolve("vendor/etc/sensors")
        sensorDir.mkdirs()
        chmodFn(sensorDir, MODE_EXEC)
        sensorDir.resolve("hals.conf").writeConfigIfChanged(formatSensorsConfig(sensors))
        rootfs.resolve("system/etc/camera_profiles.conf").writeConfigIfChanged(formatCamerasConfig(lenses))
        rootfs.resolve("vendor/etc/vintf/manifest.xml").patchIfPresent { xml ->
            xml.withoutReplacedHidlHals()
        }
    }

    private fun File.writeConfigIfChanged(content: String) {
        val bytes = content.encodeToByteArray()
        installIfChanged(MODE_FILE) { bytes.inputStream() }
    }

    private fun File.installIfChanged(mode: Int, openSource: () -> InputStream) {
        if (hasSameContents(openSource)) {
            chmodFn(this, mode)
            return
        }
        replaceAtomically(mode) { output -> openSource().use { it.copyTo(output) } }
    }

    private fun File.patchIfPresent(transform: (String) -> String) {
        if (!Files.isRegularFile(toPath(), NOFOLLOW_LINKS)) return
        val original = readText()
        val updated = transform(original)
        if (updated != original) writeTextAtomically(this, updated)
    }

    /**
     * Marks legacy HIDL `android.hardware.drm` (replaced by AIDL clearkey) and
     * `android.hardware.media.omx` (stripped by rootless_prep) as optional in
     * `compatibility_matrix.3.xml`, relaxes strict GKI kernel `<config>` blocks
     * for the active host kernel major.minor across `compatibility_matrix.3..7.xml`
     * (so `libvintf` falls through to the minimal `<kernel version="X.Y.0" level="7"/>`
     * entry without failing on missing vendor-kernel options such as
     * `CONFIG_SECURITY_PERF_EVENTS_RESTRICT` or unreadable `/proc/config.gz`),
     * so `VintfObject.verifyWithoutAvb()` returns 0 on `user/release-keys` builds
     * without showing the system error dialog on boot.
     */
    private fun relaxLegacyCompatMatrixEntries(rootfs: File) {
        val dir = rootfs.resolve("system/etc/vintf")
        val hostKernel = detectHostKernelMajorMinor()
        for (level in 3..6) {
            dir.resolve("compatibility_matrix.$level.xml").patchIfPresent { xml ->
                var updated = if (level == 3) xml.withOptionalLegacyHidlHals() else xml
                updated = stripKernelConfigBlocksForHost(updated, hostKernel)
                updated
            }
        }
        // Preserve the Android 13 fallback when the guest cannot read the host policy version.
        dir.resolve("compatibility_matrix.device.xml").patchIfPresent { xml ->
            xml.replace(Regex("""<kernel-sepolicy-version>\d+</kernel-sepolicy-version>"""),
                "<kernel-sepolicy-version>0</kernel-sepolicy-version>")
        }
        dir.resolve("compatibility_matrix.7.xml").patchIfPresent { xml ->
            ensureHostKernelInCompatMatrix7(
                stripKernelConfigBlocksForHost(xml, hostKernel),
                hostKernel,
            )
        }
        // Android 13's Waydroid vendor manifest declares target-level="3" without a
        // <kernel target-level="..."/> element. On non-GKI host kernels >= 4.19 (e.g.
        // 4.19.157 on Snapdragon 865), libvintf rejects the missing kernel FCM level
        // ("Kernel FCM version is not specified") unless explicitly pinned to level 7.
        rootfs.resolve("vendor/etc/vintf/manifest.xml").patchIfPresent { xml ->
            ensureKernelTargetLevelInDeviceManifest(xml, targetLevel = 7)
        }
    }

    private fun detectHostKernelMajorMinor(): String? {
        val release = runCatching { Os.uname().release }.getOrNull() ?: return null
        val m = Regex("""^(\d+\.\d+)""").find(release) ?: return null
        return "${m.groupValues[1]}.0"
    }

    private fun applyDeviceEnvironmentProps(
        instanceDir: File,
        rootfs: File,
        env: ResolvedDeviceEnvironment,
    ) {
        // Backup pristine ROM build.prop files outside rootfs so repeated profile switches are lossless
        // and no backup files ever exist inside the guest filesystem.
        val backupRoot = File(instanceDir, "rootless/.orig_props")
        val propRelPaths = listOf(
            "system/build.prop",
            "system/product/etc/build.prop",
            "system/system_ext/etc/build.prop",
            "system/system_dlkm/etc/build.prop",
            "vendor/build.prop",
            "vendor/odm/etc/build.prop",
            "vendor/odm_dlkm/etc/build.prop",
            "vendor/vendor_dlkm/etc/build.prop",
        )
        for (rel in propRelPaths) {
            val target = File(rootfs, rel)
            if (!target.isFile) continue
            val backup = File(backupRoot, rel)
            val sourceText = if (backup.isFile) {
                backup.readText(Charsets.UTF_8)
            } else {
                val orig = target.readText(Charsets.UTF_8)
                // Commit pristine backup atomically BEFORE modifying live build.prop; abort if backup fails.
                writeTextAtomically(backup, orig, MODE_FILE)
                orig
            }

            val appendExtras = (rel == "system/product/etc/build.prop")
            val sanitized = sanitizeBuildProp(sourceText, env, appendGlobalOverrides = appendExtras)
            if (sanitized != runCatching { target.readText(Charsets.UTF_8) }.getOrNull()) {
                writeTextAtomically(target, sanitized, MODE_FILE)
            }
        }
        // Apply timezone on post-fs-data so even pre-existing containers whose persistent_properties
        // stored "GMT" adopt the host/custom timezone before system_server starts.
        if (env.timezone.isNotBlank() && env.timezone.all { it.isLetterOrDigit() || it in "/_-+" }) {
            val tzRc = File(rootfs, "vendor/etc/init/init.tz.rc")
            tzRc.writeConfigIfChanged("on post-fs-data\n    setprop persist.sys.timezone ${env.timezone}\n")
        }
    }

    /**
     * Android 13's `mdnsd` uses legacy `FD_SET()` (max fd 1024), which aborts under FORTIFY
     * (`FD_SET: file descriptor >= FD_SETSIZE 1024`) in rootless containers where higher FDs are
     * assigned. Point its on-demand oneshot service to `/system/bin/true` so `ctl.start mdnsd`
     * exits 0 cleanly without generating startup tombstones or leaving any container markers.
     */
    private fun patchAndroid13MdnsService(rootfs: File) {
        rootfs.resolve("system/etc/init/mdnsd.rc").patchIfPresent { rc ->
            val service = Regex("""(?m)^[ \t]*service[ \t]+mdnsd[ \t]+/system/bin/mdnsd[ \t]*$""")
                .find(rc) ?: return@patchIfPresent rc
            // A vendor may put other services, actions or imports in this same file.
            val next = Regex("""(?m)^[ \t]*(?:service|on|import)[ \t]""")
                .find(rc, service.range.last + 1)
            val replacement = """
                service mdnsd /system/bin/true
                    class main
                    user mdnsr
                    group inet
                    disabled
                    oneshot
            """.trimIndent() + "\n"
            rc.replaceRange(service.range.first, next?.range?.first ?: rc.length, replacement)
        }
    }

    private fun removeWaydroidBloatApps(rootfs: File) {
        val bloatPaths = listOf(
            "system/system_ext/priv-app/WaydroidUpdater",
            "system/system_ext/etc/permissions/privapp_whitelist_org.lineageos.waydroidupdater.xml",
        )
        for (rel in bloatPaths) {
            val f = File(rootfs, rel)
            if (f.exists()) {
                runCatching { f.deleteRecursively() }
            }
        }
    }

    private fun writeTextAtomically(dest: File, content: String, mode: Int = MODE_FILE) {
        writeBytesAtomically(dest, content.toByteArray(Charsets.UTF_8), mode)
    }

    private fun writeBytesAtomically(dest: File, content: ByteArray, mode: Int = MODE_FILE) {
        dest.replaceAtomically(mode) { it.write(content) }
    }

    private fun copyAsset(assetPath: String, dest: File, mode: Int) {
        dest.replaceAtomically(mode) { output -> openAsset(assetPath).use { it.copyTo(output) } }
    }

    private fun File.replaceAtomically(mode: Int, write: (OutputStream) -> Unit) {
        val dir = parentFile ?: throw IOException("Missing parent directory for $absolutePath")
        dir.mkdirs()
        val tmp = File.createTempFile(".$name.", ".tmp", dir)
        try {
            tmp.outputStream().use(write)
            chmodFn(tmp, mode)
            try {
                Files.move(tmp.toPath(), toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            chmodFn(this, mode)
        } finally {
            tmp.delete()
        }
    }

    companion object {
        private const val LINEAGE_23_RES_SHA256 = "a4edb58aa74880fb0fbbdc8fa7aa8019f09b0d7d144fca5d01b8dcfde4738c56"

        const val MODE_FILE = 0b110_100_100 // 0644
        const val MODE_EXEC = 0b111_101_101 // 0755
        const val MODE_SETUID_EXEC = 0b100_111_101_101 // 04755

        fun formatSensorsConfig(sensors: List<HostSensorDescriptor>): String {
            val effective = sensors.ifEmpty {
                listOf(
                    HostSensorDescriptor(1, 1, "android.sensor.accelerometer", "BMI260 Accelerometer", "Bosch", 1, 39.2266f, 0.00119f, 0.13f, 20000, 200000, 0),
                    HostSensorDescriptor(4, 4, "android.sensor.gyroscope", "BMI260 Gyroscope", "Bosch", 1, 34.9066f, 0.00106f, 0.55f, 20000, 200000, 0),
                )
            }
            return buildString {
                for (s in effective) {
                    val cleanName = s.name.replace('|', ' ').replace('\n', ' ')
                    val cleanVendor = s.vendor.replace('|', ' ').replace('\n', ' ')
                    append(s.handle).append('|')
                    append(s.type).append('|')
                    append(s.typeString).append('|')
                    append(cleanName).append('|')
                    append(cleanVendor).append('|')
                    append(s.version).append('|')
                    append(String.format(Locale.ROOT, "%.5f", s.maxRange)).append('|')
                    append(String.format(Locale.ROOT, "%.6f", s.resolution)).append('|')
                    append(String.format(Locale.ROOT, "%.3f", s.powerMa)).append('|')
                    append(s.minDelayUs).append('|')
                    append(s.maxDelayUs).append('|')
                    append(s.flags).append('\n')
                }
            }
        }

        fun formatCamerasConfig(lenses: List<CameraLensInfo>): String {
            val effective = lenses.ifEmpty {
                listOf(
                    CameraLensInfo("0", CameraLensFacing.BACK, 640, 480, 90, 4.2f, 4.8f, 3.6f, 640, 480, true),
                    CameraLensInfo("1", CameraLensFacing.FRONT, 640, 480, 270, 2.8f, 3.6f, 2.7f, 640, 480, false),
                )
            }
            return buildString {
                for (lens in effective) {
                    val facing = if (lens.facing == CameraLensFacing.FRONT) "front" else "back"
                    val primary = "${lens.previewWidth}x${lens.previewHeight}"
                    val extraSizes = buildList {
                        add(primary)
                        if (lens.previewWidth > 320 && lens.previewHeight > 240) add("320x240")
                        for (s in lens.extraPreviewSizes) {
                            if (s !in this) add(s)
                        }
                    }.joinToString(" ")
                    val optics = String.format(
                        Locale.ROOT,
                        "focal=%.2f sensor=%.2fx%.2f flash=%d",
                        lens.focalLengthMm,
                        lens.sensorSizeW,
                        lens.sensorSizeH,
                        if (lens.flashAvailable) 1 else 0,
                    )
                    appendLine("${lens.cameraId} $facing ${lens.sensorOrientation} $optics $extraSizes | $primary")
                }
            }
        }

        /**
         * Rewrites all build/product/board/hardware properties to match [env] and strips every
         * LineageOS/Waydroid/test-keys/userdebug marker cleanly.
         */
        fun sanitizeBuildProp(
            original: String,
            env: ResolvedDeviceEnvironment,
            appendGlobalOverrides: Boolean = false,
        ): String {
            val description = "${env.productName}-${env.buildType} 13 ${env.buildId} ${env.buildIncremental} ${env.buildTags}"
            val flavor = "${env.productName}-${env.buildType}"
            val out = StringBuilder(original.length + 512)
            val seenKeys = mutableSetOf<String>()

            for (rawLine in original.lineSequence()) {
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    // Drop comments referencing waydroid/lineage
                    if (!trimmed.contains("waydroid", ignoreCase = true) && !trimmed.contains("lineage", ignoreCase = true)) {
                        out.appendLine(rawLine)
                    }
                    continue
                }
                val eq = rawLine.indexOf('=')
                if (eq <= 0) {
                    out.appendLine(rawLine)
                    continue
                }
                val key = rawLine.substring(0, eq).trim()
                // Strip LineageOS / Waydroid custom keys completely
                if (key.startsWith("ro.lineage.") || key == "ro.modversion" || key == "ro.lineagelegal.url" ||
                    key.startsWith("waydroid.")
                ) {
                    continue
                }
                seenKeys.add(key)

                val replacement: String? = when {
                    key == "ro.product.brand" || key.matches(Regex("""^ro\.product\.[a-z_]+\.brand$""")) -> env.brand
                    key == "ro.product.manufacturer" || key.matches(Regex("""^ro\.product\.[a-z_]+\.manufacturer$""")) -> env.manufacturer
                    key == "ro.product.model" || key.matches(Regex("""^ro\.product\.[a-z_]+\.model$""")) -> env.model
                    key == "ro.product.device" || key.matches(Regex("""^ro\.product\.[a-z_]+\.device$""")) -> env.device
                    key == "ro.product.name" || key.matches(Regex("""^ro\.product\.[a-z_]+\.name$""")) -> env.productName
                    key == "ro.build.product" -> env.device
                    key == "ro.build.fingerprint" || key.matches(Regex("""^ro\.[a-z_]+\.build\.fingerprint$""")) -> env.buildFingerprint
                    key == "ro.build.id" || key.matches(Regex("""^ro\.[a-z_]+\.build\.id$""")) -> env.buildId
                    key == "ro.build.display.id" -> env.buildDisplayId
                    key == "ro.build.description" -> description
                    key == "ro.build.flavor" -> flavor
                    key == "ro.build.tags" || key.matches(Regex("""^ro\.[a-z_]+\.build\.tags$""")) -> env.buildTags
                    key == "ro.build.type" || key.matches(Regex("""^ro\.[a-z_]+\.build\.type$""")) -> env.buildType
                    key == "ro.debuggable" -> "0"
                    key == "ro.build.user" -> "android-build"
                    key == "ro.build.host" -> "build-host"
                    key == "ro.build.version.incremental" || key.matches(Regex("""^ro\.[a-z_]+\.build\.version\.incremental$""")) -> env.buildIncremental
                    key == "ro.build.version.security_patch" -> env.securityPatch
                    key == "ro.board.platform" || key == "ro.product.board" -> env.board
                    key == "ro.hardware" -> env.hardware
                    key == "ro.soc.manufacturer" -> env.socManufacturer
                    key == "ro.soc.model" -> env.socModel
                    key == "ro.product.locale" -> env.locale
                    key == "persist.sys.timezone" -> env.timezone
                    key == "persist.sys.locale" -> env.locale
                    else -> null
                }

                if (replacement != null) {
                    out.append(key).append('=').append(replacement).append('\n')
                } else {
                    out.appendLine(rawLine)
                }
            }

            if (appendGlobalOverrides) {
                val extras = linkedMapOf(
                    "ro.product.brand" to env.brand,
                    "ro.product.manufacturer" to env.manufacturer,
                    "ro.product.model" to env.model,
                    "ro.product.device" to env.device,
                    "ro.product.name" to env.productName,
                    "ro.product.board" to env.board,
                    "ro.board.platform" to env.board,
                    "ro.hardware" to env.hardware,
                    "ro.soc.manufacturer" to env.socManufacturer,
                    "ro.soc.model" to env.socModel,
                    "ro.build.fingerprint" to env.buildFingerprint,
                    "ro.build.id" to env.buildId,
                    "ro.build.display.id" to env.buildDisplayId,
                    "ro.build.description" to description,
                    "ro.build.flavor" to flavor,
                    "ro.build.tags" to env.buildTags,
                    "ro.build.type" to env.buildType,
                    "ro.build.version.incremental" to env.buildIncremental,
                    "ro.build.version.security_patch" to env.securityPatch,
                    "ro.product.locale" to env.locale,
                    "persist.sys.timezone" to env.timezone,
                    "persist.sys.locale" to env.locale,
                    "gsm.operator.alpha" to env.carrierName,
                    "gsm.operator.numeric" to env.operatorNumeric,
                    "gsm.operator.iso-country" to env.simCountryIso,
                    "gsm.sim.operator.alpha" to env.carrierName,
                    "gsm.sim.operator.numeric" to env.operatorNumeric,
                    "gsm.sim.operator.iso-country" to env.simCountryIso,
                    "gsm.sim.state" to "READY",
                    "gsm.network.type" to env.networkType,
                )
                // Add consistent OEM ROM identity markers when simulating ColorOS / HyperOS devices.
                if (env.brand.equals("OPPO", ignoreCase = true) ||
                    env.brand.equals("OnePlus", ignoreCase = true) ||
                    env.brand.equals("realme", ignoreCase = true)
                ) {
                    val marketName = "${env.brand} ${env.model}".trim()
                    extras["ro.build.version.oplusrom"] = "V13.1.0"
                    extras["ro.build.version.oplusrom.display"] = "ColorOS 13.1"
                    extras["ro.build.version.opporom"] = "V13.1.0"
                    extras["ro.vendor.oplus.market.name"] = marketName
                    extras["ro.product.marketname"] = marketName
                } else if (env.brand.equals("Xiaomi", ignoreCase = true) ||
                    env.brand.equals("Redmi", ignoreCase = true)
                ) {
                    extras["ro.miui.ui.version.name"] = "V140"
                    extras["ro.product.marketname"] = "${env.brand} ${env.model}".trim()
                }
                for ((k, v) in extras) {
                    if (k !in seenKeys && v.isNotBlank()) {
                        out.append(k).append('=').append(v).append('\n')
                    }
                }
            }
            return out.toString()
        }

        /**
         * Patches the unique ARM64 `gkiAndroidReleaseToLevel` abort sequence:
         *   mov x20, x0       (0xaa0003f4)  ->  mov x20, #7              (0xd28000f4)
         *   sub x19, x0, #6   (0xd1001813)  ->  sub x19, x0, #6          (unchanged)
         *   cmp x19, #8       (0xf100227f)  ->  cmp x19, #8              (unchanged)
         *   b.hs <fatal>      (0x54xxxx02)  ->  csel x19, x19, x20, lo   (0x9a943273)
         * Returns null if not found or already patched.
         */
        fun patchLibvintfGkiLevelClamp(elfBytes: ByteArray): ByteArray? {
            if (elfBytes.size < 16) return null
            var matchOffset = -1
            var i = 0
            while (i <= elfBytes.size - 16) {
                val w0 = readLe32(elfBytes, i)
                if (w0 == 0xaa0003f4.toInt() &&
                    readLe32(elfBytes, i + 4) == 0xd1001813.toInt() &&
                    readLe32(elfBytes, i + 8) == 0xf100227f.toInt() &&
                    (readLe32(elfBytes, i + 12) and 0xFF00001F.toInt()) == 0x54000002
                ) {
                    if (matchOffset >= 0) return null // Refuse ambiguous matches
                    matchOffset = i
                }
                i += 4
            }
            if (matchOffset < 0) return null
            val copy = elfBytes.copyOf()
            writeLe32(copy, matchOffset, 0xd28000f4.toInt())
            writeLe32(copy, matchOffset + 12, 0x9a943273.toInt())
            return copy
        }

        private fun readLe32(buf: ByteArray, off: Int): Int =
            (buf[off].toInt() and 0xFF) or
                ((buf[off + 1].toInt() and 0xFF) shl 8) or
                ((buf[off + 2].toInt() and 0xFF) shl 16) or
                ((buf[off + 3].toInt() and 0xFF) shl 24)

        private fun writeLe32(buf: ByteArray, off: Int, v: Int) {
            buf[off] = (v and 0xFF).toByte()
            buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
            buf[off + 2] = ((v ushr 16) and 0xFF).toByte()
            buf[off + 3] = ((v ushr 24) and 0xFF).toByte()
        }

        /**
         * Ensures the device VINTF manifest specifies `<kernel target-level="[targetLevel]"/>`
         * when no `<kernel ...>` element is already declared, so Android 13's `libvintf`
         * resolves kernel requirements against `compatibility_matrix.[targetLevel].xml` even
         * on non-GKI 4.19/5.x vendor kernels where `manifest.xml` has `target-level="3"`.
         */
        fun ensureKernelTargetLevelInDeviceManifest(xml: String, targetLevel: Int = 7): String {
            if (Regex("""<kernel\b""").containsMatchIn(xml)) return xml
            val closeIdx = xml.lastIndexOf("</manifest>")
            if (closeIdx < 0) return xml
            val prefix = if (closeIdx > 0 && xml[closeIdx - 1] != '\n') "\n" else ""
            return xml.substring(0, closeIdx) +
                "$prefix    <kernel target-level=\"$targetLevel\"/>\n" +
                xml.substring(closeIdx)
        }

        /**
         * Strips `<kernel version="<major>.<minor>...">...</kernel>` requirement blocks
         * matching [hostKernelVersion]'s major.minor (e.g. `"4.19.0"` -> `"4.19"`) while
         * leaving unrelated kernel versions and self-closing `<kernel .../>` entries intact.
         */
        fun stripKernelConfigBlocksForHost(xml: String, hostKernelVersion: String?): String {
            if (hostKernelVersion.isNullOrBlank()) return xml
            val majorMinor = Regex("""^(\d+\.\d+)""").find(hostKernelVersion)?.groupValues?.get(1)
                ?: return xml
            val escaped = Regex.escape(majorMinor)
            val pattern = Regex(
                """[ \t]*<kernel\b[^>]*\bversion\s*=\s*["']$escaped\.\d+["'][^>]*[^/]>(?:(?!</kernel>).)*?</kernel>\s*\n?""",
                setOf(RegexOption.DOT_MATCHES_ALL),
            )
            return pattern.replace(xml, "")
        }

        /**
         * Ensures modern host kernel versions (6.1/6.6/6.12 + active host kernel) are accepted by
         * Android 13's `compatibility_matrix.7.xml` at level 7 without requiring `/proc/config.gz`.
         */
        fun ensureHostKernelInCompatMatrix7(xml: String, hostKernelVersion: String?): String {
            val closeIdx = xml.lastIndexOf("</compatibility-matrix>")
            if (closeIdx < 0) return xml
            val versions = linkedSetOf("6.1.0", "6.6.0", "6.12.0")
            if (!hostKernelVersion.isNullOrBlank()) versions.add(hostKernelVersion)
            val additions = buildString {
                for (ver in versions) {
                    val tag = """<kernel version="$ver" level="7"/>"""
                    if (!xml.contains("""<kernel version="$ver"""")) {
                        append("    ").append(tag).append('\n')
                    }
                }
            }
            if (additions.isEmpty()) return xml
            return xml.substring(0, closeIdx) + additions + xml.substring(closeIdx)
        }
    }
}
