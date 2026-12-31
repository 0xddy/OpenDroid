package io.opendroid.app.wireless

import android.content.Context
import android.provider.Settings
import android.system.Os
import io.opendroid.app.ProcessLimit
import io.opendroid.app.readProcessLimit
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.android.AdbMdns
import java.net.BindException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

// Only check the device-local TLS connection service reported by AdbMdns.
// Do not send any pairing data, ADB requests or user data here.
internal fun localAdbAvailable(port: Int): Boolean = runCatching {
    Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
}.isSuccess

// A TCP connect would consume the single-use pairing exchange. Check only
// the loopback port already advertised for this device, never a range.
internal fun localPairingPortBound(port: Int): Boolean {
    if (port !in 1024..65535) return false
    return try {
        ServerSocket().use { it.bind(InetSocketAddress("127.0.0.1", port)) }
        false
    } catch (_: BindException) {
        true
    } catch (_: java.io.IOException) {
        false
    }
}

internal enum class SetupAction { IMPORT, RAISE, DISABLE, RESTORE }

// A last successful loopback endpoint is only a hint. Prefer a newer NSD
// result, and never reuse the one-time pairing service as a connection.
internal fun String?.verifiedPort(boot: Int?, pairingPort: Int?): Int? {
    if (boot == null || boot < 0 || this == null || !startsWith("$boot:")) return null
    return substringAfter(':').toLocalAdbPortOrNull()?.takeUnless { it == pairingPort }
}

internal data class HostReadiness(
    val kernelCurrent: Boolean,
    val canRestore: Boolean,
    val limitVerified: Boolean,
    val unrestricted: Boolean,
) {
    val limitReady get() = limitVerified || unrestricted
}

internal data class WirelessState(
    val visible: Boolean = false,
    val paired: Boolean = false,
    val connectionVerified: Boolean = false,
    val needsNotifications: Boolean = false,
    val launchPending: Boolean = false,
    val autoConnect: Boolean = false,
    val pairingPort: Int? = null,
    val connectionPort: Int? = null,
    val readiness: HostReadiness? = null,
    val managing: Boolean = false,
    val working: Boolean = false,
    val waitingForPort: Boolean = false,
    val message: String = "",
    val failed: Boolean = false,
) {
    // A completed setup has no dependency on an active wireless session.
    val showWireless get() = readiness != null && (!readiness.limitReady || launchPending || managing)

    fun afterPairing() = copy(
        paired = true, autoConnect = true, pairingPort = null,
        connectionPort = connectionPort?.takeUnless { it == pairingPort },
        connectionVerified = false, waitingForPort = false,
    )

    fun connectionChanged(port: Int?): WirelessState = if (port == connectionPort) this
        else copy(connectionPort = port, connectionVerified = false, waitingForPort = false)
}

