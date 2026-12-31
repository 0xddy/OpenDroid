package io.opendroid.image

import io.opendroid.engine.api.EngineErrorCode
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultImageManagerTest {

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun archiveDigestIncludesTheFinalPartialBuffer() = runTest {
        val archive = Files.createTempFile("digest", ".vrom").toFile()
        try {
            val contents = ByteArray(1_000_000) { it.toByte() }
            archive.writeBytes(contents)
            assertEquals(sha256(contents), archive.sha256Hex())
        } finally {
            archive.delete()
        }
    }

    private fun buildVrom(
        file: File,
        manifestJson: String,
        systemBytes: ByteArray = "fake-system-img".toByteArray(),
        vendorBytes: ByteArray? = "fake-vendor-img".toByteArray(),
    ) {
        ZipOutputStream(file.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifestJson.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("system.img"))
            zos.write(systemBytes)
            zos.closeEntry()

            if (vendorBytes != null) {
                zos.putNextEntry(ZipEntry("vendor.img"))
                zos.write(vendorBytes)
                zos.closeEntry()
            }
        }
    }

    @Test
    fun checksVersionPairsPageDeclarationsAndLegacyDefaults() = runTest {
        val dir = Files.createTempDirectory("opendroid-pages").toFile()
        try {
            val manager = DefaultImageManager()
            val image = File(dir, "test.vrom")
            val sys = "sys".toByteArray()
            val host = HostImageEnvironment(setOf("arm64-v8a"), 4096, Long.MAX_VALUE)
            fun build(api: Int, pages: String = "") {
                buildVrom(
                    image,
                    """{"kind":"waydroid","displayName":"Test","androidVersion":"${api - 20}","apiLevel":$api,
                    "supportedAbis":["arm64-v8a"],"sha256":{"system.img":"${sha256(sys)}"}$pages}""",
                    sys,
                    null,
                )
            }
            build(33)
            val builtin = BuiltInRomCatalog.preferredRom(4096)!!
            assertTrue(builtin.matchesRom(image))
            assertFalse(builtin.copy(androidVersion = "16").matchesRom(image))
            assertFalse(builtin.copy(pageSizes = listOf(4096, 16384)).matchesRom(image))
            val legacy = (manager.inspect(image, host) as ImageCheckResult.Valid).inspection
            assertEquals(listOf(4096), legacy.manifest.pageSizes)
            val rejected = manager.inspect(image, host.copy(pageSizeBytes = 16384)) as ImageCheckResult.Invalid
            assertTrue(rejected.reason.contains("16 KB"))
            for (api in 32..38) {
                build(api, ""","pageSizes":[4096,16384]""")
                for (pageSize in listOf(4096, 8192, 16384)) {
                    val result = manager.inspect(image, host.copy(pageSizeBytes = pageSize))
                    assertEquals(api in 33..37 && pageSize != 8192, result is ImageCheckResult.Valid)
                }
            }
            for (invalid in listOf("[]", "[8192]", "[4096,4096]", "[4096,65536]", "null", "4096")) {
                build(36, ""","pageSizes":$invalid""")
                assertTrue(manager.inspect(image, host) is ImageCheckResult.Invalid)
            }
            build(36, ""","pageSizes":[16384]""")
            assertTrue(manager.inspect(image, host) is ImageCheckResult.Invalid)
            assertTrue(manager.inspect(image, host.copy(pageSizeBytes = 16384)) is ImageCheckResult.Valid)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptPayloadNeverCommitsOrDeletesSource() = runTest {
        val dir = Files.createTempDirectory("opendroid-sha").toFile()
        try {
            val image = File(dir, "bad.vrom")
            buildVrom(
                image,
                """{"kind":"waydroid","displayName":"Test","androidVersion":"16","apiLevel":36,
                "supportedAbis":["arm64-v8a"],"pageSizes":[4096,16384],"sha256":{"system.img":"${"0".repeat(64)}"}}""",
                vendorBytes = null,
            )
            val result = DefaultImageManager().unpackToInstance(
                image, File(dir, "instance"), HostImageEnvironment(setOf("arm64-v8a"), 16384, Long.MAX_VALUE),
            )
            assertEquals(EngineErrorCode.IMAGE_INVALID, (result.exceptionOrNull() as ImageException).errorCode)
            assertEquals(listOf(image), dir.listFiles()!!.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsMissingSha256AndWrongAndroidVersionAndLowSpace() = runTest {
        val dir = Files.createTempDirectory("opendroid-img-test").toFile()
        try {
            val manager = DefaultImageManager()
            val goodEnv = HostImageEnvironment(setOf("arm64-v8a"), 4096, 4L * 1024 * 1024 * 1024)
            val sys = "sys-bytes".toByteArray()
            val ven = "ven-bytes".toByteArray()

            // Missing sha256 for system.img
            val noSha = File(dir, "no-sha.vrom")
            buildVrom(
                noSha,
                """{"kind":"waydroid","displayName":"OD13","androidVersion":"13","apiLevel":33,"supportedAbis":["arm64-v8a"],"sha256":{}}""",
                sys,
                ven,
            )
            val r1 = manager.inspect(noSha, goodEnv)
            assertTrue(r1 is ImageCheckResult.Invalid)
            assertEquals(EngineErrorCode.IMAGE_INVALID, (r1 as ImageCheckResult.Invalid).errorCode)

            // Mismatched Android release and API level
            val wrongApi = File(dir, "wrong-api.vrom")
            buildVrom(
                wrongApi,
                """{"kind":"waydroid","displayName":"OD14","androidVersion":"14","apiLevel":33,"supportedAbis":["arm64-v8a"],"sha256":{"system.img":"${sha256(sys)}","vendor.img":"${sha256(ven)}"}}""",
                sys,
                ven,
            )
            val r2 = manager.inspect(wrongApi, goodEnv)
            assertTrue(r2 is ImageCheckResult.Invalid)
            assertEquals(EngineErrorCode.IMAGE_INVALID, (r2 as ImageCheckResult.Invalid).errorCode)

            // Valid archive + low free space -> NO_SPACE
            val valid = File(dir, "valid.vrom")
            buildVrom(
                valid,
                """{"kind":"waydroid","displayName":"OD13","androidVersion":"13","apiLevel":33,"supportedAbis":["arm64-v8a"],"sha256":{"system.img":"${sha256(sys)}","vendor.img":"${sha256(ven)}"}}""",
                sys,
                ven,
            )
            val lowSpace = manager.inspect(valid, HostImageEnvironment(setOf("arm64-v8a"), 4096, 64L * 1024 * 1024))
            assertTrue(lowSpace is ImageCheckResult.Invalid)
            assertEquals(EngineErrorCode.NO_SPACE, (lowSpace as ImageCheckResult.Invalid).errorCode)

            // Valid archive + good env -> unpacks atomically and runs beforeCommit before directory rename
            val target = File(dir, "inst-1")
            val unpack = manager.unpackToInstance(
                vromFile = valid,
                instanceDir = target,
                env = goodEnv,
                beforeCommit = { stagingDir, _ ->
                    File(stagingDir, "committed-atomically.txt").writeText("yes")
                },
            )
            assertTrue(unpack.isSuccess)
            assertTrue(File(target, "system.img").isFile)
            assertTrue(File(target, "committed-atomically.txt").isFile)
            assertFalse(File(dir, ".inst-1.staging").exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
