package io.opendroid.runtime

import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import io.opendroid.engine.api.ContainerEngine
import io.opendroid.engine.api.InstanceId
import io.opendroid.guest.GappsOverlayInstaller
import io.opendroid.instance.InstanceCommand
import io.opendroid.instance.InstanceController
import io.opendroid.instance.InstanceState
import java.io.File

/**
 * Manages live guest add-ons (GMS toggle, GSF Android ID lookup, post-boot APK auto-install,
 * and offline asset APK staging) behind the neutral [ContainerEngine] and [InstanceController] contracts.
 */
internal class GuestAddonService(
    private val appContext: Context,
    private val instancesDir: File,
    private val engine: ContainerEngine,
    private val controller: InstanceController,
) {
    fun inspectGappsArchive(zipFile: File): GappsPackageSummary {
        val info = GappsOverlayInstaller.inspectArchive(zipFile)
        return GappsPackageSummary(
            valid = info.valid,
            fileName = info.fileName,
            sizeBytes = info.sizeBytes,
            apkCount = info.apkCount,
            permissionXmlCount = info.permissionXmlCount,
            hasPlayStore = info.hasPlayStore,
            hasPlayServices = info.hasPlayServices,
            hasGsf = info.hasGsf,
            reason = info.reason,
            apiLevel = info.apiLevel,
        )
    }

    fun hasGmsPresent(instanceId: String): Boolean =
        GappsOverlayInstaller.hasGmsInRootfs(File(instancesDir, instanceId))

    fun stageAssetToTempFile(assetPath: String, prefix: String): File? {
        val tmp = File(appContext.cacheDir, "$prefix-${System.nanoTime()}.apk")
        return try {
            appContext.assets.open(assetPath).use { input ->
                tmp.outputStream().buffered(256 * 1024).use { output ->
                    input.copyTo(output, bufferSize = 256 * 1024)
                }
            }
            tmp
        } catch (_: Exception) {
            tmp.delete()
            null
        }
    }

    suspend fun syncGoogleServicesLive(instanceId: String, enabled: Boolean): Result<String> {
        val state = controller.observe(instanceId).value
        if (!state.isActive || !state.bootCompleted) {
            return Result.success("配置已保存，启动容器后自动生效")
        }
        if (!hasGmsPresent(instanceId)) {
            return Result.success("当前镜像未检测到 Google 服务文件，请先导入 MindTheGapps ZIP 或使用 GAPPS 版镜像")
        }
        val verb = if (enabled) "enable" else "disable-user --user 0"
        val cmd = buildString {
            append("pkgs=\"\$(pm list packages)\"; ")
            for (pkg in GMS_PACKAGES) {
                append("echo \"\$pkgs\" | grep -qx 'package:$pkg' && pm $verb $pkg >/dev/null 2>&1; ")
            }
            append("true")
        }
        val res = controller.execInGuest(instanceId, listOf("/system/bin/sh", "-c", cmd), timeoutMs = 25_000L)
        return if (res.exitCode == 0) {
            Result.success(if (enabled) "已在容器内启用 Google 服务与 Play 商店" else "已在容器内冻结 Google 服务")
        } else {
            Result.failure(IllegalStateException("切换 Google 服务状态失败：${res.error.ifBlank { res.output }}"))
        }
    }

    suspend fun readGsfAndroidId(instanceId: String): Result<String> {
        // 1. Direct host-side read via neutral ContainerEngine data-file resolution (zero exec overhead).
        val dbFile = engine.guestDataFile(InstanceId(instanceId), "data/com.google.android.gsf/databases/gservices.db")
        if (dbFile != null && dbFile.isFile && dbFile.canRead()) {
            val fromHostDb = runCatching {
                SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("SELECT value FROM main WHERE name = 'android_id' LIMIT 1", null).use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.takeIf { it.isNotEmpty() } else null
                    }
                }
            }.getOrNull()
            if (!fromHostDb.isNullOrBlank()) {
                return Result.success(fromHostDb)
            }
        }
        // 2. Fallback to live guest content provider query when running.
        val state = controller.observe(instanceId).value
        if (state.isActive && state.bootCompleted) {
            val res = controller.execInGuest(
                instanceId,
                listOf("/system/bin/sh", "-c", "content query --uri content://com.google.android.gsf.gservices --where \"name='android_id'\""),
                timeoutMs = 8_000L,
            )
            val m = Regex("""value=(\d+)""").find(res.output)
            if (m != null) {
                return Result.success(m.groupValues[1])
            }
        }
        return Result.failure(IllegalStateException("暂未读取到 GSF ID，请先开启 Google 服务并启动容器后再试"))
    }

    suspend fun applyPostBootAddons(running: InstanceState) {
        val instanceId = running.instanceId
        val addons = running.systemAddons
        if (hasGmsPresent(instanceId)) {
            runCatching { syncGoogleServicesLive(instanceId, addons.googleServicesEnabled) }
        }

        val pendingPaths = buildList {
            if (addons.lsposedEnabled && BundledAddonsCatalog.assetExists(appContext.assets, BundledAddonsCatalog.LSPOSED_MANAGER_ASSET)) {
                add("${GappsOverlayInstaller.ASSET_URI_PREFIX}${BundledAddonsCatalog.LSPOSED_MANAGER_ASSET}")
            }
            addAll(addons.autoInstallApkPaths)
        }
        if (pendingPaths.isEmpty()) return

        val installed = runCatching {
            val res = controller.execInGuest(instanceId, listOf("pm", "list", "packages", "-3"), timeoutMs = 15_000L)
            res.output.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("package:") }
                .map { it.removePrefix("package:").trim() }
                .toSet()
        }.getOrDefault(emptySet())

        for (rawPath in pendingPaths) {
            var tempStaged: File? = null
            try {
                val apk = if (rawPath.startsWith(GappsOverlayInstaller.ASSET_URI_PREFIX)) {
                    val assetRel = rawPath.removePrefix(GappsOverlayInstaller.ASSET_URI_PREFIX)
                    stageAssetToTempFile(assetRel, "bundled-apk")?.also { tempStaged = it } ?: continue
                } else {
                    File(rawPath).takeIf { it.isFile && it.canRead() } ?: continue
                }
                val pkg = parseHostApkPackageName(apk)
                if (pkg != null && pkg in installed) continue
                controller.submit(
                    InstanceCommand.InstallApk(
                        operationId = "autoinstall-${System.nanoTime()}",
                        instanceId = instanceId,
                        apkPath = apk.absolutePath,
                        expectedPackageName = pkg,
                    ),
                )
            } finally {
                tempStaged?.delete()
            }
        }
    }

    fun parseHostApkPackageName(apkFile: File): String? = runCatching {
        val pm = appContext.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
        }
        info?.packageName
    }.getOrNull()

    companion object {
        private val GMS_PACKAGES = listOf(
            "com.google.android.gsf",
            "com.google.android.gsf.login",
            "com.google.android.gms",
            "com.android.vending",
        )
    }
}
