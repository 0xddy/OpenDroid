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
    /**
     * Per-connection isolated state so an exiting reader/writer from a stale process
     * can never cancel or wipe pending requests of a newly established connection.
     */
    private class ConnectionSession(val process: Process) {
        val pending = ConcurrentHashMap<String, CompletableDeferred<HelperReply>>()
        val writeQueue = Channel<String>(Channel.UNLIMITED)
        val backlog = AtomicInteger(0)
        val stderrTail = ArrayDeque<String>()
        var jobs: List<Job> = emptyList()

        fun enqueue(line: String) {
            backlog.incrementAndGet()
            if (writeQueue.trySend(line).isFailure) {
                backlog.decrementAndGet()
            }
        }

        fun failAllPending(reason: String) {
            val keys = pending.keys.toList()
            for (key in keys) {
                pending.remove(key)?.complete(HelperReply(false, reason))
            }
        }

        fun close(reason: String) {
            runCatching { process.destroy() }
            jobs.forEach { it.cancel() }
            jobs = emptyList()
            writeQueue.close()
            backlog.set(0)
            failAllPending(reason)
        }
    }

    private val connectLock = Mutex()
    private val nextId = AtomicLong(1L)
    private val eventFlow = MutableSharedFlow<HelperEvent>(extraBufferCapacity = 256)
    private val stateFlow = MutableStateFlow<HelperConnectionState>(HelperConnectionState.Idle)

    @Volatile
    private var activeSession: ConnectionSession? = null

    val events: SharedFlow<HelperEvent> = eventFlow.asSharedFlow()
    val state: StateFlow<HelperConnectionState> = stateFlow.asStateFlow()
    val isReady: Boolean
        get() {
            val session = activeSession ?: return false
            return stateFlow.value is HelperConnectionState.Ready && session.process.isAlive
        }

    suspend fun connect(timeoutMs: Long = 30_000L): HelperConnectionState = connectLock.withLock {
        val existing = activeSession
        if (existing != null && stateFlow.value is HelperConnectionState.Ready && existing.process.isAlive) {
            return@withLock stateFlow.value
        }
        teardownActiveLocked("重新建立连接")
        stateFlow.value = HelperConnectionState.Starting

        val proc = try {
            spawn()
        } catch (e: IOException) {
            return@withLock failLocked("无法启动 Wayondroid 免 Root 进程：${e.message}")
        } catch (e: SecurityException) {
            return@withLock failLocked("系统拒绝启动 Wayondroid 免 Root 进程：${e.message}")
        }

        val session = ConnectionSession(proc)
        activeSession = session
        val readyGate = CompletableDeferred<Unit>()
        session.jobs = listOf(
            scope.launch(Dispatchers.IO) { readLoop(session, readyGate) },
            scope.launch(Dispatchers.IO) { drainErrors(session) },
            scope.launch(Dispatchers.IO) { writeLoop(session) },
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
            val reason = if (!proc.isAlive) failureText(session) else "等待免 Root 引擎就绪超时"
            teardownActiveLocked(reason)
            return@withLock failLocked(reason)
        }

        val hello = rawRequest(session, "hello", emptyList(), 10_000L)
        val uid = WayondroidHelperProtocol.parseKeyValues(hello.payload)["uid"]?.toIntOrNull()
        if (!hello.ok || uid == null) {
            val reason = "免 Root 引擎握手失败：${hello.payload}"
            teardownActiveLocked(reason)
            return@withLock failLocked(reason)
        }
        stateFlow.value = HelperConnectionState.Ready(uid)
        stateFlow.value
    }

    suspend fun request(command: String, vararg args: String, timeoutMs: Long = 20_000L): HelperReply {
        val session = activeSession
        if (session == null || stateFlow.value !is HelperConnectionState.Ready || !session.process.isAlive) {
            return HelperReply(false, "Wayondroid 免 Root 引擎尚未就绪")
        }
        return rawRequest(session, command, args.toList(), timeoutMs)
    }

    fun send(command: String, vararg args: String, droppable: Boolean = false) {
        val session = activeSession ?: return
        if (stateFlow.value !is HelperConnectionState.Ready || !session.process.isAlive) return
        if (droppable && session.backlog.get() > MAX_BACKLOG) return
        session.enqueue(WayondroidHelperProtocol.encodeRequest("-", command, args.toList()))
    }

    suspend fun shutdown() {
        val session = activeSession
        if (session != null && stateFlow.value is HelperConnectionState.Ready && session.process.isAlive) {
            rawRequest(session, "quit", emptyList(), 8_000L)
        }
        delay(100L)
        connectLock.withLock {
            teardownActiveLocked("免 Root 引擎已关闭")
            stateFlow.value = HelperConnectionState.Idle
        }
    }

    private suspend fun rawRequest(
        session: ConnectionSession,
        command: String,
        args: List<String>,
        timeoutMs: Long,
    ): HelperReply {
        val id = nextId.getAndIncrement().toString()
        val deferred = CompletableDeferred<HelperReply>()
        session.pending[id] = deferred
        session.enqueue(WayondroidHelperProtocol.encodeRequest(id, command, args))
        val reply = withTimeoutOrNull(timeoutMs) { deferred.await() }
        session.pending.remove(id)
        return reply ?: HelperReply(false, "免 Root 引擎命令超时（$command）", timedOut = true)
    }

    private fun readLoop(session: ConnectionSession, readyGate: CompletableDeferred<Unit>) {
        try {
            session.process.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    when (val msg = WayondroidHelperProtocol.parseLine(line)) {
                        is HelperMessage.Reply -> session.pending.remove(msg.id)?.complete(msg.reply)
                        is HelperMessage.Event -> {
                            if (msg.event.name == "ready") {
                                readyGate.complete(Unit)
                            } else if (activeSession === session) {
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

        val reason = failureText(session)
        readyGate.completeExceptionally(IOException(reason))
        session.failAllPending(reason)
        if (activeSession === session && stateFlow.value is HelperConnectionState.Ready) {
            eventFlow.tryEmit(HelperEvent("helper_exit", listOf(reason)))
            stateFlow.value = HelperConnectionState.Failed(reason)
        }
    }

    private fun drainErrors(session: ConnectionSession) {
        try {
            session.process.errorStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    synchronized(session.stderrTail) {
                        session.stderrTail.addLast(line)
                        while (session.stderrTail.size > 16) session.stderrTail.removeFirst()
                    }
                }
            }
        } catch (_: IOException) {
            // Process exited
        }
    }

    private suspend fun writeLoop(session: ConnectionSession) {
        val out = session.process.outputStream
        try {
            for (line in session.writeQueue) {
                session.backlog.decrementAndGet()
                out.write((line + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } catch (_: IOException) {
            // Reader observes process exit
        }
    }

    private fun failureText(session: ConnectionSession): String {
        val proc = session.process
        val exitCode = runCatching {
            proc.waitFor(1, TimeUnit.SECONDS)
            if (proc.isAlive) null else proc.exitValue()
        }.getOrNull()
        val tail = synchronized(session.stderrTail) { session.stderrTail.takeLast(4).joinToString(" ").trim() }
        return when {
            exitCode == 137 -> "免 Root 引擎异常退出（exit=137）" + if (tail.isEmpty()) "" else " $tail"
            tail.isNotEmpty() -> "免 Root 引擎退出：$tail"
            exitCode != null -> "免 Root 引擎异常退出（exit=$exitCode）"
            else -> "免 Root 引擎已退出"
        }
    }

    private fun failLocked(reason: String): HelperConnectionState {
        val failed = HelperConnectionState.Failed(reason)
        stateFlow.value = failed
        return failed
    }

    private fun teardownActiveLocked(reason: String) {
        val session = activeSession
        activeSession = null
        session?.close(reason)
    }

    companion object {
        private const val MAX_BACKLOG = 128
    }
}
