package io.opendroid.image

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInRomCatalogTest {

    @Test
    fun catalogIncludesColorOsAndAndroid13Presets() {
        val colorOs = BuiltInRomCatalog.findById(BuiltInRomCatalog.ID_COLOROS_13)
        assertNotNull(colorOs)
        assertEquals("ColorOS 13", colorOs!!.title)
        assertEquals("oppo_find_x8", colorOs.defaultPresetId)
        assertTrue(colorOs.allowLocalVanillaReuse)

        val gapps = BuiltInRomCatalog.findById(BuiltInRomCatalog.ID_ANDROID13_GAPPS)
        assertNotNull(gapps)
        assertTrue(gapps!!.includesGoogleServices)

        val vanilla = BuiltInRomCatalog.findById(BuiltInRomCatalog.ID_ANDROID13_VANILLA)
        assertNotNull(vanilla)
        assertTrue(!vanilla!!.includesGoogleServices)

        val gappsPkg = BuiltInRomCatalog.findById(BuiltInRomCatalog.ID_BUILTIN_GAPPS)
        assertNotNull(gappsPkg)
        assertEquals("MindTheGapps 13", gappsPkg!!.title)
        assertTrue(gappsPkg.downloadUrl.contains("MindTheGapps/13.0.0-arm64"))
    }

    @Test
    fun romDownloaderStreamsVerifiesSha256AndRejectsCorruptDownload() = runTest {
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        val expectedSha = MessageDigest.getInstance("SHA-256")
            .digest(payload)
            .joinToString("") { "%02x".format(it) }

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rom.vrom") { exchange ->
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.start()

        val tempDir = createTempDir("opendroid-rom-dl")
        try {
            val port = server.address.port
            val goodSpec = BuiltInRomSpec(
                id = "test_rom",
                title = "ColorOS 13 Test",
                subtitle = "Test",
                badge = "OPPO",
                androidVersion = "13",
                defaultInstanceName = "ColorOS 13",
                defaultPresetId = "oppo_find_x8",
                includesGoogleServices = false,
                fileName = "test-coloros.vrom",
                downloadUrl = "http://127.0.0.1:$port/rom.vrom",
                expectedBytes = payload.size.toLong(),
                expectedSha256 = expectedSha,
            )

            val downloader = RomDownloader()
            var lastFraction = 0f
            val okResult = downloader.download(goodSpec, tempDir) { p ->
                lastFraction = p.fraction
            }
            assertTrue("Download should succeed: ${okResult.exceptionOrNull()}", okResult.isSuccess)
            val downloaded = okResult.getOrThrow()
            assertEquals(payload.size.toLong(), downloaded.length())
            assertEquals(1f, lastFraction, 0.01f)

            val badDir = File(tempDir, "bad")
            val badSpec = goodSpec.copy(
                fileName = "bad.vrom",
                expectedSha256 = "0".repeat(64),
            )
            val failResult = downloader.download(badSpec, badDir)
            assertTrue("Corrupt SHA-256 must fail", failResult.isFailure)
            assertNull(badDir.listFiles()?.firstOrNull { it.name == "bad.vrom" })
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }
}
