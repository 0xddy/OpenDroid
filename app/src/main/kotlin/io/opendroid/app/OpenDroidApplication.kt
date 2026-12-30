package io.opendroid.app

import android.app.Application
import android.os.Build
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import android.view.Surface
import io.opendroid.app.hardware.AndroidBatterySource
import io.opendroid.app.hardware.AndroidCamera2Source
import io.opendroid.app.hardware.AndroidLocationSource
import io.opendroid.app.hardware.AndroidMicrophoneSource
import io.opendroid.app.hardware.AndroidMotionSensorSource
import io.opendroid.app.hardware.AndroidVibratorSink
import io.opendroid.app.hardware.GuestOverlayProvisioner
import io.opendroid.app.hardware.GuestPackageIdentityResolver
import io.opendroid.app.hardware.HardwareBridgeServer
import io.opendroid.app.hardware.HostDeviceProfileReader
import io.opendroid.app.hardware.RootAuthorizationCoordinator
import io.opendroid.app.service.OpenDroidContainerService
import io.opendroid.bridge.location.NoOpLocationGuestSink
import io.opendroid.engine.api.BatterySnapshot
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.engine.api.ContainerEngine
import io.opendroid.engine.api.DisplayStats
import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.wayondroid.WayondroidDisplayBinding
import io.opendroid.engine.wayondroid.WayondroidEngine
import io.opendroid.engine.wayondroid.WayondroidHostProbe
import io.opendroid.engine.wayondroid.WayondroidRuntimeConfig
import io.opendroid.image.DefaultImageManager
import io.opendroid.image.HostImageEnvironment
import io.opendroid.instance.DefaultInstanceController
import io.opendroid.instance.InstanceController
import io.opendroid.instance.SanitizedDiagnosticHostInfo
import io.opendroid.permission.PermissionPolicyManager
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Neutral display connector abstraction consumed by the UI layer so Compose screens
 * never import engine-specific classes directly.
 */
interface DisplaySession {
    fun open(bufferPath: String, refreshHz: Int): Boolean
    fun attachSurface(surface: Surface)
    fun detachSurface()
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
) {
    val isCompatible: Boolean
        get() = "arm64-v8a" in supportedAbis &&
            pageSizeBytes == 4096 &&
            missingBinaries.isEmpty() &&
            nativeLoaded
}

class OpenDroidApplication : Application() {
    val appScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    lateinit var instancesDir: File
        private set
    lateinit var vromsDir: File
        private set
    lateinit var apksDir: File
        private set
    lateinit var permissions: PermissionPolicyManager
        private set
    lateinit var hardwareBroker: CompositeHardwareBroker
        private set
    lateinit var hardwareBridgeServer: HardwareBridgeServer
        private set
    lateinit var rootAuthorizer: RootAuthorizationCoordinator
        private set
    lateinit var hostProfileReader: HostDeviceProfileReader
        private set
    lateinit var controller: InstanceController
        private set

    private lateinit var engine: ContainerEngine

    override fun onCreate() {
        super.onCreate()
        instancesDir = File(filesDir, "instances").apply { mkdirs() }
        vromsDir = (getExternalFilesDir("vroms") ?: File(filesDir, "vroms")).apply { mkdirs() }
        apksDir = (getExternalFilesDir("apks") ?: File(filesDir, "apks")).apply { mkdirs() }

        val debugSocket = if (BuildConfig.DEBUG) File(filesDir, "opendroid-rootless.sock").absolutePath else null
        permissions = PermissionPolicyManager()
        val cameraSource = AndroidCamera2Source(this)
        val batterySource = AndroidBatterySource(this)
        val vibratorSink = AndroidVibratorSink(this)
        hostProfileReader = HostDeviceProfileReader(this)
        val overlayProvisioner = GuestOverlayProvisioner(assets)

        // Dependency assembly point: concrete engine created here and passed as ContainerEngine.
        engine = WayondroidEngine(
            runtimeConfig = WayondroidRuntimeConfig(
                instancesBaseDir = instancesDir.absolutePath,
                nativeLibraryDir = applicationInfo.nativeLibraryDir,
                debugSocketPath = debugSocket,
            ),
            scope = appScope,
            beforeStartOverlay = { id, instanceDir ->
                val instProfile = controller.observe(id.value).value.environmentProfile
                overlayProvisioner.apply(
                    instanceDir = instanceDir,
                    containerRootEnabled = permissions.isContainerRootEnabled(id),
                    hostLenses = cameraSource.enumerateLenses(),
                    hostSensors = hostProfileReader.enumerateHostSensors(),
                    environment = hostProfileReader.resolveFor(instProfile),
                )
            },
        )

        hardwareBroker = CompositeHardwareBroker(
            permissions = permissions,
            locationSource = AndroidLocationSource(this),
            // Native AIDL android.hardware.gnss.IGnss/default delivers non-mock hardware GPS fixes
            // directly from HardwareBridgeServer; never inject a mock test-provider via shell.
            locationGuestSink = NoOpLocationGuestSink,
            sensorSource = AndroidMotionSensorSource(this),
            cameraSource = cameraSource,
            micSource = AndroidMicrophoneSource(this),
            scope = appScope,
        )
        controller = DefaultInstanceController(
            engine = engine,
            imageManager = DefaultImageManager(),
            permissions = permissions,
            hardwareBroker = hardwareBroker,
            instancesRootDir = instancesDir,
            hostEnvironmentProvider = ::currentHostImageEnvironment,
            scope = appScope,
        )
        rootAuthorizer = RootAuthorizationCoordinator(
            controller = controller,
            permissions = permissions,
            identityResolver = GuestPackageIdentityResolver(this),
            instancesDir = instancesDir,
        )
        hardwareBridgeServer = HardwareBridgeServer(
            broker = hardwareBroker,
            instancesDir = instancesDir,
            scope = appScope,
            rootAuthorizer = { instId, runId, callerUid, cmd ->
                rootAuthorizer.authorize(instId, runId, callerUid, cmd)
            },
            batteryProvider = { instId ->
                val profile = controller.observe(instId).value.environmentProfile
                if (profile.mirrorHostBattery) {
                    batterySource.readLiveSnapshot()
                } else {
                    val lvl = profile.customBatteryLevel.coerceIn(1, 100)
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
                    )
                }
            },
            vibratorHandler = { instId, action, durationMs, amplitude, effectId ->
                val state = controller.observe(instId).value
                if (state.isActive && !permissions.isHardwarePausedForBackground(InstanceId(instId)) &&
                    state.environmentProfile.mirrorHostVibrator
                ) {
                    vibratorSink.handleCommand(action, durationMs, amplitude, effectId)
                }
            },
        )

