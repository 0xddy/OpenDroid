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
    private val setup by lazy { HostSetup(temp.root, stamp, bootCount = 45) }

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
    fun pairingKeepsTheSeparateConnectServiceAndRevalidatesEvenWithoutPendingLaunch() {
        for (pending in listOf(true, false)) {
            val paired = WirelessState(
                launchPending = pending, pairingPort = 32110, connectionPort = 38442,
                connectionVerified = true,
            ).afterPairing()
            assertTrue(paired.paired)
            assertTrue(paired.autoConnect)
            assertEquals(pending, paired.launchPending)
            assertFalse(paired.connectionVerified)
            assertEquals(38442, paired.connectionPort)
            assertNull(paired.copy(connectionPort = 31111, pairingPort = 31111).afterPairing().connectionPort)
            assertNull(paired.pairingPort)
            val delayed = paired.copy(connectionPort = null, autoConnect = false, waitingForPort = true).connectionChanged(33110)
            assertFalse(delayed.waitingForPort)
            assertTrue(delayed.paired)
            val verified = delayed.copy(connectionVerified = true)
            assertTrue(verified.connectionChanged(33110).connectionVerified)
            assertFalse(verified.connectionChanged(33111).connectionVerified)
            assertFalse(verified.connectionChanged(null).connectionVerified)
            assertTrue(verified.connectionChanged(null).paired)
        }
    }

    @Test
    fun verifiedPreparationDoesNotRequestDiscoveryOrPairingOnReturn() {
        val status = HostReadiness(kernelCurrent = true, canRestore = true, limitVerified = true, unrestricted = false)
        for (paired in listOf(true, false)) {
            val ready = WirelessState(visible = true, paired = paired, readiness = status)
            assertFalse(ready.showWireless)
            assertFalse(ready.copy(readiness = null).showWireless)
            assertFalse(ready.copy(readiness = status.copy(kernelCurrent = false)).showWireless)
            assertFalse(ready.copy(readiness = status.copy(limitVerified = false, unrestricted = true)).showWireless)
            assertTrue(ready.copy(readiness = status.copy(limitVerified = false)).showWireless)
            assertTrue(ready.copy(managing = true).showWireless)
            assertTrue(ready.copy(launchPending = true).showWireless)
        }
    }

    @Test
    fun previousConnectionIsOnlyAHintForTheCurrentBoot() {
        assertEquals(35565, "45:35565".verifiedPort(45, null))
        assertNull("45:35565".verifiedPort(46, null))
        assertNull("45:35565".verifiedPort(45, 35565))
        assertNull("45:35565".verifiedPort(null, null))
        assertNull("45:99999".verifiedPort(45, null))
        assertNull("45:23".verifiedPort(45, null))
        assertNull("45:abc:35565".verifiedPort(45, null))
        assertNull(null.verifiedPort(45, null))
    }

    @Test
    fun pairingPortChangesWithoutConsumingTheOneShotConnection() {
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, loopback).use { first ->
            val old = first.localPort
            ServerSocket(0, 1, loopback).use { next ->
                assertTrue(localPairingPortBound(old))
                first.soTimeout = 100
                assertThrows(java.net.SocketTimeoutException::class.java) { first.accept().close() }
                first.close()
                assertFalse(localPairingPortBound(old))
                assertTrue(localPairingPortBound(next.localPort))
            }
        }
        assertFalse(localPairingPortBound(0))
        assertFalse(localPairingPortBound(65536))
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
        assertTrue(setup.hasVerifiedLimit())
        assertEquals("160", cap)
        assertTrue(setup.canRestore)
        cap = "128"
        assertThrows(SetupFailure::class.java) { setup.changeMonitor(true, ::run) }
        assertFalse(setup.hasVerifiedLimit())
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

    @Test
    fun launchWaitsForActivityManagerAndReusesVerifiedLimit() {
        var value = "null"
        var active = 32
        var writes = 0
        var delays = 0
        fun run(cmd: HostCommand) = when (cmd) {
            HostCommand.MONITOR -> "null"
            HostCommand.LIMIT -> value
            HostCommand.ACTIVE_LIMIT -> "    max_phantom_processes=$active\n"
            HostCommand.RAISE -> { writes++; value = "160"; "" }
            HostCommand.RESET_LIMIT -> { value = "null"; "" }
            else -> error("Unexpected $cmd")
        }.encodeToByteArray()
        setup.prepareLaunch(false, true, { if (++delays == 2) active = 160 }, ::run)
        assertEquals(2, delays)
        assertTrue(setup.canRestore)
        assertTrue(HostSetup(temp.root, stamp, bootCount = 45).hasVerifiedLimit())
        assertFalse(HostSetup(temp.root, stamp, bootCount = 46).hasVerifiedLimit())
        assertFalse(HostSetup(temp.root, stamp).hasVerifiedLimit())
        setup.prepareLaunch(false, true, { error("already active") }, ::run)
        assertEquals(1, writes)
        setup.changeMonitor(true, ::run)
        assertEquals("null", value)
        assertFalse(setup.canRestore)
        assertFalse(setup.hasVerifiedLimit())
    }

    @Test
    fun oldBackupNeedsLiveReadbackAndLowerLimitInvalidatesConfirmation() {
        val backup = File(temp.root, "original-phantom-monitor")
        backup.writeText("cap-null")
        assertFalse(setup.hasVerifiedLimit())
        fun read(limit: Int) = setup.effectiveLimit {
            assertEquals(HostCommand.ACTIVE_LIMIT, it)
            "max_phantom_processes=$limit".encodeToByteArray()
        }
        read(160)
        assertTrue(setup.hasVerifiedLimit())
        read(32)
        assertFalse(setup.hasVerifiedLimit())
        read(160)
        assertTrue(backup.delete())
        assertFalse(setup.hasVerifiedLimit())
        backup.writeText("null")
        read(160)
        assertFalse(setup.hasVerifiedLimit())
    }

    @Test
    fun launchRejectsCustomLimitMissingReadbackAndUnappliedWrites() {
        var value = "64"
        var active = "max_phantom_processes=64"
        fun run(cmd: HostCommand) = when (cmd) {
            HostCommand.MONITOR -> "true"
            HostCommand.LIMIT -> value
            HostCommand.ACTIVE_LIMIT -> active
            HostCommand.RAISE -> { value = "160"; "" }
            else -> error("Unexpected $cmd")
        }.encodeToByteArray()
        fun blocked() = assertThrows(SetupFailure::class.java) {
            setup.prepareLaunch(false, true, {}, ::run)
        }
        blocked()
        assertEquals("64", value)
        active = "unavailable"
        value = "null"
        blocked()
        assertFalse(setup.canRestore)
        assertEquals("null", value)
        active = "max_phantom_processes=32"
        blocked()
        assertTrue(setup.canRestore)
        assertEquals("160", value)
        assertFalse(setup.hasVerifiedLimit())
    }

    @Test
    fun launchImportsOnlyOnceAndSkipsLimitWhenMonitoringIsOff() {
        val config = compress("header\nCONFIG_ARM64=y\n")
        setup.prepareLaunch(true, true) { cmd ->
            when (cmd) {
                HostCommand.KERNEL -> stamp.encodeToByteArray()
                HostCommand.POLICY -> "33".encodeToByteArray()
                HostCommand.CONFIG -> config
                HostCommand.MONITOR -> "false".encodeToByteArray()
                else -> error("Unexpected $cmd")
            }
        }
        assertTrue(setup.isCurrent())
        setup.prepareLaunch(true, false) { error("Unexpected $it") }
        assertFalse(setup.canRestore)
    }
}
