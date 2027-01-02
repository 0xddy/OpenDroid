package io.opendroid.runtime

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import io.opendroid.engine.wayondroid.WayondroidHostProbe
import io.opendroid.image.HostImageEnvironment
import io.opendroid.image.ImageCompatibility
import io.opendroid.instance.SanitizedDiagnosticHostInfo
import java.io.File

data class HostCompatibilityReport(
    val deviceModel: String,
    val androidRelease: String,
    val androidBuild: String,
    val apiLevel: Int,
    val supportedAbis: List<String>,
    val pageSizeBytes: Int,
    val freeStorageBytes: Long,
    val missingBinaries: List<String>,
    val nativeLoaded: Boolean,
    val hostProbeSummary: String,
    val totalRamMb: Int = 4096,
) {
    val hasSupportedPageSize: Boolean get() = pageSizeBytes in ImageCompatibility.supportedPageSizes
    val isCompatible: Boolean
        get() = "arm64-v8a" in supportedAbis &&
            hasSupportedPageSize &&
            missingBinaries.isEmpty() &&
            nativeLoaded
}

/**
 * Probes host Android hardware/page-size/storage/native-library readiness for image compatibility
 * checks and sanitized diagnostics.
 */
internal class HostDeviceProbe(
    private val appContext: Context,
    private val instancesDir: File,
    private val config: RuntimeConfig,
) {
    fun currentHostImageEnvironment(): HostImageEnvironment {
        val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE).toInt() }.getOrDefault(0)
        val freeBytes = runCatching { StatFs(instancesDir.absolutePath).availableBytes }.getOrDefault(0L)
        return HostImageEnvironment(
            supportedAbis = Build.SUPPORTED_ABIS.toSet(),
            pageSizeBytes = pageSize,
            freeStorageBytes = freeBytes,
        )
    }

    fun hostCompatibilityReport(): HostCompatibilityReport {
        val env = currentHostImageEnvironment()
        val missing = WayondroidHostProbe.verifyRequiredBinaries(appContext.applicationInfo.nativeLibraryDir)
        return HostCompatibilityReport(
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            androidRelease = Build.VERSION.RELEASE,
            androidBuild = Build.DISPLAY,
            apiLevel = Build.VERSION.SDK_INT,
            supportedAbis = Build.SUPPORTED_ABIS.toList(),
            pageSizeBytes = env.pageSizeBytes,
            freeStorageBytes = env.freeStorageBytes,
            missingBinaries = missing,
            nativeLoaded = WayondroidHostProbe.isNativeLoaded,
            hostProbeSummary = WayondroidHostProbe.hostProbeText(),
            totalRamMb = readHostTotalRamMb(),
        )
    }

    fun hostDiagnosticInfo(): SanitizedDiagnosticHostInfo {
        val report = hostCompatibilityReport()
        return SanitizedDiagnosticHostInfo(
            appVersion = config.appVersionName,
            versionCode = config.appVersionCode,
            deviceModel = report.deviceModel,
            androidRelease = report.androidRelease,
            androidBuild = report.androidBuild,
            apiLevel = report.apiLevel,
            pageSizeKb = report.pageSizeBytes / 1024,
            supportedAbis = report.supportedAbis,
            freeStorageMb = report.freeStorageBytes / (1024L * 1024L),
        )
    }

    private fun readHostTotalRamMb(): Int {
        val am = appContext.getSystemService(ActivityManager::class.java)
        if (am != null) {
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            val mb = (info.totalMem / (1024L * 1024L)).toInt()
            if (mb >= 512) return mb
        }
        val procKb = runCatching {
            File("/proc/meminfo").useLines { lines ->
                lines.firstOrNull { it.startsWith("MemTotal:") }
                    ?.let { Regex("""\d+""").find(it)?.value?.toLongOrNull() }
            }
        }.getOrNull()
        if (procKb != null && procKb >= 512L * 1024L) {
            return (procKb / 1024L).toInt()
        }
        return 4096
    }
}
