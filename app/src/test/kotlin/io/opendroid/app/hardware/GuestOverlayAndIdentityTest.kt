package io.opendroid.app.hardware

import io.opendroid.engine.api.CameraLensFacing
import io.opendroid.engine.api.CameraLensInfo
import io.opendroid.engine.api.EngineExecResult
import io.opendroid.engine.api.HostSensorDescriptor
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import io.opendroid.instance.DeviceEnvironmentProfile
import io.opendroid.instance.DeviceProfileMode
import io.opendroid.instance.DeviceProfilePresets
import io.opendroid.instance.InstanceCommand
import io.opendroid.instance.InstanceController
import io.opendroid.instance.InstanceState
import io.opendroid.instance.InstanceStatus
import io.opendroid.instance.OperationReceipt
import io.opendroid.instance.ResolvedDeviceEnvironment
import io.opendroid.permission.PermissionPolicyManager
import io.opendroid.permission.RootGrantRecord
import io.opendroid.permission.RootGrantScope
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestOverlayAndIdentityTest {

    @Test
    fun overlayStagesNeutralHalsCleansLegacyFilesStripsHidlAndSanitizesBuildPropsLosslessly() {
        val instanceDir = Files.createTempDirectory("od-overlay-test").toFile()
        try {
            val rootfs = File(instanceDir, "rootless/rootfs").apply { mkdirs() }
            val vintfXml = File(rootfs, "vendor/etc/vintf/manifest.xml").apply {
                parentFile?.mkdirs()
                writeText(
                    """
                    <manifest version="5.0" type="device">
                        <hal format="hidl">
                            <name>android.hardware.audio</name>
                            <version>4.0</version>
                        </hal>
                        <hal format="hidl">
                            <name>android.hardware.camera.provider</name>
                            <version>2.7</version>
                        </hal>
                        <hal format="hidl">
                            <name>android.hardware.sensors</name>
                            <version>1.0</version>
                        </hal>
                        <hal format="hidl">
                            <name>android.hardware.gnss</name>
                            <version>1.0</version>
                        </hal>
                        <hal format="hidl">
                            <name>android.hardware.health</name>
                            <version>2.0</version>
                        </hal>
                        <hal format="hidl">
                            <name>android.hardware.vibrator</name>
                            <version>1.0</version>
                        </hal>
                    </manifest>
                    """.trimIndent(),
                )
            }
            // Plant legacy OpenDroid artifacts + WaydroidUpdater bloat to confirm cleanup
            val legacyCam = File(rootfs, "system/bin/opendroid-camera").apply {
                parentFile?.mkdirs()
                writeText("old")
            }
            val updaterDir = File(rootfs, "system/system_ext/priv-app/WaydroidUpdater").apply { mkdirs() }
            File(updaterDir, "WaydroidUpdater.apk").writeText("bloat")
            // Plant stock *.waydroid.so legacy HALs to confirm *.default.so bindings are created
            val hwDir = File(rootfs, "vendor/lib64/hw").apply { mkdirs() }
            File(hwDir, "gatekeeper.waydroid.so").writeText("gatekeeper-bin")
            File(hwDir, "memtrack.waydroid.so").writeText("memtrack-bin")
            File(hwDir, "hwcomposer.waydroid.so").writeText("hwcomposer-bin")
            File(hwDir, "audio.primary.waydroid.so").writeText("audio-pulse-real-binary")
            File(hwDir, "audio.primary.default.so").writeText("stub")

            // Plant stock LineageOS/Waydroid build.prop files
            val sysProp = File(rootfs, "system/build.prop").apply {
                parentFile?.mkdirs()
                writeText(
                    """
                    # Waydroid build properties
                    ro.product.system.brand=waydroid
                    ro.product.system.manufacturer=Waydroid
                    ro.product.system.model=Waydroid arm64 Device
                    ro.product.system.device=waydroid_arm64_only
                    ro.product.system.name=lineage_waydroid_arm64_only
                    ro.system.build.fingerprint=waydroid/lineage_waydroid_arm64_only/waydroid_arm64_only:13/TQ3A.230901.001/eng:userdebug/test-keys
                    ro.system.build.type=userdebug
                    ro.system.build.tags=test-keys
                    ro.debuggable=1
                    ro.treble.enabled=true
                    ro.lineage.version=20.0-20250101-UNOFFICIAL-waydroid_arm64_only
                    ro.modversion=20.0-waydroid
                    waydroid.stub_sensors_hal=1
                    ro.board.platform=waydroid
                    ro.hardware=unknown
                    persist.sys.timezone=GMT
                    """.trimIndent(),
                )
            }
            val productProp = File(rootfs, "system/product/etc/build.prop").apply {
                parentFile?.mkdirs()
                writeText("ro.product.product.brand=waydroid\n")
            }
            val devMatrix = File(rootfs, "system/etc/vintf/compatibility_matrix.device.xml").apply {
                parentFile?.mkdirs()
                writeText("<compatibility-matrix><sepolicy><kernel-sepolicy-version>30</kernel-sepolicy-version></sepolicy></compatibility-matrix>\n")
            }
            val mat7 = File(rootfs, "system/etc/vintf/compatibility_matrix.7.xml").apply {
                parentFile?.mkdirs()
                writeText("<compatibility-matrix version=\"5.0\" type=\"framework\" level=\"7\">\n</compatibility-matrix>\n")
            }
            val compatMatrix = File(rootfs, "system/etc/vintf/compatibility_matrix.3.xml").apply {
                parentFile?.mkdirs()
                writeText(
                    """
                    <compatibility-matrix version="1.0" type="framework">
                        <hal format="hidl" optional="false">
                            <name>android.hardware.drm</name>
                            <version>1.1</version>
                        </hal>
                        <hal format="hidl" optional="false">
                            <name>android.hardware.media.omx</name>
                            <version>1.0</version>
                        </hal>
                        <hal format="hidl" optional="false">
                            <name>android.hardware.audio</name>
                            <version>4.0</version>
                        </hal>
                    </compatibility-matrix>
                    """.trimIndent(),
                )
            }

            val chmodLog = mutableMapOf<String, Int>()
            val symlinkLog = mutableMapOf<String, String>()
            val provisioner = GuestOverlayProvisioner(
                openAsset = { path -> ByteArrayInputStream("asset:$path".toByteArray()) },
                chmodFn = { file, mode -> chmodLog[file.relativeTo(rootfs).path] = mode },
                symlinkFn = { target, link ->
                    symlinkLog[link.relativeTo(rootfs).path] = target
                    link.writeText("symlink->$target")
                },
            )

            val hostEnv = ResolvedDeviceEnvironment(
                brand = "Google",
                manufacturer = "Google",
                model = "Pixel 9 Pro",
                device = "caiman",
                productName = "caiman",
                board = "caiman",
                hardware = "caiman",
                socManufacturer = "Google",
                socModel = "Tensor G4",
                buildId = "AD1A.240905.004",
                buildDisplayId = "AD1A.240905.004",
                buildIncremental = "12271364",
                buildFingerprint = "google/caiman/caiman:13/AD1A.240905.004/12271364:user/release-keys",
                securityPatch = "2026-02-05",
                timezone = "Asia/Shanghai",
                locale = "zh-CN",
                carrierName = "中国移动",
                operatorNumeric = "46000",
                simCountryIso = "cn",
                networkType = "NR",
                mirrorHostBattery = true,
                customBatteryLevel = 82,
                customBatteryCharging = false,
                mirrorHostVibrator = true,
            )

            val hostSensors = listOf(
                HostSensorDescriptor(1, 1, "android.sensor.accelerometer", "BMI260 Accel", "Bosch", 1, 39.2f, 0.001f, 0.1f, 20000, 200000, 0),
                HostSensorDescriptor(4, 4, "android.sensor.gyroscope", "BMI260 Gyro", "Bosch", 1, 34.9f, 0.001f, 0.5f, 20000, 200000, 0),
                HostSensorDescriptor(5, 5, "android.sensor.light", "TCS3701 Light", "AMS", 1, 40000f, 1.0f, 0.1f, 20000, 0, 2),
            )

            // 1. Root disabled -> neutral HALs staged, legacy & bloat cleaned, build.prop sanitized
            provisioner.apply(
                instanceDir = instanceDir,
                containerRootEnabled = false,
                hostLenses = listOf(
                    CameraLensInfo("0", CameraLensFacing.BACK, 640, 480, 90, 4.71f, 6.4f, 4.8f, 4032, 3024, true),
                    CameraLensInfo("1", CameraLensFacing.FRONT, 640, 480, 270, 2.74f, 4.2f, 3.1f, 3264, 2448, false),
                ),
                hostSensors = hostSensors,
                environment = hostEnv,
            )
            assertFalse(File(rootfs, "system/xbin/su").exists())
            assertFalse(File(rootfs, "system/bin/su").exists())
            assertFalse(legacyCam.exists())
            assertFalse(updaterDir.exists())
            assertTrue(File(rootfs, "vendor/bin/hw/android.hardware.sensors-service.multihal").isFile)
            assertTrue(File(rootfs, "vendor/etc/init/android.hardware.sensors@1.0-service.waydroid.rc").isFile)
            assertTrue(File(rootfs, "vendor/etc/vintf/manifest/android.hardware.sensors-service.xml").isFile)
            assertTrue(File(rootfs, "vendor/bin/hw/android.hardware.gnss-service").isFile)
            assertTrue(File(rootfs, "vendor/etc/init/android.hardware.gnss-service.rc").isFile)
            assertTrue(File(rootfs, "vendor/etc/vintf/manifest/android.hardware.gnss-service.xml").isFile)
            assertTrue(File(rootfs, "vendor/bin/hw/android.hardware.health-service").isFile)
            assertTrue(File(rootfs, "vendor/etc/init/android.hardware.health@2.0-service.waydroid.rc").isFile)
            assertTrue(File(rootfs, "vendor/etc/vintf/manifest/android.hardware.health-service.xml").isFile)
            assertTrue(File(rootfs, "vendor/bin/hw/android.hardware.vibrator-service").isFile)
            assertTrue(File(rootfs, "vendor/etc/init/android.hardware.vibrator@1.0-service.waydroid.rc").isFile)
            assertTrue(File(rootfs, "vendor/etc/vintf/manifest/android.hardware.vibrator-service.xml").isFile)
            assertTrue(File(rootfs, "system/bin/hw/android.hardware.camera.provider-service").isFile)
            assertTrue(File(rootfs, "system/etc/init/android.hardware.camera.provider-service.rc").isFile)
            assertTrue(File(rootfs, "vendor/etc/vintf/manifest/android.hardware.camera.provider-service.xml").isFile)
            assertTrue(File(rootfs, "vendor/lib64/hw/gralloc.sw_ext.so").isFile)
            assertEquals("gatekeeper-bin", File(rootfs, "vendor/lib64/hw/gatekeeper.default.so").readText())
            assertEquals("memtrack-bin", File(rootfs, "vendor/lib64/hw/memtrack.default.so").readText())
            assertEquals("hwcomposer-bin", File(rootfs, "vendor/lib64/hw/hwcomposer.default.so").readText())
            assertEquals("audio-pulse-real-binary", File(rootfs, "vendor/lib64/hw/audio.primary.default.so").readText())

            val sensorsConf = File(rootfs, "vendor/etc/sensors/hals.conf").readText()
            assertTrue(sensorsConf.contains("BMI260 Accel|Bosch"))
            assertTrue(sensorsConf.contains("TCS3701 Light|AMS"))
            assertFalse(sensorsConf.contains("opendroid", ignoreCase = true))

            val camConf = File(rootfs, "system/etc/camera_profiles.conf").readText()
            assertTrue(camConf.contains("0 back 90 focal=4.71 sensor=6.40x4.80 flash=1 640x480 320x240 | 640x480"))
            assertTrue(camConf.contains("1 front 270 focal=2.74 sensor=4.20x3.10 flash=0 640x480 320x240 | 640x480"))

            val updatedVintf = vintfXml.readText()
            assertTrue(updatedVintf.contains("android.hardware.audio"))
            assertFalse(updatedVintf.contains("android.hardware.sensors"))
            assertFalse(updatedVintf.contains("android.hardware.camera.provider"))
            assertFalse(updatedVintf.contains("android.hardware.gnss"))
            assertFalse(updatedVintf.contains("android.hardware.health"))
            assertFalse(updatedVintf.contains("android.hardware.vibrator"))

            // Sanitized build.prop must contain zero waydroid/lineage/test-keys/userdebug leaks
            val sanitizedSys = sysProp.readText()
            assertFalse(sanitizedSys.contains("waydroid", ignoreCase = true))
            assertFalse(sanitizedSys.contains("lineage", ignoreCase = true))
            assertFalse(sanitizedSys.contains("userdebug", ignoreCase = true))
            assertFalse(sanitizedSys.contains("test-keys", ignoreCase = true))
            assertTrue(sanitizedSys.contains("ro.product.system.model=Pixel 9 Pro"))
            assertTrue(sanitizedSys.contains("ro.system.build.type=user"))
            assertTrue(sanitizedSys.contains("ro.system.build.tags=release-keys"))
            assertTrue(sanitizedSys.contains("ro.debuggable=0"))
            assertTrue(sanitizedSys.contains("ro.treble.enabled=true"))
            assertTrue(sanitizedSys.contains("persist.sys.timezone=Asia/Shanghai"))

            val sanitizedProd = productProp.readText()
            assertTrue(sanitizedProd.contains("gsm.operator.alpha=中国移动"))
            assertTrue(sanitizedProd.contains("gsm.operator.numeric=46000"))
            assertTrue(sanitizedProd.contains("ro.soc.model=Tensor G4"))
            // Pristine backup lives outside rootfs so guest cannot see it
            assertTrue(File(instanceDir, "rootless/.orig_props/system/build.prop").isFile)
            assertTrue(File(rootfs, "vendor/etc/init/init.tz.rc").readText().contains("setprop persist.sys.timezone Asia/Shanghai"))
            val updatedMatrix = compatMatrix.readText()
            assertTrue(updatedMatrix.contains("<hal format=\"hidl\" optional=\"true\">\n        <name>android.hardware.drm</name>"))
            assertTrue(updatedMatrix.contains("<hal format=\"hidl\" optional=\"true\">\n        <name>android.hardware.media.omx</name>"))
            assertTrue(updatedMatrix.contains("<hal format=\"hidl\" optional=\"false\">\n        <name>android.hardware.audio</name>"))
            assertTrue(devMatrix.readText().contains("<kernel-sepolicy-version>0</kernel-sepolicy-version>"))
            assertTrue(mat7.readText().contains("""<kernel version="6.6.0" level="7"/>"""))
            assertTrue(mat7.readText().contains("""<kernel version="6.12.0" level="7"/>"""))

            // 2. Switch to Xiaomi 15 preset + root enabled -> lossless re-render from backup + su staged
            val xiaomiPreset = DeviceProfilePresets.all.first { it.id == "xiaomi_15" }.profile
            val xiaomiEnv = DeviceProfilePresets.resolve(xiaomiPreset, hostEnv)
            provisioner.apply(
                instanceDir = instanceDir,
                containerRootEnabled = true,
                hostLenses = emptyList(),
                hostSensors = hostSensors,
                environment = xiaomiEnv,
            )
            assertTrue(File(rootfs, "system/xbin/su").isFile)
            assertEquals(GuestOverlayProvisioner.MODE_SETUID_EXEC, chmodLog["system/xbin/su"])
            assertEquals("/system/xbin/su", symlinkLog["system/bin/su"])
            assertTrue(sysProp.readText().contains("ro.product.system.brand=Xiaomi"))
            assertTrue(sysProp.readText().contains("ro.product.system.model=24129PN74C"))

            // 3. Switch back to MIRROR_HOST + root disabled -> su removed and host props restored cleanly
            val backToHost = DeviceProfilePresets.resolve(
                DeviceEnvironmentProfile(mode = DeviceProfileMode.MIRROR_HOST),
                hostEnv,
            )
            provisioner.apply(
                instanceDir = instanceDir,
                containerRootEnabled = false,
                hostLenses = emptyList(),
                hostSensors = hostSensors,
                environment = backToHost,
            )
            assertFalse(File(rootfs, "system/xbin/su").exists())
            assertFalse(File(rootfs, "system/bin/su").exists())
            assertTrue(sysProp.readText().contains("ro.product.system.model=Pixel 9 Pro"))
        } finally {
            instanceDir.deleteRecursively()
        }
    }

    @Test
    fun libvintfGkiClampPatchesExactSequenceOnceAndIsIdempotent() {
        val sample = byteArrayOf(
            0x00, 0x00, 0x00, 0x00,
            0xf4.toByte(), 0x03, 0x00, 0xaa.toByte(), // mov x20, x0
            0x13, 0x18, 0x00, 0xd1.toByte(),          // sub x19, x0, #6
            0x7f, 0x22, 0x00, 0xf1.toByte(),          // cmp x19, #8
            0x62, 0x01, 0x00, 0x54,                   // b.hs +0x2c
        )
        val patched = GuestOverlayProvisioner.patchLibvintfGkiLevelClamp(sample)
        assertNotNull(patched)
        assertEquals(0xd2.toByte(), patched!![7])
        assertEquals(0x73.toByte(), patched[16])
        assertEquals(0x9a.toByte(), patched[19])
        // Re-running on already patched bytes returns null (idempotent)
        assertNull(GuestOverlayProvisioner.patchLibvintfGkiLevelClamp(patched))
    }

    @Test
    fun packageIdentityResolverParsesPackagesListAndFailsClosedOnUnknownUid() {
        val instanceDir = Files.createTempDirectory("od-identity-test").toFile()
        try {
            val packagesList = File(instanceDir, "rootless/data/system/packages.list").apply {
                parentFile?.mkdirs()
                writeText(
                    """
                    io.opendroid.probe 10125 0 /data/user/0/io.opendroid.probe default:targetSdkVersion=33 none 0 1 1 @null
                    com.example.other 10126 0 /data/user/0/com.example.other default:targetSdkVersion=33 none 0 1 1 @null
                    """.trimIndent(),
                )
            }
            val apk = File(instanceDir, "rootless/data/app/~~abc==/io.opendroid.probe-xyz==/base.apk").apply {
                parentFile?.mkdirs()
                writeText("fake-apk")
            }

            val resolver = GuestPackageIdentityResolver { file ->
                if (file == apk) "ABCDEF0123456789" else null
            }
            val probe = resolver.resolve(instanceDir, 10125)
            assertNotNull(probe)
            assertEquals("io.opendroid.probe", probe!!.packageName)
            assertEquals("abcdef0123456789", probe.signatureSha256)

            // Missing APK for uid 10126 -> fail closed
            assertNull(resolver.resolve(instanceDir, 10126))
            // Unknown UID -> fail closed
            assertNull(resolver.resolve(instanceDir, 19999))
            assertTrue(packagesList.isFile)
        } finally {
            instanceDir.deleteRecursively()
        }
    }

    @Test
    fun rootCoordinatorEnforcesOnceThisRunDeniedAndPendingRestart() = runTest {
        val rootDir = Files.createTempDirectory("od-root-coord-test").toFile()
        try {
            val instId = "od-test1234"
            val runId = "run-7"
            val instDir = File(rootDir, instId)
            File(instDir, "rootless/data/system/packages.list").apply {
                parentFile?.mkdirs()
                writeText("io.opendroid.probe 10125 0 /data/user/0/io.opendroid.probe default none 0 1 1 @null\n")
            }
            val apk = File(instDir, "rootless/data/app/~~1/io.opendroid.probe-1/base.apk").apply {
                parentFile?.mkdirs()
                writeText("apk")
            }

            val permissions = PermissionPolicyManager()
            permissions.setContainerRootEnabled(InstanceId(instId), true)
            val stateFlow = MutableStateFlow(
                InstanceState(
                    instanceId = instId,
                    status = InstanceStatus.RUNNING,
                    activeRunId = runId,
                    containerRootEnabled = true,
                    containerRootPendingRestart = false,
                ),
            )
            val fakeController = object : InstanceController by StubInstanceController(stateFlow, permissions) {}
            val coord = RootAuthorizationCoordinator(
                controller = fakeController,
                permissions = permissions,
                identityResolver = GuestPackageIdentityResolver { if (it == apk) "aabbcc112233" else null },
                instancesDir = rootDir,
                approvalTimeoutMs = 5_000L,
            )

            // 1. User approves ONCE -> 1st call succeeds, 2nd call prompts again (we deny it)
            val call1 = async { coord.authorize(instId, runId, 10125, "id") }
            while (coord.pendingApproval.value == null) yield()
            coord.decide(coord.pendingApproval.value!!.requestId, RootGrantScope.ONCE)
            assertTrue(call1.await().allowed)

            val call2 = async { coord.authorize(instId, runId, 10125, "id") }
            while (coord.pendingApproval.value == null) yield()
            coord.decide(coord.pendingApproval.value!!.requestId, RootGrantScope.DENIED)
            assertFalse(call2.await().allowed)

            // 2. User approves THIS_RUN -> subsequent call succeeds without prompting
            val call3 = async { coord.authorize(instId, runId, 10125, "id") }
            while (coord.pendingApproval.value == null) yield()
            coord.decide(coord.pendingApproval.value!!.requestId, RootGrantScope.THIS_RUN)
            assertTrue(call3.await().allowed)
            assertTrue(coord.authorize(instId, runId, 10125, "whoami").allowed)
            assertNull(coord.pendingApproval.value)

            // 3. Pending restart blocks authorization immediately
            stateFlow.value = stateFlow.value.copy(containerRootPendingRestart = true)
            assertFalse(coord.authorize(instId, runId, 10125, "id").allowed)
        } finally {
            rootDir.deleteRecursively()
        }
    }
}

