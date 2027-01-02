package io.opendroid.engine.api

import kotlinx.serialization.Serializable

@Serializable
enum class DeviceProfileMode {
    /** Automatically mirror the host Android device's identity, timezone, locale, sensors, battery, and optics. */
    MIRROR_HOST,

    /** Use user-selected preset or custom-edited device & hardware identity fields. */
    CUSTOM,
}

/**
 * Per-instance guest environment & anti-fingerprint configuration.
 * Defaults to [DeviceProfileMode.MIRROR_HOST] so the container matches the host device with zero
 * container/emulator markers, while remaining fully customizable per field.
 */
@Serializable
data class DeviceEnvironmentProfile(
    val mode: DeviceProfileMode = DeviceProfileMode.MIRROR_HOST,
    val presetId: String = PRESET_HOST,
    val brand: String = "",
    val manufacturer: String = "",
    val model: String = "",
    val device: String = "",
    val productName: String = "",
    val board: String = "",
    val hardware: String = "",
    val socManufacturer: String = "",
    val socModel: String = "",
    val buildId: String = "",
    val buildDisplayId: String = "",
    val buildIncremental: String = "",
    val buildFingerprint: String = "",
    val securityPatch: String = "",
    val timezone: String = "",
    val locale: String = "",
    val carrierName: String = "",
    val operatorNumeric: String = "",
    val simCountryIso: String = "",
    val networkType: String = "LTE",
    val mirrorHostBattery: Boolean = true,
    val customBatteryLevel: Int = 82,
    val customBatteryCharging: Boolean = false,
    val mirrorHostVibrator: Boolean = true,
) {
    companion object {
        const val PRESET_HOST = "host"
    }
}

/**
 * Concrete, sanitized device identity written into guest build.prop / system properties before boot.
 */
data class ResolvedDeviceEnvironment(
    val brand: String,
    val manufacturer: String,
    val model: String,
    val device: String,
    val productName: String,
    val board: String,
    val hardware: String,
    val socManufacturer: String,
    val socModel: String,
    val buildId: String,
    val buildDisplayId: String,
    val buildIncremental: String,
    val buildFingerprint: String,
    val securityPatch: String,
    val buildType: String = "user",
    val buildTags: String = "release-keys",
    val timezone: String,
    val locale: String,
    val carrierName: String,
    val operatorNumeric: String,
    val simCountryIso: String,
    val networkType: String,
    val mirrorHostBattery: Boolean,
    val customBatteryLevel: Int,
    val customBatteryCharging: Boolean,
    val mirrorHostVibrator: Boolean,
)

data class DevicePreset(
    val id: String,
    val label: String,
    val summary: String,
    val profile: DeviceEnvironmentProfile,
)

