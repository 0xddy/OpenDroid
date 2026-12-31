package io.opendroid.image

import io.opendroid.engine.api.EngineErrorCode
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImageCompatibilityTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun selectionAndImportAgreeEvenIfAnInvalidListIncludesTheHostPageSize() {
        val cases = mapOf(
            emptyList<Int>() to emptySet<Int>(),
            listOf(4096) to setOf(4096),
            listOf(16384) to setOf(16384),
            listOf(16384, 4096) to setOf(4096, 16384),
            listOf(4096, 4096) to emptySet(),
            listOf(4096, 8192) to emptySet(),
            listOf(4096, 16384, 16384) to emptySet(),
        )
        for ((pages, accepted) in cases) {
            assertEquals(accepted.isNotEmpty(), pages.isValidPageSizeDeclaration())
            for (host in listOf(4096, 8192, 16384)) {
                assertEquals(host in accepted, pages.supportsPageSize(host))
                assertEquals(host in accepted, ImageCompatibility.pageSizeError(pages, host) == null)
            }
        }
    }

    private fun elf(lastAlign: Long = 16384, lastAddress: Long = 0x4000): ByteArray {
        val buffer = ByteBuffer.allocate(64 + 56 * 2).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(0, 0x464c457f)
        buffer.put(4, 2)
        buffer.put(5, 1)
        buffer.putShort(16, 3)
        buffer.putShort(18, 183)
        buffer.putLong(32, 64)
        buffer.putShort(52, 64)
        buffer.putShort(54, 56)
        buffer.putShort(56, 2)
        for (i in 0..1) {
            val base = 64 + i * 56
            buffer.putInt(base, 1)
            buffer.putLong(base + 16, if (i == 0) 0 else lastAddress)
            buffer.putLong(base + 32, buffer.capacity().toLong())
            buffer.putLong(base + 40, buffer.capacity().toLong())
            buffer.putLong(base + 48, if (i == 0) 16384 else lastAlign)
        }
        return buffer.array()
    }

    private fun guestFile(name: String) =
        File(temp.root, "rootless/rootfs/$name").apply { parentFile.mkdirs() }

    private fun verify16k() = ImageCompatibility.verifyGuestElf(temp.root, 16384)

    @Test
    fun acceptsGuestAbsoluteAndRelativeLinksIncludingFirstBootFlattenedApex() {
        guestFile("system/bin/init").writeBytes(elf())
        Files.createSymbolicLink(guestFile("system/bin/linker64").toPath(), Paths.get("/apex/com.android.runtime/bin/linker64"))
        guestFile("system/apex/com.android.runtime/bin/linker64").writeBytes(elf())
        verify16k()
        Files.createSymbolicLink(guestFile("apex/com.android.runtime").toPath(), Paths.get("../system/apex/com.android.runtime"))
        verify16k()
    }

    @Test
    fun interruptedApexPreparationOnlyDefersTheMissingRuntimeLinkerDuringPreflight() {
        val init = guestFile("system/bin/init")
        init.writeBytes(elf())
        Files.createSymbolicLink(guestFile("system/bin/linker64").toPath(), Paths.get("/apex/com.android.runtime/bin/linker64"))
        fun preflight() = ImageCompatibility.verifyGuestElf(temp.root, 16384, preflight = true)
        assertThrows(ImageException::class.java) { preflight() }
        File(temp.root, "rootless/apex.pending").mkdir()
        preflight()
        assertThrows(ImageException::class.java) { verify16k() }
        init.writeBytes(elf(4096))
        assertThrows(ImageException::class.java) { preflight() }
        init.writeBytes(elf())
        Files.createSymbolicLink(guestFile("apex/com.android.runtime").toPath(), Paths.get("com.android.runtime@300"))
        val linker = guestFile("apex/com.android.runtime@300/bin/linker64")
        linker.writeBytes(elf(4096))
        assertThrows(ImageException::class.java) { preflight() }
        linker.writeBytes(elf())
        preflight()
        verify16k()
    }

    @Test
    fun inspectsEveryLoadOfBothFilesAndLeavesGuestUntouched() {
        val init = guestFile("system/bin/init")
        val linker = guestFile("system/bin/linker64")
        ImageCompatibility.verifyGuestElf(temp.root, 4096)
        init.writeBytes(elf())
        linker.writeBytes(elf())
        verify16k()
        for (file in listOf(init, linker)) {
            for (bad in listOf(elf(4096), elf(24576), elf(lastAddress = 4096), elf().copyOf(100),
                elf().apply { this[64] = 0; this[120] = 0 }, ByteArray(64))
            ) {
                file.writeBytes(bad)
                val failure = assertThrows(ImageException::class.java) { verify16k() }
                assertEquals(EngineErrorCode.INSTANCE_INCOMPATIBLE, failure.errorCode)
                assertTrue(failure.message.contains(file.name))
                assertTrue(failure.message.contains("16 KB"))
                assertTrue(file.readBytes().contentEquals(bad))
            }
            file.writeBytes(elf())
        }
    }

    @Test
    fun rejectsMissingLinksLoopsAndHostFileTargets() {
        guestFile("system/bin/init").writeBytes(elf())
        val linker = guestFile("system/bin/linker64").toPath()
        val external = temp.newFile("outside").apply { writeBytes(elf()) }
        assertThrows(ImageException::class.java) { verify16k() }
        for (target in listOf("linker64", "../../../outside", external.absolutePath)) {
            Files.createSymbolicLink(linker, Paths.get(target))
            assertThrows(ImageException::class.java) { verify16k() }
            Files.delete(linker)
        }
    }
}
