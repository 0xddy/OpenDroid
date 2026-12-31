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
 * to the foreground [OpenDroidContainerService]. All engine, guest HAL, and hardware bridge wiring
 * lives inside `:engine:runtime`.
 */
class OpenDroidApplication : Application() {
    lateinit var runtime: OpenDroidRuntime
        private set
    lateinit var vromsDir: File
        private set
    lateinit var apksDir: File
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
            var lastTitle = ""
            var lastSubtitle = ""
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
                    val shareSuffix = when {
                        running.hardwarePausedForBackground -> "（硬件共享已暂停）"
                        shareTags.isNotEmpty() -> " · 共享：${shareTags.joinToString("/")}"
                        else -> ""
                    }
                    val title = "OpenDroid：$name 正在运行"
                    val subtitle = (running.stageMessage.ifBlank { "容器运行中（软件渲染）" }) + shareSuffix
                    if (!serviceActive || title != lastTitle || subtitle != lastSubtitle) {
                        val started = OpenDroidContainerService.start(this@OpenDroidApplication, title, subtitle)
                        if (started.isSuccess) {
                            serviceActive = true
                            lastTitle = title
                            lastSubtitle = subtitle
                        }
                    }
                } else if (serviceActive) {
                    OpenDroidContainerService.stop(this@OpenDroidApplication)
                    serviceActive = false
                    lastTitle = ""
                    lastSubtitle = ""
                }
            }
        }
    }
}