        appScope.launch {
            controller.loadExistingInstances()
        }

        // Own foreground-service & hardware bridge server lifecycle at Application scope.
        appScope.launch {
            var serviceActive = false
            var lastTitle = ""
            var lastSubtitle = ""
            controller.observeAll().collect { list ->
                val running = list.firstOrNull { it.isActive }
                if (running != null) {
                    val runId = running.activeRunId
                    // Only publish bridge descriptor after bootCompleted (post-provisioning) so rootless/data is never created early.
                    if (runId != null && running.bootCompleted) {
                        hardwareBridgeServer.startForRun(running.instanceId, runId)
                    }
                    val name = running.metadata?.name ?: running.instanceId
                    val shareTags = running.hardwareShares.activeChannels().mapNotNull { ch ->
                        when (ch) {
                            BridgeChannel.LOCATION -> "定位"
                            BridgeChannel.MOTION_SENSORS -> "运动"
                            BridgeChannel.CAMERA -> "相机"
                            BridgeChannel.AUDIO_INPUT -> "麦克风"
                            BridgeChannel.AUDIO_OUTPUT -> null
                        }
                    }
                    val shareSuffix = when {
                        running.hardwarePausedForBackground -> "（硬件共享已暂停）"
                        shareTags.isNotEmpty() -> " · 共享：${shareTags.joinToString("/")}"
                        else -> ""
                    }
                    val title = "OpenDroid：$name 正在运行"
                    val subtitle = (running.stageMessage.ifBlank { "容器运行中（软件渲染）" }) + shareSuffix
                    if (!serviceActive || title != lastTitle || subtitle != lastSubtitle) {
                        OpenDroidContainerService.start(this@OpenDroidApplication, title, subtitle)
                        serviceActive = true
                        lastTitle = title
                        lastSubtitle = subtitle
                    }
                } else {
                    rootAuthorizer.cancelAllPending()
                    hardwareBridgeServer.stop()
                    if (serviceActive) {
                        OpenDroidContainerService.stop(this@OpenDroidApplication)
                        serviceActive = false
                        lastTitle = ""
                        lastSubtitle = ""
                    }
                }
            }
        }
    }

    fun createDisplaySession(): DisplaySession {
        val binding = WayondroidDisplayBinding()
        return object : DisplaySession {
            override fun open(bufferPath: String, refreshHz: Int): Boolean = binding.open(bufferPath, refreshHz)
            override fun attachSurface(surface: Surface) = binding.attachSurface(surface)
            override fun detachSurface() = binding.detachSurface()
            override fun pollStats(): DisplayStats = binding.pollStats()
            override fun close() = binding.close()
        }
    }

    fun currentHostImageEnvironment(): HostImageEnvironment {
        val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE).toInt() }.getOrDefault(4096)
        val freeBytes = runCatching { StatFs(instancesDir.absolutePath).availableBytes }.getOrDefault(0L)
        return HostImageEnvironment(
            supportedAbis = Build.SUPPORTED_ABIS.toSet(),
            pageSizeBytes = pageSize,
            freeStorageBytes = freeBytes,
        )
    }

    fun hostCompatibilityReport(): HostCompatibilityReport {
        val env = currentHostImageEnvironment()
        val missing = WayondroidHostProbe.verifyRequiredBinaries(applicationInfo.nativeLibraryDir)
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
        )
    }

    fun hostDiagnosticInfo(): SanitizedDiagnosticHostInfo {
        val report = hostCompatibilityReport()
        return SanitizedDiagnosticHostInfo(
            appVersion = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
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
