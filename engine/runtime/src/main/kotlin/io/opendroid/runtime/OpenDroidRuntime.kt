package io.opendroid.runtime

import io.opendroid.engine.api.CompletionRuntime
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import android.view.Surface
import io.opendroid.bridge.android.AndroidBatterySource
import io.opendroid.bridge.android.AndroidCamera2Source
import io.opendroid.bridge.android.AndroidLocationSource
import io.opendroid.bridge.android.AndroidMicrophoneSource
import io.opendroid.bridge.android.AndroidMotionSensorSource
import io.opendroid.bridge.android.AndroidVibratorSink
import io.opendroid.bridge.android.CompositeHardwareBroker
import io.opendroid.bridge.android.HardwareBridgeServer
import io.opendroid.bridge.android.HostDeviceProfileReader
import io.opendroid.bridge.location.NoOpLocationGuestSink
import io.opendroid.engine.api.BatterySnapshot
import io.opendroid.engine.api.ContainerEngine
import io.opendroid.engine.api.DisplayStats
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.wayondroid.WayondroidDisplayBinding
import io.opendroid.engine.wayondroid.WayondroidEngine
import io.opendroid.engine.wayondroid.WayondroidHostProbe
import io.opendroid.engine.wayondroid.WayondroidRuntimeConfig
import io.opendroid.guest.GappsOverlayInstaller
import io.opendroid.guest.GuestOverlayProvisioner
import io.opendroid.guest.GuestPackageIdentityResolver
import io.opendroid.image.DefaultImageManager
import io.opendroid.image.HostImageEnvironment
import io.opendroid.image.ImageCompatibility
import io.opendroid.image.supportsPageSize
import io.opendroid.instance.DefaultInstanceController
import io.opendroid.instance.DeviceEnvironmentProfile
import io.opendroid.instance.InstanceCommand
import io.opendroid.instance.InstanceController
import io.opendroid.instance.InstanceState
import io.opendroid.instance.ResolvedDeviceEnvironment
import io.opendroid.instance.SanitizedDiagnosticHostInfo
import io.opendroid.instance.health.ContainerHealthSnapshot
import io.opendroid.instance.health.ContainerIncident
import io.opendroid.permission.PermissionPolicyManager
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Neutral display connector abstraction consumed by the UI layer so Compose screens
 * never import engine-specific classes directly.
 */
interface DisplaySession {
    suspend fun awaitOpen(bufferPath: String, refreshHz: Int): Boolean
    suspend fun awaitFirstDraw()
    fun attachSurface(surface: Surface)
    fun detachSurface()
    fun onNextFrame(callback: Runnable): Boolean
    fun pollStats(): DisplayStats
    fun close()
}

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

data class RuntimeConfig(
    val instancesDir: File,
    val debugSocketPath: String?,
    val appVersionName: String,
    val appVersionCode: Int,
)

data class GappsPackageSummary(
    val valid: Boolean,
    val fileName: String,
    val sizeBytes: Long,
    val apkCount: Int,
    val permissionXmlCount: Int,
    val hasPlayStore: Boolean,
    val hasPlayServices: Boolean,
    val hasGsf: Boolean,
    val reason: String = "",
    val apiLevel: Int? = null,
)

/** Keep malformed arrays ineligible. Only an absent field has the legacy 4 KB default. */
private fun org.json.JSONObject.declaredPageSizes(): List<Int> {
    if (!has("pageSizes")) return listOf(ImageCompatibility.PAGE_4K)
    val pages = optJSONArray("pageSizes") ?: return emptyList()
    return List(pages.length()) { pages.opt(it) as? Int ?: return emptyList() }
}

data class BundledRomInfo(
    val id: String,
    val fileName: String,
    val displayName: String,
    val androidVersion: String,
    val apiLevel: Int,
    val pageSizes: List<Int>,
    val description: String = "",
    val assetPath: String,
    val sizeBytes: Long,
    val unpackedBytes: Long,
    val sha256: String = "",
) {
    val assetUri: String get() = "${DefaultImageManager.ASSET_URI_PREFIX}$assetPath"
    val title: String get() = fileName.removeSuffix(".vrom")
    val includesGapps: Boolean
        get() = listOf(fileName, displayName, description).any { it.contains("gapps", ignoreCase = true) }

    fun supportsPageSize(hostPageSize: Int): Boolean = pageSizes.supportsPageSize(hostPageSize)
}

data class BundledGappsInfo(
    val apiLevel: Int,
    val androidVersion: String,
    val title: String,
    val assetPath: String,
    val sizeBytes: Long,
) {
    val assetUri: String get() = "${GappsOverlayInstaller.ASSET_URI_PREFIX}$assetPath"
}

