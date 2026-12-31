package io.opendroid.image

import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInRomCatalogTest {

    @Test
    fun catalogIncludesColorOsAndroid13GappsCoreAndAuroraStore() {
        val colorOs = BuiltInRomCatalog.findById(BuiltInRomCatalog.ID_COLOROS_13)
        assertNotNull(colorOs)
        assertEquals("ColorOS 13", colorOs!!.title)
        assertEquals("oppo_find_x8", colorOs.defaultPresetId)
        assertTrue(colorOs.allowLocalVanillaReuse)

        val gappsCore = BuiltInRomCatalog.findById(BuiltInRomCatalog.ID_GAPPS_CORE)
        assertNotNull(gappsCore)
        assertTrue(gappsCore!!.coreGappsRangeTrim)
        assertTrue(gappsCore.downloadUrl.contains("MindTheGapps/13.0.0-arm64"))

        val gappsFull = BuiltInRomCatalog.findById(BuiltInRomCatalog.ID_GAPPS_FULL)
        assertNotNull(gappsFull)
        assertFalse(gappsFull!!.coreGappsRangeTrim)

        val aurora = BuiltInRomCatalog.findById(BuiltInRomCatalog.ID_APP_AURORA_STORE)
        assertNotNull(aurora)
        assertTrue(aurora!!.fileName.endsWith(".apk"))
    }

    @Test
    fun selectsOnlyMatchingRomAndGoogleServicesVersions() {
        assertEquals(BuiltInRomCatalog.ID_COLOROS_13, BuiltInRomCatalog.preferredRom(4096)?.id)
        assertNull(BuiltInRomCatalog.preferredRom(16384))
        assertNull(BuiltInRomCatalog.coreGappsFor(34))
        assertNull(BuiltInRomCatalog.coreGappsFor(37))
        val tmp = Files.createTempDirectory("opendroid-version").toFile()
        try {
            val cached = File(tmp, BuiltInRomCatalog.builtInGappsCore.fileName)
            for (api in listOf(33, 35, 36)) {
                val spec = BuiltInRomCatalog.coreGappsFor(api)!!
                assertTrue(spec.downloadUrl.contains("MindTheGapps/${api - 20}.0.0-arm64/"))
                assertTrue(spec.coreGappsRangeTrim)
                // Even an old 13 cache name must defer to the actual package.
                ZipOutputStream(cached.outputStream()).use { zip ->
                    zip.putNextEntry(ZipEntry("build.prop"))
                    zip.write("arch=arm64\nversion=$api\nversion_nice=${api - 20}.0.0\n".toByteArray())
                }
                assertEquals(api, GappsVersion.apiLevel(cached))
            }
            for (props in listOf("arch=x86_64\nversion=33", "arch=arm64\nversion=36\nversion_nice=15.0.0")) {
                ZipOutputStream(cached.outputStream()).use { zip ->
                    zip.putNextEntry(ZipEntry("build.prop"))
                    zip.write(props.toByteArray())
                }
                assertNull(GappsVersion.apiLevel(cached))
            }
            ZipOutputStream(cached.outputStream()).use { it.putNextEntry(ZipEntry("system/product/legacy.apk")) }
            assertEquals(33, GappsVersion.apiLevel(cached))
            assertNull(GappsVersion.apiLevel(cached.copyTo(File(tmp, "unknown.zip"))))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun romDownloaderRangeTrimsOnlyCorePlayStoreEntriesFromRemoteZip() = runTest {
        val expectedPhonesky = "play-store-apk-data".repeat(1000).toByteArray()
        val expectedGmsCore = "gms-core-apk-data".repeat(2000).toByteArray()
        fun mockPackage(api: Int) = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                fun put(name: String, content: ByteArray) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content)
                    zos.closeEntry()
                }
                put("build.prop", "arch=arm64\nversion=$api\nversion_nice=${api - 20}.0.0\n".toByteArray())
                put("system/product/priv-app/Phonesky/Phonesky.apk", expectedPhonesky)
                put("system/product/priv-app/GmsCore/GmsCore.apk", expectedGmsCore)
                put("system/system_ext/priv-app/GoogleServicesFramework/GoogleServicesFramework.apk", "gsf-data".toByteArray())
                put("system/product/etc/permissions/privapp-permissions-google-product.xml", "<permissions/>".toByteArray())
                put("system/product/priv-app/VelvetTitan/VelvetTitan.apk", ByteArray(256 * 1024) { 0x42 })
                put("system/product/app/talkback/talkback.apk", ByteArray(64 * 1024) { 0x55 })
                put("system/system_ext/priv-app/SetupWizard/SetupWizard.apk", "skip-me".toByteArray())
            }
        }.toByteArray()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val archives = listOf(33, 35, 36).associateWith { mockPackage(it) }
        server.createContext("/mindthegapps.zip") { exchange ->
            val zipBytes = archives.getValue(exchange.requestURI.query.toInt())
            if (exchange.requestMethod == "HEAD") {
                exchange.responseHeaders.add("Accept-Ranges", "bytes")
                exchange.responseHeaders.add("Content-Length", zipBytes.size.toString())
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
                return@createContext
            }
            val rangeHeader = exchange.requestHeaders.getFirst("Range")
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                val (sStr, eStr) = rangeHeader.removePrefix("bytes=").split("-")
                val start = sStr.toInt()
                val end = eStr.toInt().coerceAtMost(zipBytes.size - 1)
                val slice = zipBytes.copyOfRange(start, end + 1)
                exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${zipBytes.size}")
                exchange.sendResponseHeaders(206, slice.size.toLong())
                exchange.responseBody.use { it.write(slice) }
            } else {
                exchange.sendResponseHeaders(200, zipBytes.size.toLong())
                exchange.responseBody.use { it.write(zipBytes) }
            }
        }
        server.start()

        val tempDir = Files.createTempDirectory("opendroid-gapps-core").toFile()
        try {
            val port = server.address.port
            fun localSpec(api: Int) = BuiltInRomCatalog.coreGappsFor(api)!!.copy(
                downloadUrl = "http://127.0.0.1:$port/mindthegapps.zip?$api",
                fallbackUrls = emptyList(),
                expectedBytes = 64 * 1024L,
            )
            for (api in listOf(35, 36)) {
                val trimmed = RomDownloader().download(localSpec(api), tempDir).getOrThrow()
                assertEquals(api, GappsVersion.apiLevel(trimmed))
                ZipFile(trimmed).use { zip ->
                    assertNotNull(zip.getEntry("system/product/priv-app/GmsCore/GmsCore.apk"))
                    assertNull(zip.getEntry("system/product/priv-app/VelvetTitan/VelvetTitan.apk"))
                }
            }
            val spec = localSpec(33)
            val result = RomDownloader().download(spec, tempDir)
            assertTrue("Core Range download must succeed: ${result.exceptionOrNull()}", result.isSuccess)
            val wrong = spec.copy(fileName = "wrong-version.zip", androidVersion = "16")
            assertTrue(RomDownloader().download(wrong, tempDir).isFailure)
            assertFalse(File(tempDir, wrong.fileName).exists())
            val outZip = result.getOrThrow()
            assertEquals(33, GappsVersion.apiLevel(outZip))
            ZipFile(outZip).use { zf ->
                val phoneskyEntry = zf.getEntry("system/product/priv-app/Phonesky/Phonesky.apk")
                val gmsEntry = zf.getEntry("system/product/priv-app/GmsCore/GmsCore.apk")
                assertNotNull(phoneskyEntry)
                assertNotNull(gmsEntry)
                assertEquals(
                    String(expectedPhonesky),
                    zf.getInputStream(phoneskyEntry).use { String(it.readBytes()) },
                )
                assertEquals(
                    String(expectedGmsCore),
                    zf.getInputStream(gmsEntry).use { String(it.readBytes()) },
                )
                assertNotNull(zf.getEntry("system/system_ext/priv-app/GoogleServicesFramework/GoogleServicesFramework.apk"))
                assertNotNull(zf.getEntry("system/product/etc/permissions/privapp-permissions-google-product.xml"))
                assertNull("VelvetTitan bloat must be excluded", zf.getEntry("system/product/priv-app/VelvetTitan/VelvetTitan.apk"))
                assertNull("TalkBack bloat must be excluded", zf.getEntry("system/product/app/talkback/talkback.apk"))
                assertNull("SetupWizard must be excluded", zf.getEntry("system/system_ext/priv-app/SetupWizard/SetupWizard.apk"))
            }
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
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

        val tempDir = Files.createTempDirectory("opendroid-rom-dl").toFile()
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
