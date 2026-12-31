package io.opendroid.app

import android.content.Context
import android.os.Build
import android.provider.Settings
import java.util.concurrent.TimeUnit

internal const val PHANTOM_FLAG = "settings_enable_monitor_phantom_procs"

internal enum class ProcessLimit { UNRESTRICTED, MONITORED, DEFAULT, UNKNOWN }

internal data class HostLaunchCheck(val needsLimit: Boolean, val needsKernelInfo: Boolean) {
    val ready get() = !needsLimit && !needsKernelInfo
}

// A raised cap leaves monitoring enabled. Neither setting proves that the
// kernel snapshot required by Android 16 is still current.
internal fun ProcessLimit.checkLaunch(
    guestApi: Int?, verifiedLimit: Boolean = false, kernelCurrent: () -> Boolean,
): HostLaunchCheck = HostLaunchCheck(
    needsLimit = this != ProcessLimit.UNRESTRICTED && !verifiedLimit,
    needsKernelInfo = (guestApi ?: 0) >= 36 && !kernelCurrent(),
)

// Android FeatureFlagUtils checks a nonempty Global value *before* the
// developer-options property. A missing flag has a platform default.
internal fun processLimit(sdk: Int, global: String?, property: String?): ProcessLimit {
    if (sdk < 31) return ProcessLimit.UNRESTRICTED
    val value = global?.takeIf { it.isNotBlank() } ?: property
    return when (value?.trim()?.lowercase()) {
        "false", "0" -> ProcessLimit.UNRESTRICTED
        "true", "1" -> ProcessLimit.MONITORED
        "" -> ProcessLimit.DEFAULT
        else -> ProcessLimit.UNKNOWN
    }
}

// Called on IO. Avoid hidden API reflection, bound the child lifetime, and
// never issue a settings write from the app.
internal fun Context.readProcessLimit(): ProcessLimit {
    val sdk = Build.VERSION.SDK_INT
    if (sdk < 31) return ProcessLimit.UNRESTRICTED
    val global = runCatching { Settings.Global.getString(contentResolver, PHANTOM_FLAG) }
    if (global.isFailure) return ProcessLimit.UNKNOWN
    val property = if (global.getOrNull().isNullOrBlank() && sdk >= 34) {
        runCatching {
            val child = ProcessBuilder("/system/bin/getprop", "persist.sys.fflag.override.$PHANTOM_FLAG").start()
            try {
                if (child.waitFor(1, TimeUnit.SECONDS) && child.exitValue() == 0) {
                    child.inputStream.bufferedReader().use { it.readText().trim() }
                } else null
            } finally {
                if (child.isAlive) child.destroyForcibly()
            }
        }.getOrNull()
    } else ""
    return processLimit(sdk, global.getOrNull(), property)
}
