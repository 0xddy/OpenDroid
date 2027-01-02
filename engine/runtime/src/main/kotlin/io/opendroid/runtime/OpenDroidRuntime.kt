package io.opendroid.runtime

import android.content.Context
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
import io.opendroid.engine.api.CompletionRuntime
import io.opendroid.engine.api.ContainerEngine
import io.opendroid.engine.api.DeviceEnvironmentProfile
import io.opendroid.engine.api.DisplayStats
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.ResolvedDeviceEnvironment
import io.opendroid.engine.wayondroid.WayondroidDisplayBinding
import io.opendroid.engine.wayondroid.WayondroidEngine
import io.opendroid.engine.wayondroid.WayondroidRuntimeConfig
import io.opendroid.guest.GuestOverlayProvisioner
import io.opendroid.guest.GuestPackageIdentityResolver
import io.opendroid.image.DefaultImageManager
import io.opendroid.image.HostImageEnvironment
import io.opendroid.image.ImageCompatibility
import io.opendroid.instance.DefaultInstanceController
import io.opendroid.instance.InstanceController
import io.opendroid.instance.SanitizedDiagnosticHostInfo
import io.opendroid.instance.health.ContainerHealthSnapshot
import io.opendroid.instance.health.ContainerIncident
import io.opendroid.permission.PermissionPolicyManager
import io.opendroid.permission.RootGrantScope
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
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

data class RuntimeConfig(
    val instancesDir: File,
    val debugSocketPath: String?,
    val appVersionName: String,
    val appVersionCode: Int,
)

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
    private val hostProbe = HostDeviceProbe(appContext, instancesDir, config)

    private val engine: ContainerEngine
    private val hardwareBroker: CompositeHardwareBroker
    private val hardwareBridgeServer: HardwareBridgeServer
    private val rootAuthorizer: RootAuthorizationCoordinator
    private val guestAddonService: GuestAddonService
    private val currentMediaStatus = MutableStateFlow<GuestMediaStatus?>(null)
    val mediaStatus = currentMediaStatus.asStateFlow()
    val healthMonitor: ContainerHealthMonitor
    private val postBootAppliedRuns = ConcurrentHashMap.newKeySet<String>()

    val controller: InstanceController

    val pendingRootApproval: StateFlow<PendingRootApproval?>
        get() = rootAuthorizer.pendingApproval

    val bundledAddons: BundledAddonsInfo by lazy { BundledAddonsCatalog.load(appContext.assets) }

    val hardwareMetricEvents get() = hardwareBroker.metricEvents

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
                ImageCompatibility.verifyGuestElf(instanceDir, hostProbe.currentHostImageEnvironment().pageSizeBytes)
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
            hostEnvironmentProvider = hostProbe::currentHostImageEnvironment,
            scope = scope,
        )

        guestAddonService = GuestAddonService(appContext, instancesDir, engine, controller)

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
                        flowOf(
                            BatterySnapshot(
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
                            ),
                        )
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
                                guestAddonService.applyPostBootAddons(running)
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

    fun decideRootApproval(requestId: String, scope: RootGrantScope) = rootAuthorizer.decide(requestId, scope)

    fun observeHealth(instanceId: String): StateFlow<ContainerHealthSnapshot> = healthMonitor.observeHealth(instanceId)

    fun observeIncidents(instanceId: String): StateFlow<List<ContainerIncident>> = healthMonitor.observeIncidents(instanceId)

    fun recordUserInput(instanceId: String) = healthMonitor.recordUserInput(instanceId)

    fun onHostTrimMemory(level: Int) = healthMonitor.onHostTrimMemory(level)

    fun probeHealthNow(instanceId: String) = healthMonitor.probeNow(instanceId)

    fun clearIncidents(instanceId: String) = healthMonitor.clearIncidents(instanceId)

    fun buildHealthBugReportText(instanceId: String): String = healthMonitor.buildBugReportText(instanceId)

    fun inspectGappsArchive(zipFile: File): GappsPackageSummary = guestAddonService.inspectGappsArchive(zipFile)

    fun hasGmsPresent(instanceId: String): Boolean = guestAddonService.hasGmsPresent(instanceId)

    fun hasBundledGapps(apiLevel: Int): Boolean = bundledAddons.gappsFor(apiLevel) != null

    fun isValidBundledGappsUri(uri: String, apiLevel: Int): Boolean =
        bundledAddons.gappsFor(apiLevel)?.assetUri == uri

    fun stageBundledAssetToTempFile(assetPath: String, prefix: String): File? =
        guestAddonService.stageAssetToTempFile(assetPath, prefix)

    suspend fun syncGoogleServicesLive(instanceId: String, enabled: Boolean): Result<String> =
        guestAddonService.syncGoogleServicesLive(instanceId, enabled)

    suspend fun readGsfAndroidId(instanceId: String): Result<String> =
        guestAddonService.readGsfAndroidId(instanceId)

    fun captureHostEnvironment(): ResolvedDeviceEnvironment = hostProfileReader.captureHostEnvironment()

    fun resolveEnvironment(profile: DeviceEnvironmentProfile): ResolvedDeviceEnvironment =
        hostProfileReader.resolveFor(profile)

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

    fun currentHostImageEnvironment(): HostImageEnvironment = hostProbe.currentHostImageEnvironment()

    fun hostCompatibilityReport(): HostCompatibilityReport = hostProbe.hostCompatibilityReport()

    fun hostDiagnosticInfo(): SanitizedDiagnosticHostInfo = hostProbe.hostDiagnosticInfo()

    companion object {
        const val LSPOSED_DAEMON_ASSET = BundledAddonsCatalog.LSPOSED_DAEMON_ASSET
        const val LSPOSED_MANAGER_ASSET = BundledAddonsCatalog.LSPOSED_MANAGER_ASSET
        const val LSPOSED_ZYGISK_ASSET = BundledAddonsCatalog.LSPOSED_ZYGISK_ASSET
        const val AURORA_ASSET_PATH = BundledAddonsCatalog.AURORA_ASSET_PATH
    }
}