object DeviceProfilePresets {
    val all: List<DevicePreset> = listOf(
        DevicePreset(
            id = DeviceEnvironmentProfile.PRESET_HOST,
            label = "与宿主一致（默认）",
            summary = "自动同步当前宿主真机的品牌、型号、指纹、时区、语言、运营商、传感器与电量",
            profile = DeviceEnvironmentProfile(mode = DeviceProfileMode.MIRROR_HOST, presetId = DeviceEnvironmentProfile.PRESET_HOST),
        ),
        DevicePreset(
            id = "xiaomi_15",
            label = "Xiaomi 15",
            summary = "Xiaomi 24129PN74C · Snapdragon 8 Elite · 中国移动",
            profile = DeviceEnvironmentProfile(
                mode = DeviceProfileMode.CUSTOM,
                presetId = "xiaomi_15",
                brand = "Xiaomi",
                manufacturer = "Xiaomi",
                model = "24129PN74C",
                device = "dada",
                productName = "dada",
                board = "sun",
                hardware = "qcom",
                socManufacturer = "QTI",
                socModel = "SM8750",
                buildId = "AQ3A.240812.002",
                buildDisplayId = "AQ3A.240812.002 release-keys",
                buildIncremental = "OS2.0.105.0.VOCCNXM",
                buildFingerprint = "Xiaomi/dada/dada:13/AQ3A.240812.002/OS2.0.105.0.VOCCNXM:user/release-keys",
                securityPatch = "2026-02-01",
                timezone = "Asia/Shanghai",
                locale = "zh-CN",
                carrierName = "中国移动",
                operatorNumeric = "46000",
                simCountryIso = "cn",
                networkType = "NR",
            ),
        ),
        DevicePreset(
            id = "oppo_find_x8",
            label = "OPPO Find X8",
            summary = "OPPO PKB110 · Dimensity 9400 · 中国联通",
            profile = DeviceEnvironmentProfile(
                mode = DeviceProfileMode.CUSTOM,
                presetId = "oppo_find_x8",
                brand = "OPPO",
                manufacturer = "OPPO",
                model = "PKB110",
                device = "OP5D3FL1",
                productName = "PKB110",
                board = "k6991v1_64",
                hardware = "mt6991",
                socManufacturer = "Mediatek",
                socModel = "MT6991",
                buildId = "AP3A.240617.008",
                buildDisplayId = "PKB110_15.0.0.501(CN01)",
                buildIncremental = "U.1b4f3a2_1-1",
                buildFingerprint = "OPPO/PKB110/OP5D3FL1:13/AP3A.240617.008/U.1b4f3a2_1-1:user/release-keys",
                securityPatch = "2026-02-01",
                timezone = "Asia/Shanghai",
                locale = "zh-CN",
                carrierName = "中国联通",
                operatorNumeric = "46001",
                simCountryIso = "cn",
                networkType = "NR",
            ),
        ),
        DevicePreset(
            id = "oneplus_13",
            label = "OnePlus 13",
            summary = "OnePlus PJZ110 · Snapdragon 8 Elite · 中国电信",
            profile = DeviceEnvironmentProfile(
                mode = DeviceProfileMode.CUSTOM,
                presetId = "oneplus_13",
                brand = "OnePlus",
                manufacturer = "OnePlus",
                model = "PJZ110",
                device = "OP5D0DL1",
                productName = "PJZ110",
                board = "sun",
                hardware = "qcom",
                socManufacturer = "QTI",
                socModel = "SM8750",
                buildId = "AP3A.240617.008",
                buildDisplayId = "PJZ110_15.0.0.405(CN01)",
                buildIncremental = "U.1c8a1b1_2-1",
                buildFingerprint = "OnePlus/PJZ110/OP5D0DL1:13/AP3A.240617.008/U.1c8a1b1_2-1:user/release-keys",
                securityPatch = "2026-02-01",
                timezone = "Asia/Shanghai",
                locale = "zh-CN",
                carrierName = "中国电信",
                operatorNumeric = "46011",
                simCountryIso = "cn",
                networkType = "NR",
            ),
        ),
        DevicePreset(
            id = "vivo_x200",
            label = "vivo X200 Pro",
            summary = "vivo V2405A · Dimensity 9400 · 中国移动",
            profile = DeviceEnvironmentProfile(
                mode = DeviceProfileMode.CUSTOM,
                presetId = "vivo_x200",
                brand = "vivo",
                manufacturer = "vivo",
                model = "V2405A",
                device = "PD2405",
                productName = "PD2405",
                board = "k6991v1_64",
                hardware = "mt6991",
                socManufacturer = "Mediatek",
                socModel = "MT6991",
                buildId = "AP3A.240905.015",
                buildDisplayId = "PD2405_A_15.0.14.21.W10",
                buildIncremental = "compiler02011820",
                buildFingerprint = "vivo/PD2405/PD2405:13/AP3A.240905.015/compiler02011820:user/release-keys",
                securityPatch = "2026-02-01",
                timezone = "Asia/Shanghai",
                locale = "zh-CN",
                carrierName = "中国移动",
                operatorNumeric = "46000",
                simCountryIso = "cn",
                networkType = "NR",
            ),
        ),
        DevicePreset(
            id = "pixel_9_pro",
            label = "Google Pixel 9 Pro",
            summary = "Google Pixel 9 Pro · Tensor G4",
            profile = DeviceEnvironmentProfile(
                mode = DeviceProfileMode.CUSTOM,
                presetId = "pixel_9_pro",
                brand = "google",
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
                networkType = "LTE",
            ),
        ),
        DevicePreset(
            id = "galaxy_s25",
            label = "Samsung Galaxy S25 Ultra",
            summary = "samsung SM-S9380 · Snapdragon 8 Elite",
            profile = DeviceEnvironmentProfile(
                mode = DeviceProfileMode.CUSTOM,
                presetId = "galaxy_s25",
                brand = "samsung",
                manufacturer = "samsung",
                model = "SM-S9380",
                device = "pa3q",
                productName = "pa3qzcx",
                board = "sun",
                hardware = "qcom",
                socManufacturer = "QTI",
                socModel = "SM8750",
                buildId = "AP3A.240905.015",
                buildDisplayId = "AP3A.240905.015.S9380ZCU1AYB3",
                buildIncremental = "S9380ZCU1AYB3",
                buildFingerprint = "samsung/pa3qzcx/pa3q:13/AP3A.240905.015/S9380ZCU1AYB3:user/release-keys",
                securityPatch = "2026-02-01",
                timezone = "Asia/Shanghai",
                locale = "zh-CN",
                carrierName = "中国联通",
                operatorNumeric = "46001",
                simCountryIso = "cn",
                networkType = "NR",
            ),
        ),
    )