internal class WirelessSetup(
    private val context: Context,
    private val scope: CoroutineScope,
    private val running: () -> Boolean,
) {
    private val mutable = MutableStateFlow(WirelessState())
    val state = mutable.asStateFlow()
    private val boot by lazy {
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrNull()
    }
    private val files by lazy {
        val host = Os.uname()
        HostSetup(context.filesDir, "${host.release}\n${host.version}\n", boot)
    }
    // No IP, pairing code or pairing port is persisted.
    private val history by lazy { context.getSharedPreferences("wireless-setup", Context.MODE_PRIVATE) }
    private val adb by lazy { LoopbackAdb() }
    private val listeners = mutableMapOf<Boolean, AdbMdns>()
    private var pairingWatch: Job? = null
    private var connectionRefresh: Job? = null
    private var reply: PairingReply? = null
    private var expiry: Job? = null
    private var session = 0

    private data class Launch(val kernel: Boolean, val limit: Boolean, val ready: () -> Unit)
    private var launch: Launch? = null

    fun prepareLaunch(kernel: Boolean, limit: Boolean, ready: () -> Unit) {
        if (state.value.visible) return
        show()
        launch = Launch(kernel, limit, ready)
        mutable.value = state.value.copy(launchPending = true, autoConnect = true)
    }

    // Launch only while the preparation screen is resumed. A notification
    // reply alone must not start a guest behind Android Settings.
    suspend fun connectAfterSetup() {
        val owner = session
        val current = state.value.connectionPort
        if (current != null && !reachable(current) && owner == session && state.value.connectionPort == current) {
            mutable.value = state.value.connectionChanged(null)
        }
        if (owner != session || !state.value.autoConnect) return
        // A reply can arrive while Android has suspended discovery in the
        // background. Start the wait on return, not at notification time.
        if (state.value.connectionPort == null) refreshConnection()
        val discovered = withTimeoutOrNull(4000L) {
            state.first { it.connectionPort != null || !it.autoConnect }.connectionPort
        }
        if (owner != session || !state.value.autoConnect) return
        val hint = if (discovered == null && state.value.paired) {
            history.getString("verifiedPort", null).verifiedPort(boot, state.value.pairingPort)
                ?.takeIf { reachable(it) }
        } else null
        if (owner != session || !state.value.autoConnect) return
        val port = state.value.connectionPort ?: hint
        mutable.value = state.value.copy(autoConnect = false, waitingForPort = port == null, message = "", failed = false)
        if (port != null) reconnect(port)
    }

    private suspend fun reachable(port: Int): Boolean = port != state.value.pairingPort &&
        runInterruptible(Dispatchers.IO) { localAdbAvailable(port) }

    fun reconnect(port: Int?) {
        val request = launch
        if (state.value.working) return
        if (port == null) {
            mutable.value = state.value.copy(autoConnect = true, waitingForPort = false, message = "", failed = false)
            return
        }
        if (!canConnect(port)) return
        cancelReply()
        work(port, {}, success = {
            if (request != null && launch === request) {
                close()
                request.ready()
            }
        }) {
            runInterruptible(Dispatchers.IO) {
                if (request == null) adb.verifyLocal(port, files)
                else adb.prepareLocal(port, files, request.kernel, request.limit)
            }
        }
    }

    fun show() {
        if (state.value.visible) return
        mutable.value = WirelessState(visible = true, paired = history.getBoolean("paired", false))
        refreshFiles(initial = true)
    }

    fun manage() {
        if (!state.value.visible || state.value.showWireless) return
        mutable.value = state.value.copy(managing = true, message = "", failed = false)
        startDiscovery()
    }

    private fun startDiscovery() {
        refreshConnection()
        discover(AdbMdns.SERVICE_TYPE_TLS_PAIRING, true)
    }

    // NSD can drop a resolve when the two service types arrive together.
    // Renew only the missing connection discovery, with bounded retries.
    private fun refreshConnection() {
        if (!state.value.visible || !state.value.showWireless) return
        if (connectionRefresh?.isActive == true && state.value.autoConnect) return
        connectionRefresh?.cancel()
        connectionRefresh = scope.launch {
            for (delayMs in listOf(0L, 1800L, 4500L, 9000L)) {
                delay(delayMs)
                if (!state.value.visible || state.value.connectionPort != null) break
                discover(AdbMdns.SERVICE_TYPE_TLS_CONNECT, false)
            }
        }
    }

    // Disk access only. Do not start discovery or an ADB session during a launch check.
    internal fun hasCurrentKernelInfo(): Boolean = files.isCurrent()
    internal fun hasVerifiedLimit(): Boolean = files.hasVerifiedLimit()

    suspend fun readReadiness() = runInterruptible(Dispatchers.IO) {
        HostReadiness(
            kernelCurrent = hasCurrentKernelInfo(), canRestore = files.canRestore,
            limitVerified = hasVerifiedLimit(), unrestricted = context.readProcessLimit() == ProcessLimit.UNRESTRICTED,
        )
    }

    private fun refreshFiles(initial: Boolean = false) {
        val owner = session
        scope.launch {
            val status = readReadiness()
            if (session != owner) return@launch
            mutable.value = state.value.copy(readiness = status)
            if (!state.value.showWireless) stopDiscovery()
            else if (initial) startDiscovery()
        }
    }

    private fun discover(type: String, pairing: Boolean) {
        // AdbMdns filters addresses against this device's own interfaces.
        // The connection always uses loopback, never the advertised IP.
        val owner = session
        listeners.remove(pairing)?.let { runCatching { it.stop() } }
        lateinit var listener: AdbMdns
        listener = AdbMdns(context, type) { _, number ->
            scope.launch {
                if (listeners[pairing] !== listener || owner != session) return@launch
                val port = number.takeIf { it in 1024..65535 }
                if (pairing) {
                    val candidate = port ?: state.value.pairingPort ?: return@launch
                    val bound = runInterruptible(Dispatchers.IO) { localPairingPortBound(candidate) }
                    if (listeners[pairing] !== listener || owner != session) return@launch
                    if (port == null && state.value.pairingPort != candidate) return@launch
                    if (bound != (port != null)) return@launch
                    setPairingPort(port)
                } else {
                    // NSD can replay an expired connection port after Wi-Fi
                    // debugging restarts. A lost record can also arrive after
                    // its replacement. Never open the single-use pairing port.
                    val candidate = port ?: state.value.connectionPort ?: return@launch
                    val reachable = runInterruptible(Dispatchers.IO) { localAdbAvailable(candidate) }
                    if (owner != session || reachable != (port != null)) return@launch
                    if (port == null && candidate != state.value.connectionPort) return@launch
                    if (listeners[pairing] !== listener) return@launch
                    mutable.value = state.value.connectionChanged(port)
                    if (port == null) refreshConnection()
                }
            }
        }
        listeners[pairing] = listener
        // A manual port field remains available when an OEM blocks NSD.
        runCatching { listener.start() }
    }

    private fun setPairingPort(port: Int?) {
        if (state.value.pairingPort == port) return
        mutable.value = state.value.copy(pairingPort = port)
        runCatching { reply?.update(port) }
    }

    // Some Settings versions reuse the same service name for the next
    // pairing dialog. NSD may omit the corresponding lost/found event.
    private fun watchPairing() {
        pairingWatch?.cancel()
        pairingWatch = scope.launch {
            var misses = 0
            while (state.value.visible && !state.value.paired) {
                delay(750)
                val port = state.value.pairingPort
                if (port == null) {
                    if (++misses >= 4) {
                        misses = 0
                        discover(AdbMdns.SERVICE_TYPE_TLS_PAIRING, true)
                    }
                } else {
                    misses = 0
                    val bound = runInterruptible(Dispatchers.IO) { localPairingPortBound(port) }
                    if (!bound && state.value.pairingPort == port) {
                        setPairingPort(null)
                        discover(AdbMdns.SERVICE_TYPE_TLS_PAIRING, true)
                    }
                }
            }
        }
    }

    fun beginManualPairing() {
        cancelReply()
        mutable.value = state.value.copy(paired = false, failed = false, message = "")
        watchPairing()
    }

    fun endManualPairing() {
        pairingWatch?.cancel()
        pairingWatch = null
    }

    fun notificationsBlocked() {
        mutable.value = state.value.copy(needsNotifications = true)
        report("配对需要通知权限，才能在系统弹窗打开时回复配对码。", true)
    }

    fun offerReply(): Boolean {
        cancelReply()
        val request = PairingReply(context)
        reply = request
        if (!runCatching { request.post(state.value.pairingPort, ::receiveReply) }.getOrDefault(false)) {
            cancelReply()
            notificationsBlocked()
            return false
        }
        mutable.value = state.value.copy(paired = false, needsNotifications = false)
        watchPairing()
        report("请在系统配对弹窗打开时，展开通知并回复六位码。")
        expiry = scope.launch {
            delay(120_000)
            cancelReply()
            report("配对通知已过期，可重新发起。")
        }
        return true
    }

    private fun receiveReply(input: String, finish: () -> Unit) {
        val parts = input.trim().split(Regex("\\s+"))
        val port = when (parts.size) {
            1 -> null
            2 -> parts[0].toLocalAdbPortOrNull()
            else -> null
        }
        if (parts.size != 1 && port == null) {
            cancelReply()
            report("请回复六位配对码，或在配对码前填写端口和空格。", true)
            finish()
            return
        }
        pair(port, parts.last(), finish)
    }

    private fun cancelReply() {
        endManualPairing()
        expiry?.cancel()
        expiry = null
        reply?.cancel()
        reply = null
    }

    fun pair(port: Int?, code: String, finish: () -> Unit = {}) {
        cancelReply()
        if (!code.matches(Regex("[0-9]{6}"))) {
            report("请输入六位配对码。", true)
            finish()
            return
        }
        work(null, finish, success = {
            // ColorOS may only announce CONNECT while the pairing dialog is
            // open. Retain that distinct endpoint and validate it on resume.
            mutable.value = state.value.afterPairing()
            connectionRefresh?.cancel()
        }) {
            val target = port ?: withTimeoutOrNull(1800) {
                val advertised = state.value.pairingPort
                if (advertised == null || !runInterruptible(Dispatchers.IO) { localPairingPortBound(advertised) }) {
                    if (state.value.pairingPort == advertised) {
                        setPairingPort(null)
                        discover(AdbMdns.SERVICE_TYPE_TLS_PAIRING, true)
                    }
                }
                state.first { it.pairingPort != null }.pairingPort
            } ?: throw SetupFailure("未发现配对端口。切换应用可能关闭系统弹窗，请使用通知配对，或分屏手动填写端口。")
            if (target == state.value.connectionPort) throw SetupFailure("这是连接端口，请使用配对弹窗中的端口。")
            runInterruptible(Dispatchers.IO) { adb.pairLocal(target, code) }
            "配对成功，返回应用后将验证本机连接。"
        }
    }

    private fun canConnect(port: Int?): Boolean {
        if (port == null || port == state.value.pairingPort) {
            report("请开启无线调试并重新连接，或在高级选项填写无线调试主页的连接端口。", true)
            return false
        }
        if (running()) {
            report("请先停止正在运行的实例，再准备宿主。", true)
            return false
        }
        return true
    }

    fun apply(port: Int?, action: SetupAction) {
        if (!canConnect(port)) return
        cancelReply()
        work(checkNotNull(port), {}) { runInterruptible(Dispatchers.IO) { adb.applyLocal(port, action, files) } }
    }

    private fun work(connection: Int?, finish: () -> Unit, success: () -> Unit = {}, task: suspend () -> String) {
        val pairing = connection == null
        if (!state.value.visible || state.value.working) {
            finish()
            return
        }
        val owner = session
        mutable.value = state.value.copy(working = true, failed = false, waitingForPort = false, connectionVerified = false,
            message = if (pairing) "正在与本机配对…" else "正在连接本机并校验结果…")
        scope.launch {
            var succeeded = false
            try {
                val result = withTimeout(if (pairing) 8_000L else 20_000L) { task() }
                if (session != owner) return@launch
                val record = history.edit().putBoolean("paired", true)
                if (connection != null) {
                    boot?.let { record.putString("verifiedPort", "$it:$connection") }
                    mutable.value = state.value.copy(paired = true, connectionPort = connection, connectionVerified = true)
                }
                record.apply()
                report(result)
                succeeded = true
            } catch (_: TimeoutCancellationException) {
                report("连接超时，请确认无线调试仍开启，端口没有变化。", true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SetupFailure) {
                report(e.message.orEmpty(), true)
            } catch (_: ConnectException) {
                if (!pairing && session == owner) {
                    mutable.value = state.value.connectionChanged(null)
                    refreshConnection()
                }
                report(if (pairing) "配对弹窗已关闭，请重新打开并使用通知配对。"
                    else "连接端口已失效，正在重新查找。请稍后重试。", true)
            } catch (_: AdbPairingRequiredException) {
                history.edit().remove("paired").remove("verifiedPort").apply()
                mutable.value = state.value.copy(paired = false)
                report("本机尚未授权，请用新的配对码重新配对。", true)
            } catch (_: Exception) {
                report(if (pairing) "配对失败，请用新配对码和配对端口重试。"
                    else "无法完成操作，请确认已配对且连接端口正确。部分厂商会限制调试权限。", true)
            } catch (_: LinkageError) {
                report("本机无法加载无线调试组件，可改用电脑 ADB。", true)
            } finally {
                finish()
                if (session == owner) {
                    mutable.value = state.value.copy(working = false)
                    refreshFiles()
                }
            }
            if (session == owner && succeeded) success()
        }
    }

    private fun report(message: String, error: Boolean = false) {
        mutable.value = state.value.copy(message = message, failed = error, waitingForPort = false)
    }

    private fun stopDiscovery() {
        connectionRefresh?.cancel()
        connectionRefresh = null
        cancelReply()
        listeners.values.forEach { runCatching { it.stop() } }
        listeners.clear()
    }

    fun close() {
        session++
        launch = null
        stopDiscovery()
        mutable.value = WirelessState()
    }
}
