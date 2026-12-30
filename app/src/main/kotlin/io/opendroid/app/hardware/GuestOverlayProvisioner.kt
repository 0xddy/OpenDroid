package io.opendroid.app.hardware

import android.content.res.AssetManager
import android.system.Os
import io.opendroid.engine.api.CameraLensFacing
import io.opendroid.engine.api.CameraLensInfo
import java.io.File
import java.io.InputStream
import java.nio.file.Files

/**
 * ROM-agnostic guest overlay provisioner staged before every container boot (including first boot).
 *
 * Applies standard Android 13+ AIDL HAL overlays + gated guest su bridge directly into
 * `<instanceDir>/rootless/rootfs/` without touching third_party/wayondroid or requiring
 * pre-repacked .vrom archives:
 * - R04: `/system/xbin/su` (mode 04755) + `/system/bin/su` symlink ONLY when containerRootEnabled=true;
 *        explicitly removed when containerRootEnabled=false.
 * - R06: `/vendor/bin/opendroid-sensors` + init `.rc` + VINTF AIDL `ISensors/default` fragment.
 * - R07: `/system/bin/opendroid-camera` + init `.rc` + VINTF AIDL `ICameraProvider/internal/0` fragment
 *        + `/system/etc/opendroid-cameras.conf` populated from host CameraManager characteristics.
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
    ) {
        // Clear any leftover bridge descriptor from an interrupted previous run before booting.
        runCatching {
            Files.deleteIfExists(
                File(instanceDir, "rootless/data/local/tmp/${HardwareBridgeServer.DESCRIPTOR_FILENAME}").toPath(),
            )
        }
        val rootfs = File(instanceDir, "rootless/rootfs")
        if (!rootfs.isDirectory) return

        applyRootOverlay(rootfs, containerRootEnabled)
        applySensorsHalOverlay(rootfs)
        applyCameraHalOverlay(rootfs, hostLenses)
        stripObsoleteHidlEntries(rootfs)
    }

    private fun applyRootOverlay(rootfs: File, containerRootEnabled: Boolean) {
        val xbinSu = File(rootfs, "system/xbin/su")
        val binSu = File(rootfs, "system/bin/su")
        if (containerRootEnabled) {
            copyAsset("guest/opendroid-su", xbinSu, MODE_SETUID_EXEC)
            binSu.parentFile?.mkdirs()
            symlinkFn("/system/xbin/su", binSu)
        } else {
            runCatching { Files.deleteIfExists(xbinSu.toPath()) }
            runCatching { Files.deleteIfExists(binSu.toPath()) }
        }
    }

    private fun applySensorsHalOverlay(rootfs: File) {
        copyAsset(
            "guest/opendroid-sensors",
            File(rootfs, "vendor/bin/opendroid-sensors"),
            MODE_EXEC,
        )
        copyAsset(
            "guest/android.hardware.sensors@1.0-service.waydroid.rc",
            File(rootfs, "vendor/etc/init/android.hardware.sensors@1.0-service.waydroid.rc"),
            MODE_FILE,
        )
        copyAsset(
            "guest/opendroid-sensors.xml",
            File(rootfs, "vendor/etc/vintf/manifest/opendroid-sensors.xml"),
            MODE_FILE,
        )
    }

    private fun applyCameraHalOverlay(rootfs: File, hostLenses: List<CameraLensInfo>) {
        copyAsset(
            "guest/opendroid-camera",
            File(rootfs, "system/bin/opendroid-camera"),
            MODE_EXEC,
        )
        copyAsset(
            "guest/opendroid-camera.rc",
            File(rootfs, "system/etc/init/opendroid-camera.rc"),
            MODE_FILE,
        )
        copyAsset(
            "guest/opendroid-camera.xml",
            File(rootfs, "vendor/etc/vintf/manifest/opendroid-camera.xml"),
            MODE_FILE,
        )
        copyAsset(
            "guest/opendroid-gralloc-sw.so",
            File(rootfs, "vendor/lib64/hw/gralloc.opendroid.so"),
            MODE_FILE,
        )
        val confFile = File(rootfs, "system/etc/opendroid-cameras.conf")
        confFile.parentFile?.mkdirs()
        confFile.writeText(formatCamerasConfig(hostLenses))
        chmodFn(confFile, MODE_FILE)
    }

    private fun stripObsoleteHidlEntries(rootfs: File) {
        val manifest = File(rootfs, "vendor/etc/vintf/manifest.xml")
        if (!manifest.isFile) return
        val original = runCatching { manifest.readText(Charsets.UTF_8) }.getOrNull() ?: return
        val updated = stripHidlHalFromVintfManifest(
            stripHidlHalFromVintfManifest(original, "android.hardware.sensors"),
            "android.hardware.camera.provider",
        )
        if (updated != original) {
            manifest.writeText(updated, Charsets.UTF_8)
            chmodFn(manifest, MODE_FILE)
        }
    }

    private fun copyAsset(assetPath: String, dest: File, mode: Int) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, ".${dest.name}.tmp")
        openAsset(assetPath).use { input ->
            tmp.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        chmodFn(tmp, mode)
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
            chmodFn(dest, mode)
        } else {
            chmodFn(dest, mode)
        }
    }

    companion object {
        const val MODE_FILE = 0b110_100_100 // 0644
        const val MODE_EXEC = 0b111_101_101 // 0755
        const val MODE_SETUID_EXEC = 0b100_111_101_101 // 04755

        fun formatCamerasConfig(lenses: List<CameraLensInfo>): String {
            val effective = lenses.ifEmpty {
                listOf(
                    CameraLensInfo("0", CameraLensFacing.BACK, 640, 480, 90),
                    CameraLensInfo("1", CameraLensFacing.FRONT, 640, 480, 270),
                )
            }
            return buildString {
                appendLine("# Generated by OpenDroid GuestOverlayProvisioner before container boot")
                for (lens in effective) {
                    val facing = if (lens.facing == CameraLensFacing.FRONT) "front" else "back"
                    val primary = "${lens.previewWidth}x${lens.previewHeight}"
                    val extra = if (lens.previewWidth > 320 && lens.previewHeight > 240) " 320x240" else ""
                    appendLine("${lens.cameraId} $facing ${lens.sensorOrientation} $primary$extra | $primary")
                }
            }
        }

        /**
         * Removes `<hal format="hidl">...</hal>` blocks matching [halName] from a VINTF manifest
         * while preserving AIDL entries and all other HAL declarations.
         */
        fun stripHidlHalFromVintfManifest(xml: String, halName: String): String {
            val sb = StringBuilder(xml.length)
            var pos = 0
            while (pos < xml.length) {
                val start = xml.indexOf("<hal", pos)
                if (start < 0) {
                    sb.append(xml, pos, xml.length)
                    break
                }
                val endTag = xml.indexOf("</hal>", start)
                if (endTag < 0) {
                    sb.append(xml, pos, xml.length)
                    break
                }
                val stop = endTag + "</hal>".length
                val block = xml.substring(start, stop)
                val isHidl = block.contains("format=\"hidl\"") || !block.contains("format=\"aidl\"")
                val matchesName = block.contains("<name>$halName</name>")
                if (isHidl && matchesName) {
                    var lineStart = start
                    while (lineStart > pos && (xml[lineStart - 1] == ' ' || xml[lineStart - 1] == '\t')) {
                        lineStart--
                    }
                    sb.append(xml, pos, lineStart)
                    pos = if (stop < xml.length && xml[stop] == '\n') stop + 1 else stop
                } else {
                    sb.append(xml, pos, stop)
                    pos = stop
                }
            }
            return sb.toString()
        }
    }
}
