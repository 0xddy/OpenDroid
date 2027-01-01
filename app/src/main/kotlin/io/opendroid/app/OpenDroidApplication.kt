package io.opendroid.app

import android.app.Application
import io.opendroid.app.service.OpenDroidContainerService
import io.opendroid.engine.api.BridgeChannel
import io.opendroid.runtime.OpenDroidRuntime
import io.opendroid.runtime.RuntimeConfig
import java.io.File
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * Thin Android Application shell that boots [OpenDroidRuntime] and mirrors active container state
 * (including screen-off WakeLock keep-alive policy) to [OpenDroidContainerService].
 */
class OpenDroidApplication : Application() {
    lateinit var runtime: OpenDroidRuntime
        private set
    lateinit var vromsDir: File
        private set
    lateinit var apksDir: File
        private set
    lateinit var gappsDir: File
        private set

    private val serviceRetryTrigger = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    fun retryForegroundServiceIfNeeded() {
        serviceRetryTrigger.tryEmit(Unit)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::runtime.isInitialized) {
            runtime.onHostTrimMemory(level)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val instancesDir = File(filesDir, "instances").apply { mkdirs() }
        vromsDir = (getExternalFilesDir("vroms") ?: File(filesDir, "vroms")).apply { mkdirs() }
        apksDir = (getExternalFilesDir("apks") ?: File(filesDir, "apks")).apply { mkdirs() }
        gappsDir = (getExternalFilesDir("gapps") ?: File(filesDir, "gapps")).apply { mkdirs() }

        val debugSocket = if (BuildConfig.DEBUG) File(filesDir, "opendroid-rootless.sock").absolutePath else null
        runtime = OpenDroidRuntime(
            context = this,
            config = RuntimeConfig(
                instancesDir = instancesDir,
                debugSocketPath = debugSocket,
                appVersionName = BuildConfig.VERSION_NAME,
                appVersionCode = BuildConfig.VERSION_CODE,
            ),
        )
        runtime.start()

        runtime.scope.launch {
            var serviceActive = false
            var lastInstanceId = ""
            var lastTitle = ""
            var lastSubtitle = ""
            var lastKeepAwake = false
            var lastHasHw = false
            val updates = merge(
                runtime.controller.observeAll(),
                serviceRetryTrigger.map { runtime.controller.observeAll().value },
            )
            updates.collect { list ->
                val running = list.firstOrNull { it.isActive }
                if (running != null) {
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
                    val keepAwake = running.systemAddons.keepAliveScreenOff
                    val hasActiveHardware = shareTags.isNotEmpty() && !running.hardwarePausedForBackground
                    val shareSuffix = buildString {
                        if (keepAwake) append(" · 熄屏保活")
                        when {
                            running.hardwarePausedForBackground -> append("（硬件已暂停）")
                            shareTags.isNotEmpty() -> append(" · 共享：${shareTags.joinToString("/")}")
                        }
                    }
                    val title = "OpenDroid：$name 正在运行"
                    val subtitle = (running.stageMessage.ifBlank { "点击返回全屏画面" }) + shareSuffix
                    if (!serviceActive ||
                        running.instanceId != lastInstanceId ||
                        title != lastTitle ||
                        subtitle != lastSubtitle ||
                        keepAwake != lastKeepAwake ||
                        hasActiveHardware != lastHasHw
                    ) {
                        val started = OpenDroidContainerService.start(
                            context = this@OpenDroidApplication,
                            instanceId = running.instanceId,
                            title = title,
                            subtitle = subtitle,
                            keepAwake = keepAwake,
                            hasHardwareShares = hasActiveHardware,
                        )
                        if (started.isSuccess) {
                            serviceActive = true
                            lastInstanceId = running.instanceId
                            lastTitle = title
                            lastSubtitle = subtitle
                            lastKeepAwake = keepAwake
                            lastHasHw = hasActiveHardware
                        }
                    }
                } else if (serviceActive) {
                    OpenDroidContainerService.stop(this@OpenDroidApplication)
                    serviceActive = false
                    lastInstanceId = ""
                    lastTitle = ""
                    lastSubtitle = ""
                    lastKeepAwake = false
                    lastHasHw = false
                }
            }
        }
    }
}
