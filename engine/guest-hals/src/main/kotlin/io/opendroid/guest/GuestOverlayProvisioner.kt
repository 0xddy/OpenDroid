package io.opendroid.guest

import android.content.res.AssetManager
import android.system.Os
import io.opendroid.engine.api.AtomicFiles
import io.opendroid.engine.api.BridgeWireProtocol
import io.opendroid.engine.api.CameraLensInfo
import io.opendroid.engine.api.Digests
import io.opendroid.engine.api.HostSensorDescriptor
import io.opendroid.engine.api.ResolvedDeviceEnvironment
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * Stages hardware HALs, optional add-ons, compatibility patches, and device environment
 * overlays before guest init. Keep vendor HALs and the ROM's original framework intact.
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

        HardwareHalInstaller.cleanupLegacyArtifacts(rootfs)
        HardwareHalInstaller.ensureDefaultLegacyHalBindings(rootfs, chmodFn)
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
        HardwareHalInstaller.installHardwareOverlays(rootfs, hostSensors, hostLenses, openAsset, chmodFn)
        if (apiLevel == 33) {
            Android13CompatPatcher.applyAll(rootfs, chmodFn)
        }
        if (environment != null) {
            BuildPropSanitizer.applyDeviceEnvironmentProps(instanceDir, rootfs, environment, chmodFn)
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
        if (target.canonicalFile != target || Files.isSymbolicLink(target.toPath())) return
        val existing = if (target.exists()) {
            if (!target.isFile || target.length() > 1024 * 1024) return
            Digests.sha256Hex(target.readBytes())
        } else {
            null
        }
        val managed = existing != null && Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) &&
            marker.length() == 64L && marker.readText() == existing
        val supported = apiLevel == 36 && framework.canonicalFile == framework &&
            framework.isFile && framework.length() == 317706L &&
            Digests.sha256Hex(framework.readBytes()) == LINEAGE_23_RES_SHA256 &&
            Files.notExists(overlays.resolve("config/config.xml").toPath(), NOFOLLOW_LINKS)
        if (!supported) {
            if (managed) {
                Files.delete(target.toPath())
                Files.delete(marker.toPath())
            }
            return
        }
        val apk = openAsset("guest/OpenDroidServices.apk").use { it.readBytes() }
        val digest = Digests.sha256Hex(apk)
        if (existing != null && !managed && existing != digest) return
        if (existing != digest) AtomicFiles.writeBytes(target, apk, chmodFn, MODE_FILE)
        if (!managed || existing != digest) AtomicFiles.writeText(marker, digest, chmodFn, MODE_FILE)
    }

    private fun applyRootOverlay(rootfs: File, containerRootEnabled: Boolean) {
        val xbinSu = File(rootfs, "system/xbin/su")
        val binSu = File(rootfs, "system/bin/su")
        if (containerRootEnabled) {
            AtomicFiles.replace(xbinSu, chmodFn, MODE_SETUID_EXEC) { output ->
                openAsset("guest/su").use { it.copyTo(output) }
            }
            binSu.parentFile?.mkdirs()
            symlinkFn("/system/xbin/su", binSu)
        } else {
            runCatching { Files.deleteIfExists(xbinSu.toPath()) }
            runCatching { Files.deleteIfExists(binSu.toPath()) }
        }
    }

    private fun removeWaydroidBloatApps(rootfs: File) {
        val bloatPaths = listOf(
            "system/system_ext/priv-app/WaydroidUpdater",
            "system/system_ext/etc/permissions/privapp_whitelist_org.lineageos.waydroidupdater.xml",
        )
        for (rel in bloatPaths) {
            val f = File(rootfs, rel)
            if (f.exists()) runCatching { f.deleteRecursively() }
        }
    }

    companion object {
        private const val LINEAGE_23_RES_SHA256 = "a4edb58aa74880fb0fbbdc8fa7aa8019f09b0d7d144fca5d01b8dcfde4738c56"

        const val MODE_FILE = 0b110_100_100 // 0644
        const val MODE_EXEC = 0b111_101_101 // 0755
        const val MODE_SETUID_EXEC = 0b100_111_101_101 // 04755

        fun formatSensorsConfig(sensors: List<HostSensorDescriptor>): String =
            HardwareHalInstaller.formatSensorsConfig(sensors)

        fun formatCamerasConfig(lenses: List<CameraLensInfo>): String =
            HardwareHalInstaller.formatCamerasConfig(lenses)

        fun sanitizeBuildProp(
            original: String,
            env: ResolvedDeviceEnvironment,
            appendGlobalOverrides: Boolean = false,
        ): String = BuildPropSanitizer.sanitizeBuildProp(original, env, appendGlobalOverrides)

        fun patchLibvintfGkiLevelClamp(elfBytes: ByteArray): ByteArray? =
            Android13CompatPatcher.patchLibvintfGkiLevelClamp(elfBytes)

        fun ensureKernelTargetLevelInDeviceManifest(xml: String, targetLevel: Int = 7): String =
            Android13CompatPatcher.ensureKernelTargetLevelInDeviceManifest(xml, targetLevel)

        fun stripKernelConfigBlocksForHost(xml: String, hostKernelVersion: String?): String =
            Android13CompatPatcher.stripKernelConfigBlocksForHost(xml, hostKernelVersion)

        fun ensureHostKernelInCompatMatrix7(xml: String, hostKernelVersion: String?): String =
            Android13CompatPatcher.ensureHostKernelInCompatMatrix7(xml, hostKernelVersion)
    }
}
