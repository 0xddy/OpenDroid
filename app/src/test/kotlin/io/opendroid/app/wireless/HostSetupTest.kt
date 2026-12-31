package io.opendroid.app.wireless

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HostSetupTest {
    @get:Rule val temp = TemporaryFolder()
    private val stamp = "6.6.66-android15\n#1 SMP PREEMPT\n"
    private val setup by lazy { HostSetup(temp.root, stamp) }

    private fun compress(text: String): ByteArray = ByteArrayOutputStream().apply {
        GZIPOutputStream(this).use { it.write(text.encodeToByteArray()) }
    }.toByteArray()

    @Test
    fun onlyLocalUnprivilegedPortNumbers() {
        assertEquals(35565, "35565".toLocalAdbPortOrNull())
        assertEquals(65535, "65535".toLocalAdbPortOrNull())
        for (text in listOf("", "22", "0000", "+9999", "65536", "127.0.0.1:5555", "1234\n")) {
            assertNull(text.toLocalAdbPortOrNull())
        }
    }

    @Test
    fun rejectsStaleLocalServiceAfterPortChanges() {
        val old = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = old.localPort
        old.use {
            assertTrue(localAdbAvailable(port))
            it.accept().use { client -> assertEquals(-1, client.getInputStream().read()) }
        }
        assertFalse(localAdbAvailable(port))
    }

    @Test
    fun neverPublishInvalidOrStaleKernelData() {
        val valid = compress("# test\nCONFIG_ARM64=y\n")
        val inputs = mutableMapOf(
            HostCommand.KERNEL to stamp.encodeToByteArray(),
            HostCommand.POLICY to "33".encodeToByteArray(),
            HostCommand.CONFIG to valid,
        )
        setup.importKernel(inputs::getValue)
        assertTrue(setup.isCurrent())
        assertFalse(HostSetup(temp.root, "new kernel").isCurrent())
        for ((command, bad) in listOf(
            HostCommand.KERNEL to "other".encodeToByteArray(),
            HostCommand.POLICY to "0".encodeToByteArray(),
            HostCommand.POLICY to "33\nerror".encodeToByteArray(),
            HostCommand.CONFIG to compress("# test\nCONFIG_X86=y\n"),
            HostCommand.CONFIG to valid.copyOf(valid.size - 2),
            HostCommand.CONFIG to compress("\nCONFIG_ARM64=y\n" + "A".repeat(4194304)),
        )) {
            val old = inputs.put(command, bad)!!
            assertThrows(SetupFailure::class.java) { setup.importKernel(inputs::getValue) }
            inputs[command] = old
            assertTrue(setup.isCurrent())
            assertArrayEquals(valid, File(temp.root, "kernel-info/config.gz").readBytes())
        }
    }

    @Test
    fun repeatedDisableAndRestoreRespectOriginal() {
        for (initial in listOf("true", "1", "null", "false", "0")) {
            var value = initial
            val commands = mutableListOf<HostCommand>()
            fun run(command: HostCommand): ByteArray {
                if (command == HostCommand.MONITOR) return value.encodeToByteArray()
                commands += command
                value = when (command) {
                    HostCommand.ENABLE -> "true"
                    HostCommand.ONE -> "1"
                    HostCommand.REMOVE -> "null"
                    HostCommand.DISABLE -> "false"
                    else -> error("Unexpected command")
                }
                return byteArrayOf()
            }
            repeat(2) { setup.changeMonitor(false, ::run) }
            val changed = initial !in setOf("false", "0")
            assertEquals(changed, setup.canRestore)
            if (changed) setup.changeMonitor(true, ::run)
            assertEquals(initial, value)
            assertEquals(if (changed) 2 else 0, commands.size)
            assertFalse(setup.canRestore)
        }
    }

    @Test
    fun limitedOverrideRestoresOnlyOurOwnValue() {
        var cap = "null"
        fun run(cmd: HostCommand): ByteArray {
            when (cmd) {
                HostCommand.LIMIT -> return cap.encodeToByteArray()
                HostCommand.ACTIVE_LIMIT -> return "max_phantom_processes=${cap.toIntOrNull() ?: 32}".encodeToByteArray()
                HostCommand.RAISE -> cap = "160"
                HostCommand.RESET_LIMIT -> cap = "null"
                else -> error("Unexpected monitor operation")
            }
            return byteArrayOf()
        }
        assertTrue(setup.changeLimit(false, ::run).contains("系统已确认"))
        assertEquals("160", cap)
        assertTrue(setup.canRestore)
        cap = "128"
        assertThrows(SetupFailure::class.java) { setup.changeMonitor(true, ::run) }
        assertEquals("128", cap)
        cap = "160"
        setup.changeMonitor(true, ::run)
        assertEquals("null", cap)
        assertFalse(setup.canRestore)
        cap = "256"
        assertThrows(SetupFailure::class.java) { setup.changeLimit(false, ::run) }
        assertEquals("256", cap)
        assertFalse(setup.canRestore)
    }

    @Test
    fun clearBackupOnlyAfterVerifyingRefusedWrite() {
        for (throws in listOf(false, true)) {
            assertThrows(SetupFailure::class.java) {
                setup.changeMonitor(false) { cmd ->
                    if (cmd == HostCommand.MONITOR) "null".encodeToByteArray()
                    else if (throws) throw SetupFailure("denied") else byteArrayOf()
                }
            }
            assertFalse(setup.canRestore)
        }
    }

    @Test
    fun preserveBackupOnDisconnectOrExternalChange() {
        var current = "null"
        fun denied(cmd: HostCommand): ByteArray = when (cmd) {
            HostCommand.MONITOR -> current.encodeToByteArray()
            HostCommand.DISABLE -> {
                current = "unknown"
                throw SetupFailure("disconnected")
            }
            else -> error("Unexpected write")
        }
        assertThrows(SetupFailure::class.java) { setup.changeMonitor(false, ::denied) }
        assertTrue(setup.canRestore)
        current = "true"
        assertThrows(SetupFailure::class.java) { setup.changeMonitor(true, ::denied) }
        assertTrue(setup.canRestore)
        assertEquals("null", File(temp.root, "original-phantom-monitor").readText())
    }
}
