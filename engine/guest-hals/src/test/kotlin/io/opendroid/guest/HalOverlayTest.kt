package io.opendroid.guest

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HalOverlayTest {
    @get:Rule val folder = TemporaryFolder()

    private val instance get() = folder.root
    private val rootfs get() = instance.resolve("rootless/rootfs").apply { mkdirs() }

    private fun provisioner(asset: (String) -> ByteArray = { it.encodeToByteArray() }) =
        GuestOverlayProvisioner(
            openAsset = { asset(it).inputStream() },
            chmodFn = { _, _ -> },
            symlinkFn = { _, _ -> },
        )

    private fun GuestOverlayProvisioner.stage(api: Int = 36) =
        apply(instance, containerRootEnabled = false, hostLenses = emptyList(), apiLevel = api)

    @Test
    fun repeatedBootKeepsUnchangedFilesAndRepairsEqualSizeDifferences() {
        val audio = rootfs.resolve("vendor/lib64/hw/audio.primary.waydroid.so")
        audio.parentFile.mkdirs()
        audio.writeText("real")
        val fallback = audio.resolveSibling("audio.primary.default.so")
        fallback.writeText("stub")
        val installer = provisioner()
        installer.stage()
        assertEquals("real", fallback.readText())
        val watched = rootfs.walkTopDown().filter(File::isFile).toList()
        assertTrue(watched.size >= 20)
        val stamp = 1_600_000_000_000L
        watched.forEach { assertTrue(it.setLastModified(stamp)) }
        installer.stage()
        watched.forEach { assertEquals(it.name, stamp, it.lastModified()) }

        val service = rootfs.resolve("vendor/bin/hw/android.hardware.gnss-service")
        val expected = service.readText()
        service.writeText("x".repeat(expected.length))
        installer.stage()
        assertEquals(expected, service.readText())
    }

    @Test
    fun comparesFullStreamsWithShortReadsAndRejectsSymlinks() {
        val bytes = ByteArray(18000) { it.toByte() }
        val file = rootfs.resolve("test")
        file.writeBytes(bytes)
        assertTrue(file.hasSameContents {
            object : ByteArrayInputStream(bytes) {
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(7, len))
            }
        })
        assertFalse(file.hasSameContents { bytes.copyOf(bytes.size - 1).inputStream() })
        assertFalse(file.hasSameContents { bytes.copyOf(bytes.size + 1).inputStream() })
        val link = rootfs.resolve("link")
        Files.createSymbolicLink(link.toPath(), file.toPath())
        assertFalse(link.hasSameContents { bytes.inputStream() })
    }

    @Test
    fun failedAssetReadPreservesPreviousVersionAndCleansUpStaging() {
        val previous = rootfs.resolve("vendor/bin/hw/android.hardware.gnss-service")
        previous.parentFile.mkdirs()
        previous.writeText("last working build")
        val installer = provisioner { name ->
            if (name.endsWith("gnss-service")) throw IOException("missing asset")
            name.encodeToByteArray()
        }
        assertThrows(IOException::class.java) { installer.stage() }
        assertEquals("last working build", previous.readText())
        assertFalse(rootfs.walkTopDown().any { it.name.endsWith(".tmp") })
    }

    @Test
    fun legacyFixesDoNotRewriteNewerImagesOrUnrelatedInitServices() {
        val rc = rootfs.resolve("system/etc/init/mdnsd.rc")
        val original = "service mdnsd /system/bin/mdnsd\n    disabled\n"
        rc.parentFile.mkdirs()
        rc.writeText(original)
        val matrix = rootfs.resolve("system/etc/vintf/compatibility_matrix.7.xml")
        val initial = "<compatibility-matrix></compatibility-matrix>"
        matrix.parentFile.mkdirs()
        matrix.writeText(initial)
        val installer = provisioner()
        for (api in 34..37) {
            installer.stage(api)
            assertEquals(original, rc.readText())
            assertEquals(initial, matrix.readText())
        }
        val custom = "# service mdnsd /system/bin/mdnsd\nservice vendor.mdns /system/bin/mdnsd-v2"
        rc.writeText(custom)
        installer.stage(33)
        assertEquals(custom, rc.readText())
        assertTrue(matrix.readText().contains("6.1.0"))

        val before = "import /vendor/etc/init/network.rc\n"
        val after = "on boot\n    start vendor.mdns\n$custom"
        rc.writeText(before + original + after)
        installer.stage(33)
        val patched = rc.readText()
        assertTrue(patched.startsWith(before + "service mdnsd /system/bin/true\n"))
        assertTrue(patched.endsWith(after))
        installer.stage(33)
        assertEquals(patched, rc.readText())
    }

    @Test
    fun onlyExactReplacedHidlNamesAreRemovedAndOnlyTheMatrixHalTagChanges() {
        val name = "<name>android.hardware.gnss</name>"
        val keep = "<!-- <hal>$name</hal> --><hal format='aidl'>$name</hal>" +
            "<hal format='native'>$name</hal><hal><!-- $name --><name>other</name></hal>"
        val manifest = keep + "<hal format = 'hidl'>$name</hal><hal>$name</hal>"
        assertEquals(keep, manifest.withoutReplacedHidlHals())
        assertEquals(keep, keep.withoutReplacedHidlHals())

        val body = "<name>android.hardware.drm</name><version optional='false'>1</version></hal>"
        val matrix = "<hal optional='false' format='hidl'>$body"
        val expected = "<hal optional='true' format='hidl'>$body"
        assertEquals(expected, matrix.withOptionalLegacyHidlHals())
        assertEquals(expected, expected.withOptionalLegacyHidlHals())
    }
}
