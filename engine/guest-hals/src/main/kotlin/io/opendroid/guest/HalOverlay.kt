package io.opendroid.guest

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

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
                    // Both unused tails are equal from the previous successful comparison.
                    if (!actual.contentEquals(expected)) return false
                }
                installed.read() == -1
            }
        }
    } catch (_: EOFException) {
        false
    } catch (_: IOException) {
        false // Try a fresh atomic install. A source failure there must propagate.
    }
}
