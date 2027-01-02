package io.opendroid.guest

import io.opendroid.engine.api.CameraLensFacing
import io.opendroid.engine.api.CameraLensInfo
import io.opendroid.engine.api.HostSensorDescriptor
import io.opendroid.engine.api.DeviceEnvironmentProfile
import io.opendroid.engine.api.DeviceProfileMode
import io.opendroid.engine.api.DeviceProfilePresets
import io.opendroid.engine.api.ResolvedDeviceEnvironment
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
            val mdnsRc = File(rootfs, "system/etc/init/mdnsd.rc").apply {
                parentFile?.mkdirs()
                writeText(
                    """
                    service mdnsd /system/bin/mdnsd
                        class main
                        user mdnsr
                        group inet
                        socket mdnsd stream 0660 mdnsr inet
                        disabled
                        oneshot
                    """.trimIndent(),
                )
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
            assertTrue(File(rootfs, "vendor/bin/system_heap_probe").isFile)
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
            val patchedMdns = mdnsRc.readText()
            assertTrue(patchedMdns.contains("service mdnsd /system/bin/true"))
            assertFalse(patchedMdns.contains("/system/bin/mdnsd"))
            assertFalse(patchedMdns.contains("opendroid", ignoreCase = true))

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
        val instanceDir = Files.createTempDirectory("od-vintf").toFile()
        try {
            val lib = File(instanceDir, "rootless/rootfs/system/lib64/libvintf.so")
            lib.parentFile?.mkdirs()
            lib.writeBytes(sample)
            val overlay = GuestOverlayProvisioner(
                openAsset = { ByteArrayInputStream(it.toByteArray()) },
                chmodFn = { _, _ -> },
                symlinkFn = { _, _ -> },
            )
            for (api in 34..37) {
                overlay.apply(instanceDir, false, emptyList(), apiLevel = api)
                assertTrue(sample.contentEquals(lib.readBytes()))
            }
            overlay.apply(instanceDir, false, emptyList(), apiLevel = 33)
            assertFalse(sample.contentEquals(lib.readBytes()))
        } finally {
            instanceDir.deleteRecursively()
        }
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
    fun gappsOverlayInstallerExtractsPrivilegedFilesAndRollsBackCleanly() {
        val tempRoot = Files.createTempDirectory("od-gapps-test").toFile()
        try {
            val instanceDir = File(tempRoot, "inst").apply { mkdirs() }
            val rootfs = File(instanceDir, "rootless/rootfs").apply { mkdirs() }
            val zipFile = File(tempRoot, "MindTheGapps-13.0.0-arm64.zip")

            ZipOutputStream(zipFile.outputStream()).use { zos ->
                fun put(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("build.prop", "arch=arm64\nversion=33\nversion_nice=13.0.0\n")
                put("META-INF/com/google/android/update-binary", "#!/sbin/sh")
                put("system/product/priv-app/Phonesky/Phonesky.apk", "fake-play-store")
                put("product/priv-app/PrebuiltGmsCore/PrebuiltGmsCore.apk", "fake-gms-core")
                put("system/product/priv-app/GoogleServicesFramework/GoogleServicesFramework.apk", "fake-gsf")
                put("system/product/etc/permissions/privapp-permissions-google.xml", "<permissions/>")
                put("system/product/etc/security/fsverity/gms_fsverity_cert.der", "cert")
                put("system/system_ext/priv-app/SetupWizard/SetupWizard.apk", "skip-setup-wizard")
                put("../../etc/evil", "must-not-escape")
            }

            val summary = GappsOverlayInstaller.inspectArchive(zipFile)
            assertTrue(summary.valid)
            assertEquals(33, summary.apiLevel)
            assertEquals(3, summary.apkCount)
            assertEquals(1, summary.permissionXmlCount)
            assertTrue(summary.hasPlayStore)
            assertTrue(summary.hasPlayServices)
            assertTrue(summary.hasGsf)

            val installer = GappsOverlayInstaller { _, _ -> }
            assertFalse(GappsOverlayInstaller.hasGmsInRootfs(instanceDir))

            org.junit.Assert.assertThrows(java.io.IOException::class.java) {
                installer.apply(instanceDir, rootfs, enabled = true, gappsArchivePath = zipFile.absolutePath, apiLevel = 36)
            }
            assertTrue(rootfs.listFiles()!!.isEmpty())

            // Apply enabled -> extracts allowed priv-app & permissions, skips META-INF, SetupWizard, and traversal
            installer.apply(instanceDir, rootfs, enabled = true, gappsArchivePath = zipFile.absolutePath)
            assertTrue(File(rootfs, "system/product/priv-app/Phonesky/Phonesky.apk").isFile)
            assertTrue(File(rootfs, "system/product/priv-app/PrebuiltGmsCore/PrebuiltGmsCore.apk").isFile)
            assertTrue(File(rootfs, "system/product/etc/permissions/privapp-permissions-google.xml").isFile)
            assertTrue(File(rootfs, "system/product/etc/security/fsverity/gms_fsverity_cert.der").isFile)
            assertFalse(File(rootfs, "system/system_ext/priv-app/SetupWizard/SetupWizard.apk").exists())
            assertFalse(File(rootfs, "META-INF/com/google/android/update-binary").exists())
            assertTrue(GappsOverlayInstaller.hasGmsInRootfs(instanceDir))

            // Disable -> cleanly rolls back all injected files & manifest
            installer.apply(instanceDir, rootfs, enabled = false, gappsArchivePath = zipFile.absolutePath)
            assertFalse(File(rootfs, "system/product/priv-app/Phonesky/Phonesky.apk").exists())
            assertFalse(File(rootfs, "system/product/priv-app/PrebuiltGmsCore/PrebuiltGmsCore.apk").exists())
            assertFalse(File(rootfs, "system/product/etc/permissions/privapp-permissions-google.xml").exists())
            assertFalse(GappsOverlayInstaller.hasGmsInRootfs(instanceDir))
            assertFalse(File(instanceDir, "rootless/.gapps_overlay_manifest").exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun colorOsOppoPresetInjectsOplusRomPropertiesWithoutContainerMarkers() {
        val oppoPreset = io.opendroid.engine.api.DeviceProfilePresets.all
            .first { it.id == "oppo_find_x8" }
        val hostFallback = ResolvedDeviceEnvironment(
            brand = "google",
            manufacturer = "Google",
            model = "Pixel 9",
            device = "tokay",
            productName = "tokay",
            board = "tokay",
            hardware = "tokay",
            socManufacturer = "Google",
            socModel = "Tensor G4",
            buildId = "AD1A.240905.004",
            buildDisplayId = "AD1A.240905.004",
            buildIncremental = "12271364",
            buildFingerprint = "google/tokay/tokay:13/AD1A.240905.004/12271364:user/release-keys",
            securityPatch = "2026-02-01",
            timezone = "Asia/Shanghai",
            locale = "zh-CN",
            carrierName = "中国联通",
            operatorNumeric = "46001",
            simCountryIso = "cn",
            networkType = "NR",
            mirrorHostBattery = true,
            customBatteryLevel = 85,
            customBatteryCharging = false,
            mirrorHostVibrator = true,
        )
        val resolved = io.opendroid.engine.api.DeviceProfilePresets.resolve(oppoPreset.profile, hostFallback)
        val out = GuestOverlayProvisioner.sanitizeBuildProp(
            original = "ro.product.brand=waydroid\nro.lineage.version=20\n",
            env = resolved,
            appendGlobalOverrides = true,
        )
        assertTrue(out.contains("ro.product.brand=OPPO"))
        assertTrue(out.contains("ro.build.version.oplusrom=V13.1.0"))
        assertTrue(out.contains("ro.build.version.oplusrom.display=ColorOS 13.1"))
        assertTrue(out.contains("ro.vendor.oplus.market.name=OPPO PKB110"))
        assertFalse(out.contains("waydroid", ignoreCase = true))
        assertFalse(out.contains("lineage", ignoreCase = true))
    }

    @Test
    fun bundledAssetGappsInstallerExtractsFromAssetStreamAndRollsBack() {
        val tempRoot = Files.createTempDirectory("od-gapps-asset-test").toFile()
        try {
            val instanceDir = File(tempRoot, "inst").apply { mkdirs() }
            val rootfs = File(instanceDir, "rootless/rootfs").apply { mkdirs() }

            val baos = java.io.ByteArrayOutputStream()
            ZipOutputStream(baos).use { zos ->
                fun put(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("build.prop", "arch=arm64\nversion=36\nversion_nice=16.0.0\n")
                put("system/product/priv-app/Phonesky/Phonesky.apk", "play-store-a16")
                put("system/product/priv-app/GmsCore/GmsCore.apk", "gms-a16")
                put("system/product/etc/permissions/privapp-permissions-google.xml", "<permissions/>")
            }
            val bundledBytes = baos.toByteArray()

            val installer = GappsOverlayInstaller(
                chmodFn = { _, _ -> },
                openAsset = { path ->
                    if (path == "addons/gapps/gapps-api36.zip") ByteArrayInputStream(bundledBytes)
                    else throw java.io.FileNotFoundException(path)
                },
            )

            // API mismatch against bundled asset must fail cleanly without leaving files.
            org.junit.Assert.assertThrows(java.io.IOException::class.java) {
                installer.apply(
                    instanceDir = instanceDir,
                    rootfs = rootfs,
                    enabled = true,
                    gappsArchivePath = "asset://addons/gapps/gapps-api36.zip",
                    apiLevel = 33,
                )
            }
            assertTrue(rootfs.listFiles()!!.isEmpty())

            // Matching API 36 extracts offline from asset stream.
            installer.apply(
                instanceDir = instanceDir,
                rootfs = rootfs,
                enabled = true,
                gappsArchivePath = "asset://addons/gapps/gapps-api36.zip",
                apiLevel = 36,
            )
            assertTrue(File(rootfs, "system/product/priv-app/Phonesky/Phonesky.apk").isFile)
            assertTrue(File(rootfs, "system/product/priv-app/GmsCore/GmsCore.apk").isFile)
            assertTrue(GappsOverlayInstaller.hasGmsInRootfs(instanceDir))

            // Disabling rolls back every file & manifest cleanly.
            installer.apply(
                instanceDir = instanceDir,
                rootfs = rootfs,
                enabled = false,
                gappsArchivePath = "asset://addons/gapps/gapps-api36.zip",
                apiLevel = 36,
            )
            assertFalse(File(rootfs, "system/product/priv-app/Phonesky/Phonesky.apk").exists())
            assertFalse(GappsOverlayInstaller.hasGmsInRootfs(instanceDir))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun lsposedOverlayInstallerPatchesPrimaryZygoteOnlyAndRollsBackLosslessly() {
        val instanceDir = Files.createTempDirectory("od-lsposed-test").toFile()
        try {
            val rootfs = File(instanceDir, "rootless/rootfs").apply { mkdirs() }
            val zygoteRc = File(rootfs, "system/etc/init/hw/init.zygote64.rc").apply {
                parentFile?.mkdirs()
                writeText(
                    """
                    service zygote /system/bin/app_process64 -Xzygote /system/bin --zygote --start-system-server
                        class main
                        user root

                    service zygote_secondary /system/bin/app_process32 -Xzygote /system/bin --zygote
                        class main
                        user root
                    """.trimIndent() + "\n",
                )
            }
            val originalRc = zygoteRc.readText()

            val installer = LSPosedOverlayInstaller(
                openAsset = { path -> ByteArrayInputStream("asset:$path".toByteArray()) },
                chmodFn = { _, _ -> },
            )

            installer.apply(instanceDir, rootfs, enabled = true)
            assertTrue(File(rootfs, "system/lib64/libzygote_bridge.so").isFile)
            assertTrue(File(rootfs, "system/lib64/libvector_zygisk.so").isFile)
            assertTrue(File(rootfs, "system/lib64/libdaemon.so").isFile)
            assertTrue(File(rootfs, "system/lib64/libdobby.so").isFile)
            assertTrue(File(rootfs, "system/etc/xposed/daemon.apk").isFile)
            assertTrue(File(rootfs, "system/etc/xposed/manager.apk").isFile)
            assertTrue(File(rootfs, "system/etc/xposed/framework/vector.dex").isFile)
            assertTrue(File(rootfs, "system/etc/xposed/start_daemon.sh").isFile)
            assertTrue(File(rootfs, "system/etc/init/init.xposed.rc").isFile)

            val patchedRc = zygoteRc.readText()
            assertEquals(1, Regex("setenv LD_PRELOAD /system/lib64/libzygote_bridge\\.so").findAll(patchedRc).count())
            assertTrue(patchedRc.indexOf("LD_PRELOAD") < patchedRc.indexOf("zygote_secondary"))
            assertFalse(patchedRc.contains("opendroid", ignoreCase = true))

            // Idempotent re-apply must not duplicate LD_PRELOAD line.
            installer.apply(instanceDir, rootfs, enabled = true)
            assertEquals(1, Regex("setenv LD_PRELOAD /system/lib64/libzygote_bridge\\.so").findAll(zygoteRc.readText()).count())

            // Disable restores exact original init.zygote64.rc and deletes all staged payloads.
            installer.apply(instanceDir, rootfs, enabled = false)
            assertEquals(originalRc, zygoteRc.readText())
            assertFalse(File(rootfs, "system/lib64/libzygote_bridge.so").exists())
            assertFalse(File(rootfs, "system/lib64/libvector_zygisk.so").exists())
            assertFalse(File(rootfs, "system/etc/init/init.xposed.rc").exists())
            assertFalse(File(rootfs, "system/etc/xposed").exists())
        } finally {
            instanceDir.deleteRecursively()
        }
    }

    @Test
    fun stripKernelConfigBlocksForHostRemovesOnlyMatchingHostKernelBlocksIdempotently() {
        val cm4 = """
            <compatibility-matrix version="2.0" type="framework" level="4">
                <kernel version="4.14.105" level="4">
                    <config><key>CONFIG_KEEP</key><value type="tristate">y</value></config>
                </kernel>
                <kernel version="4.19.42" level="4">
                    <config><key>CONFIG_SECURITY_PERF_EVENTS_RESTRICT</key><value type="tristate">y</value></config>
                </kernel>
                <kernel version="4.19.42" level="4">
                    <conditions><config><key>CONFIG_ARM64</key><value type="tristate">y</value></config></conditions>
                    <config><key>CONFIG_ARM64_SW_TTBR0_PAN</key><value type="tristate">y</value></config>
                </kernel>
            </compatibility-matrix>
        """.trimIndent() + "\n"

        val stripped = GuestOverlayProvisioner.stripKernelConfigBlocksForHost(cm4, "4.19.0")
        assertTrue(stripped.contains("""<kernel version="4.14.105" level="4">"""))
        assertTrue(stripped.contains("CONFIG_KEEP"))
        assertFalse(stripped.contains("4.19.42"))
        assertFalse(stripped.contains("CONFIG_SECURITY_PERF_EVENTS_RESTRICT"))
        assertEquals(stripped, GuestOverlayProvisioner.stripKernelConfigBlocksForHost(stripped, "4.19.0"))

        val cm7 = """
            <compatibility-matrix version="5.0" type="framework" level="7">
                <kernel version="5.15.41" level="7">
                    <config><key>CONFIG_FOO</key><value type="tristate">y</value></config>
                </kernel>
            </compatibility-matrix>
        """.trimIndent() + "\n"
        val updatedCm7 = GuestOverlayProvisioner.ensureHostKernelInCompatMatrix7(
            GuestOverlayProvisioner.stripKernelConfigBlocksForHost(cm7, "5.15.0"),
            "5.15.0",
        )
        assertFalse(updatedCm7.contains("5.15.41"))
        assertTrue(updatedCm7.contains("""<kernel version="5.15.0" level="7"/>"""))
        // Self-closing entry must be preserved on idempotent re-run.
        val rerunCm7 = GuestOverlayProvisioner.ensureHostKernelInCompatMatrix7(
            GuestOverlayProvisioner.stripKernelConfigBlocksForHost(updatedCm7, "5.15.0"),
            "5.15.0",
        )
        assertEquals(updatedCm7, rerunCm7)

        val manifest = """
            <manifest version="5.0" type="device" target-level="3">
                <sepolicy><version>33.0</version></sepolicy>
            </manifest>
        """.trimIndent() + "\n"
        val updatedManifest = GuestOverlayProvisioner.ensureKernelTargetLevelInDeviceManifest(manifest, 7)
        assertTrue(updatedManifest.contains("""<kernel target-level="7"/>"""))
        assertEquals(
            updatedManifest,
            GuestOverlayProvisioner.ensureKernelTargetLevelInDeviceManifest(updatedManifest, 7),
        )
        val existingKernelManifest = """
            <manifest version="5.0" type="device" target-level="3">
                <kernel target-level="5"/>
            </manifest>
        """.trimIndent() + "\n"
        assertEquals(
            existingKernelManifest,
            GuestOverlayProvisioner.ensureKernelTargetLevelInDeviceManifest(existingKernelManifest, 7),
        )
    }
}