private class StubInstanceController(
    private val stateFlow: MutableStateFlow<InstanceState>,
    private val permissions: PermissionPolicyManager,
) : InstanceController {
    override fun engineCapabilities() = throw UnsupportedOperationException()
    override fun observe(instanceId: String): StateFlow<InstanceState> = stateFlow
    override fun observeAll(): StateFlow<List<InstanceState>> = MutableStateFlow(listOf(stateFlow.value))
    override suspend fun loadExistingInstances() = Unit
    override suspend fun inspectImage(vromFile: File) = throw UnsupportedOperationException()
    override suspend fun submit(command: InstanceCommand): OperationReceipt {
        if (command is InstanceCommand.GrantRootAccess) {
            permissions.grantRoot(
                RootGrantRecord(
                    instanceId = command.instanceId,
                    runId = stateFlow.value.activeRunId.orEmpty(),
                    packageName = command.packageName,
                    signatureSha256 = command.signatureSha256,
                    containerUid = command.containerUid,
                    scope = command.scope,
                    grantedAtMs = System.currentTimeMillis(),
                ),
            )
            return OperationReceipt(command.operationId, accepted = true, message = "ok")
        }
        return OperationReceipt(command.operationId, accepted = false, message = "unsupported")
    }
    override suspend fun estimateInstanceSizeBytes(instanceId: String) = 0L
    override fun buildSanitizedReport(hostInfo: io.opendroid.instance.SanitizedDiagnosticHostInfo, instanceId: String?) =
        throw UnsupportedOperationException()
    override suspend fun rawDebugDiagnostics(instanceId: String) = ""
    override fun hardwareMetricsSnapshot() = emptyMap<io.opendroid.engine.api.BridgeChannel, io.opendroid.engine.api.HardwareChannelMetrics>()
    override fun displayBufferPath(instanceId: String): String? = null
    override fun sendTouch(instanceId: String, action: TouchAction, actionIndex: Int, contacts: List<TouchContact>) = Unit
    override suspend fun pressKey(instanceId: String, keyCode: Int) = Unit
    override fun sendKey(instanceId: String, keyCode: Int, down: Boolean) = Unit
    override fun sendText(instanceId: String, text: String) = Unit
    override suspend fun execInGuest(instanceId: String, argv: List<String>, timeoutMs: Long) =
        EngineExecResult(exitCode = 0, output = "")
}