data class BundledAddonsInfo(
    val roms: List<BundledRomInfo> = emptyList(),
    val gappsByApi: Map<Int, BundledGappsInfo> = emptyMap(),
    val lsposedBundled: Boolean = false,
    val lsposedVersion: String = "",
    val lsposedSizeBytes: Long = 0L,
    val auroraStoreBundled: Boolean = false,
    val auroraStoreVersion: String = "",
    val auroraStoreAssetUri: String = "",
    val auroraStoreSizeBytes: Long = 0L,
) {
    fun gappsFor(apiLevel: Int): BundledGappsInfo? = gappsByApi[apiLevel]
    fun romsFor(apiLevel: Int): List<BundledRomInfo> = roms.filter { it.apiLevel == apiLevel }
}

/**
 * Single orchestration facade encapsulating the concrete container engine (`:engine:wayondroid`),
 * zero-fingerprint guest HAL provisioner (`:engine:guest-hals`), Android host hardware drivers &
 * loopback bridge (`:bridge:android`), and instance/permission managers.
 *
 * The `:app` module interacts exclusively with [OpenDroidRuntime] and pure domain interfaces so
 * swapping or upgrading the underlying container engine requires zero changes in UI or ViewModel code.
 */
class OpenDroidRuntime(
    context: Context,
    private val config: RuntimeConfig,
    val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
) {
    private val appContext: Context = context.applicationContext
    val instancesDir: File = config.instancesDir.apply { mkdirs() }
    val permissions: PermissionPolicyManager = PermissionPolicyManager()

    private val completions = CompletionRuntime(scope)
    private val cameraSource = AndroidCamera2Source(appContext, completions)
    private val batterySource = AndroidBatterySource(appContext)
    private val vibratorSink = AndroidVibratorSink(appContext)
    private val hostProfileReader = HostDeviceProfileReader(appContext)
    private val overlayProvisioner = GuestOverlayProvisioner(appContext.assets)

    private val engine: ContainerEngine
    private val hardwareBroker: CompositeHardwareBroker
    private val hardwareBridgeServer: HardwareBridgeServer
    private val rootAuthorizer: RootAuthorizationCoordinator
    private val currentMediaStatus = MutableStateFlow<GuestMediaStatus?>(null)
    val mediaStatus = currentMediaStatus.asStateFlow()
    val healthMonitor: ContainerHealthMonitor
    private val postBootAppliedRuns = ConcurrentHashMap.newKeySet<String>()

    val controller: InstanceController

    val pendingRootApproval: StateFlow<PendingRootApproval?>
        get() = rootAuthorizer.pendingApproval

    init {
        engine = WayondroidEngine(
            completions = completions,
            runtimeConfig = WayondroidRuntimeConfig(
                instancesBaseDir = instancesDir.absolutePath,
                nativeLibraryDir = appContext.applicationInfo.nativeLibraryDir,
                debugSocketPath = config.debugSocketPath,
            ),
            scope = scope,
            verifyGuestGraphics = { id, run ->
                val status = controller.readMediaStatus(id.value, run.value)
                if (controller.observe(id.value).value.activeRunId == run.value) currentMediaStatus.value = status
                status.graphicsError
            },
            beforeStartOverlay = { id, instanceDir ->
                ImageCompatibility.verifyGuestElf(instanceDir, currentHostImageEnvironment().pageSizeBytes)
                val instState = controller.observe(id.value).value
                overlayProvisioner.apply(
                    instanceDir = instanceDir,
                    apiLevel = checkNotNull(instState.metadata).apiLevel,
                    containerRootEnabled = permissions.isContainerRootEnabled(id),
                    hostLenses = cameraSource.enumerateLenses(),
                    hostSensors = hostProfileReader.enumerateHostSensors(),
                    environment = hostProfileReader.resolveFor(instState.environmentProfile),
                    googleServicesEnabled = instState.systemAddons.googleServicesEnabled,
                    gappsArchivePath = instState.systemAddons.gappsArchivePath,
                    lsposedEnabled = instState.systemAddons.lsposedEnabled,
                )
            },
        )

        hardwareBroker = CompositeHardwareBroker(
            permissions = permissions,
            locationSource = AndroidLocationSource(appContext),
            // Native AIDL android.hardware.gnss.IGnss/default delivers non-mock hardware GPS fixes
            // directly from HardwareBridgeServer; never inject a mock test-provider via shell.
            locationGuestSink = NoOpLocationGuestSink,
            sensorSource = AndroidMotionSensorSource(appContext),
            cameraSource = cameraSource,
            micSource = AndroidMicrophoneSource(appContext),
            scope = scope,
        )

        controller = DefaultInstanceController(
            engine = engine,
            imageManager = DefaultImageManager(openAsset = { rel -> appContext.assets.open(rel) }),
            permissions = permissions,
            hardwareBroker = hardwareBroker,
            instancesRootDir = instancesDir,
            hostEnvironmentProvider = ::currentHostImageEnvironment,
            scope = scope,
        )

        rootAuthorizer = RootAuthorizationCoordinator(
            controller = controller,
            permissions = permissions,
            identityResolver = GuestPackageIdentityResolver(appContext),
            instancesDir = instancesDir,
        )

        healthMonitor = ContainerHealthMonitor(
            completions = completions,
            context = appContext,
            controller = controller,
            instancesDir = instancesDir,
            scope = scope,
            engineSummaryProvider = {
                val caps = engine.capabilities()
                "${caps.engineName} ${caps.engineVersion} (${caps.engineCommitShort})"
            },
        )

        hardwareBridgeServer = HardwareBridgeServer(
            completions = completions,
            broker = hardwareBroker,
            instancesDir = instancesDir,
            scope = scope,
            rootAuthorizer = { instId, runId, callerUid, cmd ->
                rootAuthorizer.authorize(instId, runId, callerUid, cmd)
            },
            batteryProvider = { instId ->
                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                controller.observe(instId).map { it.environmentProfile }.distinctUntilChanged().flatMapLatest { profile ->
                    if (profile.mirrorHostBattery) {
                        batterySource.snapshots()
                    } else {
                        val lvl = profile.customBatteryLevel.coerceIn(1, 100)
                        flowOf(BatterySnapshot(
                            acOnline = profile.customBatteryCharging,
                            usbOnline = false,
                            wirelessOnline = false,
                            status = if (profile.customBatteryCharging) 2 else 3,
                            health = 2,
                            present = true,
                            level = lvl,
                            voltageMv = 3700 + lvl * 5,
                            temperatureTenthsC = 305,
                            chargeCounterUah = lvl * 48_000,
                            currentNowUa = if (profile.customBatteryCharging) 1_200_000 else -220_000,
                            technology = "Li-poly",
                        ))
                    }
                }
            },
            vibratorHandler = { instId, action, durationMs, amplitude, effectId ->
                val state = controller.observe(instId).value
                if (state.isActive &&
                    !permissions.isHardwarePausedForBackground(InstanceId(instId)) &&
                    state.environmentProfile.mirrorHostVibrator
                ) {
                    vibratorSink.handleCommand(action, durationMs, amplitude, effectId)
                }
            },
        )
    }

    fun start() {
        scope.launch {
            controller.loadExistingInstances()
        }
        healthMonitor.start()
        scope.launch {
            controller.observeAll().collect { list ->
                val running = list.firstOrNull { it.isActive }
                if (running != null) {
                    val runId = running.activeRunId
                    // Publish bridge descriptor only after bootCompleted so rootless/data is never created early.
                    if (runId != null && running.bootCompleted) {
                        val available = !running.hardwarePausedForBackground
                        hardwareBridgeServer.startForRun(
                            running.instanceId,
                            runId,
                            motionEnabled = available && running.hardwareShares.motionSensors,
                            locationEnabled = available && running.hardwareShares.location,
                        )
                        if (postBootAppliedRuns.add("${running.instanceId}:$runId")) {
                            scope.launch(Dispatchers.IO) {
                                applyPostBootAddons(running)
                            }
                        }
                    }
                } else {
                    rootAuthorizer.cancelAllPending()
                    hardwareBridgeServer.stop()
                }
            }
        }
    }

    fun decideRootApproval(requestId: String, scope: io.opendroid.permission.RootGrantScope) {
        rootAuthorizer.decide(requestId, scope)
    }

    fun observeHealth(instanceId: String): StateFlow<ContainerHealthSnapshot> =
        healthMonitor.observeHealth(instanceId)

    fun observeIncidents(instanceId: String): StateFlow<List<ContainerIncident>> =
        healthMonitor.observeIncidents(instanceId)

    fun recordUserInput(instanceId: String) {
        healthMonitor.recordUserInput(instanceId)
    }

    fun onHostTrimMemory(level: Int) {
        healthMonitor.onHostTrimMemory(level)
    }

    fun probeHealthNow(instanceId: String) {
        healthMonitor.probeNow(instanceId)
    }

    fun clearIncidents(instanceId: String) {
        healthMonitor.clearIncidents(instanceId)
    }

    fun buildHealthBugReportText(instanceId: String): String =
        healthMonitor.buildBugReportText(instanceId)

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

    val bundledAddons: BundledAddonsInfo by lazy { loadBundledAddonsInfo() }

    fun hasBundledGapps(apiLevel: Int): Boolean = bundledAddons.gappsFor(apiLevel) != null

    fun isValidBundledGappsUri(uri: String, apiLevel: Int): Boolean {
        val expected = bundledAddons.gappsFor(apiLevel)?.assetUri ?: return false
        return uri == expected
    }

    private fun loadBundledAddonsInfo(): BundledAddonsInfo {
        val bundledRoms = mutableListOf<BundledRomInfo>()
        val gappsMap = linkedMapOf<Int, BundledGappsInfo>()
        var lsposedBundled = false
        var lsposedVersion = "Vector v2.2"
        var lsposedSize = 0L
        var auroraBundled = false
        var auroraVersion = "4.8.6"
        var auroraUri = ""
        var auroraSize = 0L

        val manifestText = runCatching {
            appContext.assets.open("addons/manifest.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()
        if (!manifestText.isNullOrBlank()) {
            runCatching {
                val root = org.json.JSONObject(manifestText)
                val romsArr = root.optJSONArray("roms")
                if (romsArr != null) {
                    for (i in 0 until romsArr.length()) {
                        val obj = romsArr.getJSONObject(i)
                        val api = obj.optInt("apiLevel", -1)
                        val path = obj.optString("assetPath", "")
                        val fileName = obj.optString("fileName", path.substringAfterLast('/'))
                        if (api in 33..37 && path.isNotBlank() && assetExists(path)) {
                            bundledRoms.add(
                                BundledRomInfo(
                                    id = obj.optString("id", "bundled_api$api"),
                                    fileName = fileName,
                                    displayName = obj.optString("displayName", fileName.removeSuffix(".vrom")),
                                    androidVersion = obj.optString("androidVersion", (api - 20).toString()),
                                    apiLevel = api,
                                    pageSizes = obj.declaredPageSizes(),
                                    description = obj.optString("description", ""),
                                    assetPath = path,
                                    sizeBytes = obj.optLong("sizeBytes", 0L),
                                    unpackedBytes = obj.optLong("unpackedBytes", 0L),
                                    sha256 = obj.optString("sha256", ""),
                                ),
                            )
                        }
                    }
                }
                val gappsArr = root.optJSONArray("gapps")
                if (gappsArr != null) {
                    for (i in 0 until gappsArr.length()) {
                        val obj = gappsArr.getJSONObject(i)
                        val api = obj.optInt("apiLevel", -1)
                        val path = obj.optString("assetPath", "")
                        if (api > 0 && path.isNotBlank() && assetExists(path)) {
                            gappsMap[api] = BundledGappsInfo(
                                apiLevel = api,
                                androidVersion = obj.optString("androidVersion", (api - 20).toString()),
                                title = obj.optString("title", "Google Play 核心包 · Android ${api - 20}"),
                                assetPath = path,
                                sizeBytes = obj.optLong("sizeBytes", 0L),
                            )
                        }
                    }
                }
                val lsp = root.optJSONObject("lsposed")
                if (lsp != null && assetExists(LSPOSED_DAEMON_ASSET) && assetExists(LSPOSED_ZYGISK_ASSET)) {
                    lsposedBundled = true
                    val rawVer = lsp.optString("version", "v2.2").substringBefore(" (").trim()
                    lsposedVersion = if (rawVer.startsWith("Vector", ignoreCase = true)) rawVer else "Vector $rawVer"
                    lsposedSize = lsp.optLong("totalBytes", 0L)
                }
                val appsArr = root.optJSONArray("apps")
                if (appsArr != null) {
                    for (i in 0 until appsArr.length()) {
                        val obj = appsArr.getJSONObject(i)
                        if (obj.optString("id") == "app_aurora_store") {
                            val path = obj.optString("assetPath", AURORA_ASSET_PATH)
                            if (assetExists(path)) {
                                auroraBundled = true
                                auroraVersion = obj.optString("version", "4.8.6")
                                auroraUri = "${GappsOverlayInstaller.ASSET_URI_PREFIX}$path"
                                auroraSize = obj.optLong("sizeBytes", 0L)
                            }
                        }
                    }
                }
            }
        } else {
            // Direct asset probing fallback if manifest.json is absent.
            for (api in listOf(33, 36)) {
                val path = GappsOverlayInstaller.bundledAssetPathFor(api)
                if (assetExists(path)) {
                    gappsMap[api] = BundledGappsInfo(
                        apiLevel = api,
                        androidVersion = (api - 20).toString(),
                        title = "Google Play 核心包 · Android ${api - 20}",
                        assetPath = path,
                        sizeBytes = 0L,
                    )
                }
            }
            lsposedBundled = assetExists(LSPOSED_DAEMON_ASSET) && assetExists(LSPOSED_ZYGISK_ASSET)
            if (assetExists(AURORA_ASSET_PATH)) {
                auroraBundled = true
                auroraUri = "${GappsOverlayInstaller.ASSET_URI_PREFIX}$AURORA_ASSET_PATH"
            }
        }
        return BundledAddonsInfo(
            roms = bundledRoms,
            gappsByApi = gappsMap,
            lsposedBundled = lsposedBundled,
            lsposedVersion = lsposedVersion,
            lsposedSizeBytes = lsposedSize,
            auroraStoreBundled = auroraBundled,
            auroraStoreVersion = auroraVersion,
            auroraStoreAssetUri = auroraUri,
            auroraStoreSizeBytes = auroraSize,
        )
    }

    private fun assetExists(assetPath: String): Boolean =
        runCatching { appContext.assets.open(assetPath).use { true } }.getOrDefault(false)

    private fun stageAssetToTempFile(assetPath: String, prefix: String): File? {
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
        // 1. Direct host-side read from guest gservices.db (zero exec overhead).
        val dbFile = File(instancesDir, "$instanceId/rootless/data/data/com.google.android.gsf/databases/gservices.db")
        if (dbFile.isFile && dbFile.canRead()) {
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

    private suspend fun applyPostBootAddons(running: InstanceState) {
        val instanceId = running.instanceId
        val addons = running.systemAddons
        if (hasGmsPresent(instanceId)) {
            runCatching { syncGoogleServicesLive(instanceId, addons.googleServicesEnabled) }
        }

        val pendingPaths = buildList {
            if (addons.lsposedEnabled && assetExists(LSPOSED_MANAGER_ASSET)) {
                add("${GappsOverlayInstaller.ASSET_URI_PREFIX}$LSPOSED_MANAGER_ASSET")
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

    private fun parseHostApkPackageName(apkFile: File): String? = runCatching {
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
        const val LSPOSED_DAEMON_ASSET = "addons/lsposed/daemon.apk"
        const val LSPOSED_MANAGER_ASSET = "addons/lsposed/manager.apk"
        const val LSPOSED_ZYGISK_ASSET = "addons/lsposed/libvector_zygisk.so"
        const val AURORA_ASSET_PATH = "addons/apps/AuroraStore.apk"

        private val GMS_PACKAGES = listOf(
            "com.google.android.gsf",
            "com.google.android.gsf.login",
            "com.google.android.gms",
            "com.android.vending",
        )
    }

    fun captureHostEnvironment(): ResolvedDeviceEnvironment = hostProfileReader.captureHostEnvironment()

    fun resolveEnvironment(profile: DeviceEnvironmentProfile): ResolvedDeviceEnvironment =
        hostProfileReader.resolveFor(profile)

    val hardwareMetricEvents get() = hardwareBroker.metricEvents

    fun hostSensorCount(): Int = hostProfileReader.enumerateHostSensors().size

    fun createDisplaySession(): DisplaySession {
        val binding = WayondroidDisplayBinding(completions)
        return object : DisplaySession {
            override suspend fun awaitOpen(bufferPath: String, refreshHz: Int) = binding.awaitOpen(bufferPath, refreshHz)
            override suspend fun awaitFirstDraw() = binding.awaitFirstDraw()
            override fun attachSurface(surface: Surface) = binding.attachSurface(surface)
            override fun detachSurface() = binding.detachSurface()
            override fun onNextFrame(callback: Runnable) = binding.onNextFrame(callback)
            override fun pollStats(): DisplayStats = binding.pollStats()
            override fun close() = binding.close()
        }
    }

    fun currentHostImageEnvironment(): HostImageEnvironment {
        val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE).toInt() }.getOrDefault(0)
        val freeBytes = runCatching { StatFs(instancesDir.absolutePath).availableBytes }.getOrDefault(0L)
        return HostImageEnvironment(
            supportedAbis = Build.SUPPORTED_ABIS.toSet(),
            pageSizeBytes = pageSize,
            freeStorageBytes = freeBytes,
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
}