    fun resolve(
        profile: DeviceEnvironmentProfile,
        hostSnapshot: ResolvedDeviceEnvironment,
    ): ResolvedDeviceEnvironment {
        if (profile.mode == DeviceProfileMode.MIRROR_HOST) {
            return hostSnapshot.copy(
                mirrorHostBattery = profile.mirrorHostBattery,
                customBatteryLevel = profile.customBatteryLevel.coerceIn(1, 100),
                customBatteryCharging = profile.customBatteryCharging,
                mirrorHostVibrator = profile.mirrorHostVibrator,
            )
        }
        val brand = profile.brand.trim().ifBlank { hostSnapshot.brand }
        val manufacturer = profile.manufacturer.trim().ifBlank { hostSnapshot.manufacturer }
        val model = profile.model.trim().ifBlank { hostSnapshot.model }
        val device = profile.device.trim().ifBlank { hostSnapshot.device }
        val productName = profile.productName.trim().ifBlank { device }
        val buildId = profile.buildId.trim().ifBlank { hostSnapshot.buildId }
        val buildInc = profile.buildIncremental.trim().ifBlank { hostSnapshot.buildIncremental }
        val fingerprint = profile.buildFingerprint.trim().ifBlank {
            "$brand/$productName/$device:13/$buildId/$buildInc:user/release-keys"
        }
        return ResolvedDeviceEnvironment(
            brand = brand,
            manufacturer = manufacturer,
            model = model,
            device = device,
            productName = productName,
            board = profile.board.trim().ifBlank { hostSnapshot.board },
            hardware = profile.hardware.trim().ifBlank { hostSnapshot.hardware },
            socManufacturer = profile.socManufacturer.trim().ifBlank { hostSnapshot.socManufacturer },
            socModel = profile.socModel.trim().ifBlank { hostSnapshot.socModel },
            buildId = buildId,
            buildDisplayId = profile.buildDisplayId.trim().ifBlank { buildId },
            buildIncremental = buildInc,
            buildFingerprint = fingerprint,
            securityPatch = profile.securityPatch.trim().ifBlank { hostSnapshot.securityPatch },
            buildType = "user",
            buildTags = "release-keys",
            timezone = profile.timezone.trim().ifBlank { hostSnapshot.timezone },
            locale = profile.locale.trim().ifBlank { hostSnapshot.locale },
            carrierName = profile.carrierName.trim().ifBlank { hostSnapshot.carrierName },
            operatorNumeric = profile.operatorNumeric.trim().ifBlank { hostSnapshot.operatorNumeric },
            simCountryIso = profile.simCountryIso.trim().ifBlank { hostSnapshot.simCountryIso },
            networkType = profile.networkType.trim().ifBlank { hostSnapshot.networkType },
            mirrorHostBattery = profile.mirrorHostBattery,
            customBatteryLevel = profile.customBatteryLevel.coerceIn(1, 100),
            customBatteryCharging = profile.customBatteryCharging,
            mirrorHostVibrator = profile.mirrorHostVibrator,
        )
    }
}
