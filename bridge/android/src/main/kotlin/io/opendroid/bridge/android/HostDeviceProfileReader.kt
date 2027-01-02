package io.opendroid.bridge.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import io.opendroid.engine.api.DeviceEnvironmentProfile
import io.opendroid.engine.api.DeviceProfilePresets
import io.opendroid.engine.api.HostSensorDescriptor
import io.opendroid.engine.api.ResolvedDeviceEnvironment
import java.util.Locale
import java.util.TimeZone

/**
 * Captures the real host Android device's identity, locale/timezone, carrier metadata, and
 * hardware sensor list so OpenDroid containers match the host seamlessly by default without
 * exposing any container/emulator/Waydroid/OpenDroid markers.
 */
class HostDeviceProfileReader(private val context: Context) {

    fun captureHostEnvironment(): ResolvedDeviceEnvironment {
        val brand = sanitizeToken(Build.BRAND, "Android")
        val manufacturer = sanitizeToken(Build.MANUFACTURER, brand)
        val model = sanitizeToken(Build.MODEL, "Smartphone")
        val device = sanitizeToken(Build.DEVICE, "phone")
        val productName = sanitizeToken(Build.PRODUCT, device)
        val board = sanitizeToken(Build.BOARD, device)
        val hardware = sanitizeToken(Build.HARDWARE, board)
        val socMfg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            sanitizeToken(Build.SOC_MANUFACTURER, manufacturer)
        } else {
            manufacturer
        }
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            sanitizeToken(Build.SOC_MODEL, board)
        } else {
            board
        }
        val buildId = sanitizeToken(Build.ID, "TQ3A.230901.001")
        val buildInc = sanitizeToken(Build.VERSION.INCREMENTAL, "10750268")
        val securityPatch = Build.VERSION.SECURITY_PATCH?.takeIf { it.isNotBlank() } ?: "2026-02-01"

        // Normalize fingerprint to user/release-keys while keeping host brand/product/device/id.
        val rawFp = Build.FINGERPRINT.orEmpty()
        val fingerprint = if (rawFp.contains('/') && !rawFp.contains("test-keys", ignoreCase = true) &&
            !rawFp.contains("userdebug", ignoreCase = true) && !rawFp.contains("waydroid", ignoreCase = true)
        ) {
            rawFp
        } else {
            "$brand/$productName/$device:13/$buildId/$buildInc:user/release-keys"
        }
        val displayId = Build.DISPLAY
            ?.takeIf { it.isNotBlank() && !it.contains("test-keys", ignoreCase = true) && !it.contains("userdebug", ignoreCase = true) }
            ?: buildId

        val tm = runCatching { context.getSystemService(TelephonyManager::class.java) }.getOrNull()
        val carrierName = runCatching { tm?.networkOperatorName?.takeIf { it.isNotBlank() } }.getOrNull() ?: "中国移动"
        val operatorNumeric = runCatching { tm?.networkOperator?.takeIf { it.length >= 5 } }.getOrNull() ?: "46000"
        val simCountry = runCatching { tm?.simCountryIso?.takeIf { it.isNotBlank() } }.getOrNull()
            ?: runCatching { tm?.networkCountryIso?.takeIf { it.isNotBlank() } }.getOrNull()
            ?: Locale.getDefault().country.lowercase(Locale.ROOT).ifBlank { "cn" }

        val tz = TimeZone.getDefault().id.takeIf { it.isNotBlank() } ?: "Asia/Shanghai"
        val localeTag = Locale.getDefault().toLanguageTag().takeIf { it.isNotBlank() } ?: "zh-CN"

        return ResolvedDeviceEnvironment(
            brand = brand,
            manufacturer = manufacturer,
            model = model,
            device = device,
            productName = productName,
            board = board,
            hardware = hardware,
            socManufacturer = socMfg,
            socModel = socModel,
            buildId = buildId,
            buildDisplayId = displayId,
            buildIncremental = buildInc,
            buildFingerprint = fingerprint,
            securityPatch = securityPatch,
            buildType = "user",
            buildTags = "release-keys",
            timezone = tz,
            locale = localeTag,
            carrierName = carrierName,
            operatorNumeric = operatorNumeric,
            simCountryIso = simCountry,
            networkType = "LTE",
            mirrorHostBattery = true,
            customBatteryLevel = 82,
            customBatteryCharging = false,
            mirrorHostVibrator = true,
        )
    }

    fun resolveFor(profile: DeviceEnvironmentProfile): ResolvedDeviceEnvironment =
        DeviceProfilePresets.resolve(profile, captureHostEnvironment())

    /**
     * Enumerates all supported standard host sensors with their authentic hardware name, vendor,
     * range, resolution, power, and delay limits — zero synthetic container names.
     */
    fun enumerateHostSensors(): List<HostSensorDescriptor> {
        val sm = context.getSystemService(SensorManager::class.java)
        val supportedTypes = listOf(
            Sensor.TYPE_ACCELEROMETER to "android.sensor.accelerometer",
            Sensor.TYPE_MAGNETIC_FIELD to "android.sensor.magnetic_field",
            Sensor.TYPE_GYROSCOPE to "android.sensor.gyroscope",
            Sensor.TYPE_LIGHT to "android.sensor.light",
            Sensor.TYPE_PRESSURE to "android.sensor.pressure",
            Sensor.TYPE_PROXIMITY to "android.sensor.proximity",
            Sensor.TYPE_GRAVITY to "android.sensor.gravity",
            Sensor.TYPE_LINEAR_ACCELERATION to "android.sensor.linear_acceleration",
            Sensor.TYPE_ROTATION_VECTOR to "android.sensor.rotation_vector",
            Sensor.TYPE_GAME_ROTATION_VECTOR to "android.sensor.game_rotation_vector",
            Sensor.TYPE_STEP_COUNTER to "android.sensor.step_counter",
            Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR to "android.sensor.geomagnetic_rotation_vector",
        )
        val hasActivityRecognition = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACTIVITY_RECOGNITION,
        ) == PackageManager.PERMISSION_GRANTED
        val out = mutableListOf<HostSensorDescriptor>()
        if (sm != null) {
            for ((type, defaultTypeStr) in supportedTypes) {
                if (type == Sensor.TYPE_STEP_COUNTER && !hasActivityRecognition) continue
                val s = sm.getDefaultSensor(type) ?: continue
                val cleanName = sanitizeSensorText(s.name, defaultNameFor(type))
                val cleanVendor = sanitizeSensorText(s.vendor, "QTI")
                val reportingFlags = when (s.reportingMode) {
                    Sensor.REPORTING_MODE_ON_CHANGE -> 2 // ON_CHANGE_MODE
                    Sensor.REPORTING_MODE_ONE_SHOT -> 4  // ONE_SHOT_MODE
                    else -> 0                             // CONTINUOUS_MODE
                }
                val minDelay = when {
                    s.minDelay > 0 -> s.minDelay.coerceAtLeast(10_000)
                    s.reportingMode == Sensor.REPORTING_MODE_ON_CHANGE -> 0
                    else -> 20_000
                }
                val maxDelay = s.maxDelay.takeIf { it > 0 } ?: 200_000
                out.add(
                    HostSensorDescriptor(
                        handle = type,
                        type = type,
                        typeString = s.stringType?.takeIf { it.isNotBlank() } ?: defaultTypeStr,
                        name = cleanName,
                        vendor = cleanVendor,
                        version = s.version.coerceAtLeast(1),
                        maxRange = s.maximumRange.takeIf { it > 0f } ?: 39.2266f,
                        resolution = s.resolution.takeIf { it > 0f } ?: 0.001f,
                        powerMa = s.power.takeIf { it >= 0f } ?: 0.25f,
                        minDelayUs = minDelay,
                        maxDelayUs = maxDelay,
                        flags = reportingFlags,
                    ),
                )
            }
        }
        if (out.isEmpty()) {
            out.add(
                HostSensorDescriptor(
                    handle = Sensor.TYPE_ACCELEROMETER,
                    type = Sensor.TYPE_ACCELEROMETER,
                    typeString = "android.sensor.accelerometer",
                    name = "BMI260 Accelerometer",
                    vendor = "Bosch",
                    maxRange = 39.2266f,
                    resolution = 0.00119f,
                    powerMa = 0.13f,
                    minDelayUs = 20_000,
                    maxDelayUs = 200_000,
                ),
            )
            out.add(
                HostSensorDescriptor(
                    handle = Sensor.TYPE_GYROSCOPE,
                    type = Sensor.TYPE_GYROSCOPE,
                    typeString = "android.sensor.gyroscope",
                    name = "BMI260 Gyroscope",
                    vendor = "Bosch",
                    maxRange = 34.9066f,
                    resolution = 0.00106f,
                    powerMa = 0.55f,
                    minDelayUs = 20_000,
                    maxDelayUs = 200_000,
                ),
            )
        }
        return out
    }

    private fun sanitizeToken(raw: String?, fallback: String): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals("unknown", ignoreCase = true)) return fallback
        return trimmed
    }

    private fun sanitizeSensorText(raw: String?, fallback: String): String {
        val trimmed = raw?.trim().orEmpty().replace('|', ' ').replace('\n', ' ').replace('\r', ' ')
        if (trimmed.isEmpty()) return fallback
        val lower = trimmed.lowercase(Locale.ROOT)
        if ("goldfish" in lower || "emulator" in lower || "ranchu" in lower || "waydroid" in lower || "opendroid" in lower) {
            return fallback
        }
        return trimmed
    }

    private fun defaultNameFor(type: Int): String = when (type) {
        Sensor.TYPE_ACCELEROMETER -> "BMI260 Accelerometer"
        Sensor.TYPE_MAGNETIC_FIELD -> "AK09918 Magnetometer"
        Sensor.TYPE_GYROSCOPE -> "BMI260 Gyroscope"
        Sensor.TYPE_LIGHT -> "TCS3701 Ambient Light Sensor"
        Sensor.TYPE_PRESSURE -> "BMP380 Barometer"
        Sensor.TYPE_PROXIMITY -> "TCS3701 Proximity Sensor"
        Sensor.TYPE_GRAVITY -> "Gravity Sensor"
        Sensor.TYPE_LINEAR_ACCELERATION -> "Linear Acceleration Sensor"
        Sensor.TYPE_ROTATION_VECTOR -> "Rotation Vector Sensor"
        Sensor.TYPE_GAME_ROTATION_VECTOR -> "Game Rotation Vector Sensor"
        Sensor.TYPE_STEP_COUNTER -> "Step Counter Sensor"
        Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> "Geomagnetic Rotation Vector Sensor"
        else -> "Sensor $type"
    }
}
