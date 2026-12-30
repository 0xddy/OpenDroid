package io.opendroid.engine.wayondroid

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface HelperConnectionState {
    data object Idle : HelperConnectionState

    data object Starting : HelperConnectionState

    data class Ready(val uid: Int) : HelperConnectionState

    data class Failed(val reason: String) : HelperConnectionState
}

internal class WayondroidHelperClient(
    private val scope: CoroutineScope,
    private val spawn: () -> Process,
) {
    private val connectLock = Mutex()
    private val nextId = AtomicLong(1L)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<HelperReply>>()
    private val writeQueue = Channel<String>(Channel.UNLIMITED)
    private val backlog = AtomicInteger(0)
    private val stderrTail = ArrayDeque<String>()
    private val eventFlow = MutableSharedFlow<HelperEvent>(extraBufferCapacity = 256)
    private val stateFlow = MutableStateFlow<HelperConnectionState>(HelperConnectionState.Idle)

    @Volatile
    private var process: Process? = null
    private var jobs: List<Job> = emptyList()

    val events: SharedFlow<HelperEvent> = eventFlow.asSharedFlow()
    val state: StateFlow<HelperConnectionState> = stateFlow.asStateFlow()
    val isReady: Boolean get() = stateFlow.value is HelperConnectionState.Ready && process?.isAlive == true

    suspend fun connect(timeoutMs: Long = 30_000L): HelperConnectionState = connectLock.withLock {
        if (stateFlow.value is HelperConnectionState.Ready && process?.isAlive == true) {
            return@withLock stateFlow.value
        }
        teardown()
        stateFlow.value = HelperConnectionState.Starting

        val proc = try {
            spawn()
        } catch (e: IOException) {
            return@withLock fail("无法启动 Wayondroid 免 Root 进程：${e.message}")
        } catch (e: SecurityException) {
            return@withLock fail("系统拒绝启动 Wayondroid 免 Root 进程：${e.message}")
        }

        process = proc
        val readyGate = CompletableDeferred<Unit>()
        jobs = listOf(
            scope.launch(Dispatchers.IO) { readLoop(proc, readyGate) },
            scope.launch(Dispatchers.IO) { drainErrors(proc) },
            scope.launch(Dispatchers.IO) { writeLoop(proc) },
        )

        val ready = withTimeoutOrNull(timeoutMs) {
            try {
                readyGate.await()
                true
            } catch (_: IOException) {
                false
            }
        } ?: false

        if (!ready) {
            val reason = if (!proc.isAlive) failureText(proc) else "等待免 Root 引擎就绪超时"
            proc.destroy()
            return@withLock fail(reason)
        }

        val hello = rawRequest("hello", emptyList(), 10_000L)
        val uid = WayondroidHelperProtocol.parseKeyValues(hello.payload)["uid"]?.toIntOrNull()
        if (!hello.ok || uid == null) {
            proc.destroy()
            return@withLock fail("免 Root 引擎握手失败：${hello.payload}")
        }
        stateFlow.value = HelperConnectionState.Ready(uid)
        stateFlow.value
    }

    suspend fun request(command: String, vararg args: String, timeoutMs: Long = 20_000L): HelperReply {
        if (!isReady) return HelperReply(false, "Wayondroid 免 Root 引擎尚未就绪")
        return rawRequest(command, args.toList(), timeoutMs)
    }

    fun send(command: String, vararg args: String, droppable: Boolean = false) {
        if (!isReady) return
        if (droppable && backlog.get() > MAX_BACKLOG) return
        enqueue(WayondroidHelperProtocol.encodeRequest("-", command, args.toList()))
    }

    suspend fun shutdown() {
        if (isReady) {
            rawRequest("quit", emptyList(), 8_000L)
        }
        delay(100L)
        connectLock.withLock { teardown() }
        stateFlow.value = HelperConnectionState.Idle
    }

    private suspend fun rawRequest(command: String, args: List<String>, timeoutMs: Long): HelperReply {
        val id = nextId.getAndIncrement().toString()
        val deferred = CompletableDeferred<HelperReply>()
        pending[id] = deferred
        enqueue(WayondroidHelperProtocol.encodeRequest(id, command, args))
        val reply = withTimeoutOrNull(timeoutMs) { deferred.await() }
        pending.remove(id)
        return reply ?: HelperReply(false, "免 Root 引擎命令超时（$command）")
    }

    private fun enqueue(line: String) {
        backlog.incrementAndGet()
        if (writeQueue.trySend(line).isFailure) {
            backlog.decrementAndGet()
        }
    }

    private fun readLoop(proc: Process, readyGate: CompletableDeferred<Unit>) {
        try {
            proc.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    when (val msg = WayondroidHelperProtocol.parseLine(line)) {
                        is HelperMessage.Reply -> pending.remove(msg.id)?.complete(msg.reply)
                        is HelperMessage.Event -> {
                            if (msg.event.name == "ready") {
                                readyGate.complete(Unit)
                            } else {
                                eventFlow.tryEmit(msg.event)
                            }
                        }
                        null -> Unit
                    }
                }
            }
        } catch (_: IOException) {
            // Handled as process exit below
        }

        val reason = failureText(proc)
        readyGate.completeExceptionally(IOException(reason))
        for ((_, deferred) in pending) {
            deferred.complete(HelperReply(false, reason))
        }
        pending.clear()
        if (process === proc && stateFlow.value is HelperConnectionState.Ready) {
            eventFlow.tryEmit(HelperEvent("helper_exit", listOf(reason)))
            stateFlow.value = HelperConnectionState.Failed(reason)
        }
    }

    private fun drainErrors(proc: Process) {
        try {
            proc.errorStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    synchronized(stderrTail) {
                        stderrTail.addLast(line)
                        while (stderrTail.size > 16) stderrTail.removeFirst()
                    }
                }
            }
        } catch (_: IOException) {
            // Process exited
        }
    }

    private suspend fun writeLoop(proc: Process) {
        val out = proc.outputStream
        try {
            for (line in writeQueue) {
                backlog.decrementAndGet()
                out.write((line + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } catch (_: IOException) {
            // Reader observes process exit
        }
    }

    private fun failureText(proc: Process): String {
        val exitCode = runCatching {
            proc.waitFor(1, TimeUnit.SECONDS)
            if (proc.isAlive) null else proc.exitValue()
        }.getOrNull()
        val tail = synchronized(stderrTail) { stderrTail.takeLast(4).joinToString(" ").trim() }
        return when {
            tail.isNotEmpty() -> "免 Root 引擎退出：$tail"
            exitCode != null -> "免 Root 引擎异常退出（exit=$exitCode）"
            else -> "免 Root 引擎已退出"
        }
    }

    private fun fail(reason: String): HelperConnectionState {
        process = null
        val failed = HelperConnectionState.Failed(reason)
        stateFlow.value = failed
        return failed
    }

    private fun teardown() {
        process?.let { runCatching { it.destroy() } }
        process = null
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        for ((_, deferred) in pending) {
            deferred.complete(HelperReply(false, "免 Root 引擎已关闭"))
        }
        pending.clear()
        while (writeQueue.tryReceive().isSuccess) {
            backlog.set(0)
        }
        synchronized(stderrTail) { stderrTail.clear() }
    }

    companion object {
        private const val MAX_BACKLOG = 128
    }
}
