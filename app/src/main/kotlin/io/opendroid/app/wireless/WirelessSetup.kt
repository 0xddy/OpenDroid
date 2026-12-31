package io.opendroid.app.wireless

import android.content.Context
import android.system.Os
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.android.AdbMdns
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout

// Only check the device-local TLS connection service reported by AdbMdns.
// Do not send any pairing data, ADB requests or user data here.
internal fun localAdbAvailable(port: Int): Boolean = runCatching {
    Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
}.isSuccess

internal enum class SetupAction { IMPORT, RAISE, DISABLE, RESTORE }

internal data class WirelessState(
    val visible: Boolean = false,
    val pairingPort: Int? = null,
    val connectionPort: Int? = null,
    val kernelCurrent: Boolean = false,
    val canRestore: Boolean = false,
    val working: Boolean = false,
    val message: String = "",
    val failed: Boolean = false,
)

internal class WirelessSetup(
    private val context: Context,
    private val scope: CoroutineScope,
    private val running: () -> Boolean,
) {
    private val mutable = MutableStateFlow(WirelessState())
    val state = mutable.asStateFlow()
    private val files by lazy {
        val host = Os.uname()
        HostSetup(context.filesDir, "${host.release}\n${host.version}\n")
    }
    private val adb by lazy { LoopbackAdb() }
    private val listeners = mutableListOf<AdbMdns>()
    private var reply: PairingReply? = null
    private var expiry: Job? = null
    private var session = 0

    fun show() {
        if (state.value.visible) return
        mutable.value = WirelessState(visible = true)
        refreshFiles()
        discover(AdbMdns.SERVICE_TYPE_TLS_PAIRING, true)
        discover(AdbMdns.SERVICE_TYPE_TLS_CONNECT, false)
    }

    // Disk access only. Do not start discovery or an ADB session during a launch check.
    internal fun hasCurrentKernelInfo(): Boolean = files.isCurrent()

    private fun refreshFiles() {
        scope.launch {
            val (valid, saved) = runInterruptible(Dispatchers.IO) { hasCurrentKernelInfo() to files.canRestore }
            mutable.value = state.value.copy(kernelCurrent = valid, canRestore = saved)
        }
    }

    private fun discover(type: String, pairing: Boolean) {
        // AdbMdns filters addresses against this device's own interfaces.
        // The connection always uses loopback, never the advertised IP.
        val owner = session
        val listener = AdbMdns(context, type) { _, number ->
            scope.launch {
                if (!state.value.visible || owner != session) return@launch
                val port = number.takeIf { it in 1024..65535 }
                if (!pairing) {
                    // NSD can replay an expired connection port after Wi-Fi
                    // debugging restarts. A lost record can also arrive after
                    // its replacement. Never open the single-use pairing port.
                    val candidate = port ?: state.value.connectionPort ?: return@launch
                    val reachable = runInterruptible(Dispatchers.IO) { localAdbAvailable(candidate) }
                    if (owner != session || reachable != (port != null)) return@launch
                    if (port == null && candidate != state.value.connectionPort) return@launch
                }
                mutable.value = if (pairing) state.value.copy(pairingPort = port)
                    else state.value.copy(connectionPort = port)
            }
        }
        listeners.add(listener)
        // A manual port field remains available when an OEM blocks NSD.
        runCatching { listener.start() }
    }

    fun offerReply() {
        cancelReply()
        val request = PairingReply(context)
        reply = request
        if (!runCatching { request.post(::receiveReply) }.getOrDefault(false)) {
            cancelReply()
            report("无法显示配对通知。可使用分屏，在此输入配对端口和配对码。", true)
            return
        }
        report("请保持系统配对码弹窗打开，直接回复配对通知。")
        expiry = scope.launch {
            delay(120_000)
            cancelReply()
            report("配对通知已过期，可重新发起。")
        }
    }

    private fun receiveReply(input: String, finish: () -> Unit) {
        val parts = input.trim().split(Regex("\\s+"))
        val port = when (parts.size) {
            1 -> state.value.pairingPort
            2 -> parts[0].toLocalAdbPortOrNull()
            else -> null
        }
        pair(port, parts.last(), finish)
    }

    private fun cancelReply() {
        expiry?.cancel()
        expiry = null
        reply?.cancel()
        reply = null
    }

    fun pair(port: Int?, code: String, finish: () -> Unit = {}) {
        cancelReply()
        if (port == null || port == state.value.connectionPort || !code.matches(Regex("[0-9]{6}"))) {
            report("请输入配对弹窗中的端口和六位配对码。", true)
            finish()
            return
        }
        work(true, finish) {
            adb.pairLocal(port, code)
            "配对成功，请选择要执行的操作。"
        }
    }

    fun apply(port: Int?, action: SetupAction) {
        if (port == null || port == state.value.pairingPort) {
            report("未发现有效的连接端口，请填写无线调试主页「IP 地址和端口」的端口。", true)
            return
        }
        if (running()) {
            report("请先停止正在运行的实例，再准备宿主。", true)
            return
        }
        cancelReply()
        work(false, {}) { adb.applyLocal(port, action, files) }
    }

    private fun work(pairing: Boolean, finish: () -> Unit, task: () -> String) {
        if (!state.value.visible || state.value.working) {
            finish()
            return
        }
        mutable.value = state.value.copy(working = true, failed = false,
            message = if (pairing) "正在与本机配对…" else "正在连接本机并校验结果…")
        scope.launch {
            try {
                report(withTimeout(if (pairing) 8_000L else 20_000L) { runInterruptible(Dispatchers.IO, task) })
            } catch (_: TimeoutCancellationException) {
                report("连接超时，请确认无线调试仍开启，端口没有变化。", true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SetupFailure) {
                report(e.message.orEmpty(), true)
            } catch (_: ConnectException) {
                report(if (pairing) "配对端口已关闭，请重新打开系统配对弹窗。"
                    else "连接端口已失效。请核对无线调试主页的新端口，手动填写后重试。", true)
            } catch (_: AdbPairingRequiredException) {
                report("本机尚未授权，请用新的配对码重新配对。", true)
            } catch (_: Exception) {
                report(if (pairing) "配对失败，请用新配对码和配对端口重试。"
                    else "无法完成操作，请确认已配对且连接端口正确。部分厂商会限制调试权限。", true)
            } catch (_: LinkageError) {
                report("本机无法加载无线调试组件，可改用电脑 ADB。", true)
            } finally {
                mutable.value = state.value.copy(working = false)
                finish()
                refreshFiles()
            }
        }
    }

    private fun report(message: String, error: Boolean = false) {
        mutable.value = state.value.copy(message = message, failed = error)
    }

    fun close() {
        session++
        cancelReply()
        listeners.forEach { runCatching { it.stop() } }
        listeners.clear()
        mutable.value = WirelessState()
    }
}
