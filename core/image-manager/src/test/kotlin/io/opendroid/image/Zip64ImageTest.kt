package io.opendroid.image

import io.opendroid.engine.api.EngineErrorCode
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Zip64ImageTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun streamsAndAuthenticatesBytesBeyondTheUnsigned32BitBoundary() = runBlocking {
        // Generate one real ZIP64 entry with a nonzero tail beyond 4 GiB. Only a 1 MiB
        // buffer is resident. The small compressed input expands into a temporary file.
        val archive = temp.newFile("large.vrom")
        val tail = "ZIP64".toByteArray()
        val size = (1L shl 32) + tail.size
        val hash = MessageDigest.getInstance("SHA-256")
        ZipOutputStream(archive.outputStream().buffered()).use { out ->
            out.setLevel(Deflater.BEST_SPEED)
            out.putNextEntry(ZipEntry("system.img"))
            val block = ByteArray(1024 * 1024)
            repeat(4096) {
                hash.update(block)
                out.write(block)
            }
            hash.update(tail)
            out.write(tail)
            out.closeEntry()
            val sha = hash.digest().joinToString("") { "%02x".format(it) }
            out.putNextEntry(ZipEntry("manifest.json"))
            out.write(
                """{"kind":"waydroid","displayName":"ZIP64","androidVersion":"17","apiLevel":37,
                  "pageSizes":[4096,16384],"supportedAbis":["arm64-v8a"],"sha256":{"system.img":"$sha"}}""".toByteArray(),
            )
        }
        val required = 2L * size + 256L * 1024 * 1024
        val env = HostImageEnvironment(setOf("arm64-v8a"), 16384, required)
        val manager = DefaultImageManager()
        val low = manager.inspect(archive, env.copy(freeStorageBytes = required - 1)) as ImageCheckResult.Invalid
        assertEquals(EngineErrorCode.NO_SPACE, low.errorCode)
        val target = File(temp.root, "new")
        var progress = 0f
        val inspection = manager.unpackToInstance(archive, target, env, onProgress = {
            assertTrue(it.fraction in progress..1f)
            progress = it.fraction
        }).getOrThrow()
        assertEquals(1f, progress, 0f)
        assertEquals(size, inspection.estimatedUnpackBytes)
        assertEquals(required, inspection.requiredFreeBytes)
        RandomAccessFile(File(target, "system.img"), "r").use { image ->
            assertEquals(size, image.length())
            image.seek(1L shl 32)
            assertEquals("ZIP64", image.readLine())
        }
    }
}
