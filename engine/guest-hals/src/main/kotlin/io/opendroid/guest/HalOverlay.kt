package io.opendroid.guest

import io.opendroid.engine.api.AtomicFiles
import io.opendroid.engine.api.CameraLensFacing
import io.opendroid.engine.api.CameraLensInfo
import io.opendroid.engine.api.HostSensorDescriptor
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Locale

/** The camera service lives in system, but all five declarations belong to the vendor manifest. */
internal class HalOverlay(
    val name: String,
    partition: String = "vendor",
    binary: String = "$name-service",
    init: String = "$name-service.rc",
) {
    val executable = "$partition/bin/hw/$binary"
    val initScript = "$partition/etc/init/$init"
    val declaration = "vendor/etc/vintf/manifest/$name-service.xml"
}

internal val guestHals = listOf(
    HalOverlay(
        "android.hardware.sensors",
        binary = "android.hardware.sensors-service.multihal",
        init = "android.hardware.sensors@1.0-service.waydroid.rc",
    ),
    HalOverlay("android.hardware.gnss"),
    HalOverlay("android.hardware.health", init = "android.hardware.health@2.0-service.waydroid.rc"),
    HalOverlay("android.hardware.vibrator", init = "android.hardware.vibrator@1.0-service.waydroid.rc"),
    HalOverlay("android.hardware.camera.provider", partition = "system"),
)

internal object HardwareHalInstaller {
    private val LEGACY_ARTIFACTS = listOf(
        "vendor/bin/opendroid-sensors",
        "vendor/etc/vintf/manifest/opendroid-sensors.xml",
        "system/bin/opendroid-camera",
        "system/etc/init/opendroid-camera.rc",
        "vendor/etc/vintf/manifest/opendroid-camera.xml",
        "system/etc/opendroid-cameras.conf",
        "vendor/lib64/hw/gralloc.opendroid.so",
    )

    private val LEGACY_HAL_MODULES = listOf("audio.primary", "gatekeeper", "hwcomposer", "memtrack")

    fun cleanupLegacyArtifacts(rootfs: File) {
        for (rel in LEGACY_ARTIFACTS) {
            runCatching { Files.deleteIfExists(File(rootfs, rel).toPath()) }
        }
    }

    fun ensureDefaultLegacyHalBindings(rootfs: File, chmodFn: (File, Int) -> Unit) {
        for (libDirRel in listOf("vendor/lib64/hw", "vendor/lib/hw")) {
            val hwDir = File(rootfs, libDirRel)
            if (!hwDir.isDirectory) continue
            for (module in LEGACY_HAL_MODULES) {
                val src = File(hwDir, "$module.waydroid.so")
                if (!src.isFile) continue
                val dst = File(hwDir, "$module.default.so")
                dst.installIfChanged(GuestOverlayProvisioner.MODE_FILE, chmodFn, src::inputStream)
            }
        }
    }

    fun installHardwareOverlays(
        rootfs: File,
        sensors: List<HostSensorDescriptor>,
        lenses: List<CameraLensInfo>,
        openAsset: (String) -> InputStream,
        chmodFn: (File, Int) -> Unit,
    ) {
        fun install(path: String, mode: Int = GuestOverlayProvisioner.MODE_FILE) {
            val dest = rootfs.resolve(path)
            val asset = "guest/${dest.name}"
            dest.installIfChanged(mode, chmodFn) { openAsset(asset) }
        }

        for (hal in guestHals) {
            install(hal.executable, GuestOverlayProvisioner.MODE_EXEC)
            install(hal.initScript)
            install(hal.declaration)
        }
        install("vendor/lib64/hw/gralloc.sw_ext.so")
        install("vendor/bin/system_heap_probe", GuestOverlayProvisioner.MODE_EXEC)

        val sensorDir = rootfs.resolve("vendor/etc/sensors")
        sensorDir.mkdirs()
        chmodFn(sensorDir, GuestOverlayProvisioner.MODE_EXEC)
        sensorDir.resolve("hals.conf").writeConfigIfChanged(formatSensorsConfig(sensors), chmodFn)
        rootfs.resolve("system/etc/camera_profiles.conf").writeConfigIfChanged(formatCamerasConfig(lenses), chmodFn)
        rootfs.resolve("vendor/etc/vintf/manifest.xml").patchIfPresent(chmodFn) { xml ->
            xml.withoutReplacedHidlHals()
        }
    }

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
}

internal fun File.writeConfigIfChanged(content: String, chmodFn: (File, Int) -> Unit) {
    val bytes = content.encodeToByteArray()
    installIfChanged(GuestOverlayProvisioner.MODE_FILE, chmodFn) { bytes.inputStream() }
}

internal fun File.installIfChanged(mode: Int, chmodFn: (File, Int) -> Unit, openSource: () -> InputStream) {
    if (hasSameContents(openSource)) {
        chmodFn(this, mode)
        return
    }
    AtomicFiles.replace(this, chmodFn, mode) { output -> openSource().use { it.copyTo(output) } }
}

internal fun File.patchIfPresent(chmodFn: (File, Int) -> Unit, transform: (String) -> String) {
    if (!Files.isRegularFile(toPath(), NOFOLLOW_LINKS)) return
    val original = readText()
    val updated = transform(original)
    if (updated != original) {
        AtomicFiles.writeText(this, updated, chmodFn, GuestOverlayProvisioner.MODE_FILE)
    }
}

/** Compare the actual bytes, including EOF. A short asset read need not be the final chunk. */
internal fun File.hasSameContents(openSource: () -> InputStream): Boolean {
    if (!Files.isRegularFile(toPath(), NOFOLLOW_LINKS)) return false
    return try {
        openSource().use { source ->
            DataInputStream(Files.newInputStream(toPath(), NOFOLLOW_LINKS)).use { installed ->
                val expected = ByteArray(DEFAULT_BUFFER_SIZE)
                val actual = ByteArray(expected.size)
                while (true) {
                    val count = source.read(expected)
                    if (count == -1) break
                    installed.readFully(actual, 0, count)
                    if (!actual.contentEquals(expected)) return false
                }
                installed.read() == -1
            }
        }
    } catch (_: EOFException) {
        false
    } catch (_: IOException) {
        false
    }
}
