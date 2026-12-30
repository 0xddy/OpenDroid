package io.opendroid.bridge.android

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import io.opendroid.engine.api.BatterySnapshot

/**
 * Host BatteryManager mirror supplying real battery percentage, charging state, voltage,
 * temperature, and technology to guest AIDL IHealth/default HAL.
 */
class AndroidBatterySource(private val context: Context) {
    fun readLiveSnapshot(): BatterySnapshot {
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return BatterySnapshot()

        val rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 82)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val pct = ((rawLevel * 100) / scale).coerceIn(1, 100)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val ac = (plugged and BatteryManager.BATTERY_PLUGGED_AC) != 0
        val usb = (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0
        val wireless = (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
        val health = intent.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_GOOD)
        val present = intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)
        val voltage = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 4050).let { if (it > 10_000) it / 1000 else it }
        val temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 310)
        val tech = intent.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY)?.takeIf { it.isNotBlank() } ?: "Li-poly"

        val bm = runCatching { context.getSystemService(BatteryManager::class.java) }.getOrNull()
        val chargeCounter = runCatching {
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.takeIf { it > 0 }
        }.getOrNull() ?: (pct * 45_000)
        val currentNow = runCatching {
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)?.takeIf { it != Int.MIN_VALUE && it != 0 }
        }.getOrNull() ?: if (ac || usb || wireless) 850_000 else -240_000

        return BatterySnapshot(
            acOnline = ac,
            usbOnline = usb,
            wirelessOnline = wireless,
            status = status.coerceIn(1, 5),
            health = health.coerceIn(1, 7),
            present = present,
            level = pct,
            voltageMv = voltage.coerceIn(3000, 4600),
            temperatureTenthsC = temp.coerceIn(50, 650),
            chargeCounterUah = chargeCounter,
            currentNowUa = currentNow,
            technology = tech,
        )
    }
}

/**
 * Host VibratorManager / Vibrator sink forwarding guest AIDL IVibrator/default haptics cleanly.
 */
class AndroidVibratorSink(private val context: Context) {
    private fun vibrator(): Vibrator? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }
    }.getOrNull()

    fun handleCommand(action: String, durationMs: Int, amplitude: Int, effectId: Int) {
        val vib = vibrator() ?: return
        if (!vib.hasVibrator()) return
        runCatching {
            when (action) {
                "off" -> vib.cancel()
                "perform" -> {
                    val predefined = when (effectId) {
                        0 -> VibrationEffect.EFFECT_CLICK
                        1 -> VibrationEffect.EFFECT_DOUBLE_CLICK
                        2 -> VibrationEffect.EFFECT_TICK
                        5 -> VibrationEffect.EFFECT_HEAVY_CLICK
                        else -> VibrationEffect.EFFECT_CLICK
                    }
                    vib.vibrate(VibrationEffect.createPredefined(predefined))
                }
                else -> {
                    val ms = durationMs.coerceIn(5, 5000).toLong()
                    val amp = if (vib.hasAmplitudeControl()) amplitude.coerceIn(1, 255) else VibrationEffect.DEFAULT_AMPLITUDE
                    vib.vibrate(VibrationEffect.createOneShot(ms, amp))
                }
            }
        }
    }
}
