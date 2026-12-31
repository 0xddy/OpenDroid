package io.opendroid.guest

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LineageServicesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val provisioner = GuestOverlayProvisioner(openAsset = { error("unexpected overlay install") })

    @Test
    fun unknownFrameworkDoesNotReplaceForeignFilesOrFollowLinks() {
        val root = tmp.newFolder("rootfs")
        val framework = root.resolve("system/framework/org.lineageos.platform-res.apk")
        framework.parentFile.mkdirs()
        framework.writeBytes(ByteArray(317706))
        val target = root.resolve("system/product/overlay/OpenDroidServices.apk")
        target.parentFile.mkdirs()
        target.writeText("foreign")
        for (api in listOf(33, 36)) {
            provisioner.configureLineageServices(root, api)
            assertEquals("foreign", target.readText())
        }
        val original = tmp.newFile("original")
        Files.move(target.toPath(), original.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        Files.createSymbolicLink(target.toPath(), original.toPath())
        provisioner.configureLineageServices(root, 36)
        assertTrue(Files.isSymbolicLink(target.toPath()))
        assertEquals("foreign", original.readText())
    }

    @Test
    fun incompatibleRomOnlyRemovesOurUnchangedOverlay() {
        val root = tmp.newFolder("rootfs")
        val marker = tmp.newFile("lineage-services.sha256")
        val target = root.resolve("system/product/overlay/OpenDroidServices.apk")
        target.parentFile.mkdirs()
        marker.writeText("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
        target.writeText("replaced")
        provisioner.configureLineageServices(root, 36)
        assertTrue(target.exists())
        target.writeText("")
        provisioner.configureLineageServices(root, 36)
        assertFalse(target.exists())
        assertFalse(marker.exists())
    }
}
