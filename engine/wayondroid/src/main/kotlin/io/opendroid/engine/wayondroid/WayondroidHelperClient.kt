package io.opendroid.engine.wayondroid

import io.opendroid.engine.api.CompletionRuntime
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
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
    private val completions: CompletionRuntime = CompletionRuntime(scope),
    private val spawn: () -> Process,
) {
    /**
     * Per-connection isolated state so an exiting reader/writer from a stale process
     * can never cancel or wipe pending requests of a newly established connection.
     */
    private data class Outbound(val id: String?, var line: String, val moveFor: String?)

    private class ConnectionSession(val process: Process) {
        val pending = ConcurrentHashMap<String, CompletionRuntime.Request<HelperReply>>()
        private val queue = ArrayDeque<Outbound>()
        val writable = Channel<Unit>(Channel.CONFLATED)
        val exited = CompletableDeferred<Unit>()
        private var closed = false
        val stderrTail = ArrayDeque<String>()
        var jobs: List<Job> = emptyList()

        // Only adjacent moves for the same guest may replace each other.
        // A key, pointer transition or request is always an ordering barrier.
        fun enqueue(
            line: String,
            id: String? = null,
            moveFor: String? = null,
            control: Boolean = false,
        ): Boolean = synchronized(queue) {
            if (closed) return false
            if (moveFor != null && queue.lastOrNull()?.moveFor == moveFor) {
                queue.last().line = line
                return true
            }
            if (queue.size >= MAX_BACKLOG && !control && (id != null || moveFor != null)) return false
            if (queue.size >= MAX_BACKLOG + CONTROL_RESERVE) {
                val index = queue.indexOfFirst { it.moveFor != null }
                if (index < 0) return false
                queue.removeAt(index)
            }
            queue.addLast(Outbound(id, line, moveFor))
            writable.trySend(Unit)
            true
        }

        fun batch(): String = synchronized(queue) {
            buildString {
                while (queue.isNotEmpty() && length < 16_384) {
                    val next = queue.removeFirst()
                    if (next.id == null || pending.containsKey(next.id)) appendLine(next.line)
                }
                if (queue.isNotEmpty()) writable.trySend(Unit)
            }
        }

        fun finish(reason: String) {
            synchronized(queue) {
                closed = true
                queue.clear()
                writable.close()
            }
            failAllPending(reason)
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
            finish(reason)
        }
    }

    private val connectLock = Mutex()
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

        var starting: Process? = null
        val proc = try {
            withContext(Dispatchers.IO) { spawn().also { starting = it } }
        } catch (e: CancellationException) {
            starting?.destroy()
            stateFlow.value = HelperConnectionState.Idle
            throw e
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
        session.enqueue(
            WayondroidHelperProtocol.encodeRequest("-", command, args.toList()),
            moveFor = if (droppable) args.firstOrNull() else null,
        )
    }

    suspend fun shutdown() {
        val session = activeSession
        if (session != null && stateFlow.value is HelperConnectionState.Ready && session.process.isAlive) {
            rawRequest(session, "quit", emptyList(), 8_000L)
        }
        if (session != null) withTimeoutOrNull(12_000L) { session.exited.await() }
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
        val lane = if (command in CANCELLABLE) CompletionRuntime.Lane.DATA else CompletionRuntime.Lane.CONTROL
        return withTimeoutOrNull(timeoutMs) {
            completions.submit<HelperReply>(lane) { request ->
                val id = request.id.toString()
                val line = WayondroidHelperProtocol.encodeRequest(id, command, args)
                session.pending[id] = request
                if (!session.enqueue(line, id, control = lane == CompletionRuntime.Lane.CONTROL)) {
                    session.pending.remove(id, request)
                    request.complete(HelperReply(false, "免 Root 引擎连接已关闭或请求队列已满"))
                } else {
                    request.onCancel {
                        if (session.pending.remove(id, request) && command in CANCELLABLE) {
                            session.enqueue(WayondroidHelperProtocol.encodeRequest("-", "cancel", listOf(id)))
                        }
                    }
                }
            }
        } ?: HelperReply(false, "免 Root 引擎命令超时（$command）", timedOut = true)
    }

    private suspend fun readLoop(session: ConnectionSession, readyGate: CompletableDeferred<Unit>) {
        try {
            session.process.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    when (val msg = WayondroidHelperProtocol.parseLine(line)) {
                        is HelperMessage.Reply -> session.pending.remove(msg.id)?.complete(msg.reply)
                        is HelperMessage.Event -> {
                            if (msg.event.name == "ready") {
                                readyGate.complete(Unit)
                            } else if (activeSession === session) {
                                eventFlow.emit(msg.event)
                            }
                        }
                        null -> Unit
                    }
                }
            }
        } catch (_: IOException) {
            // Handled as process exit below
        }

        session.exited.complete(Unit)
        val reason = failureText(session)
        readyGate.completeExceptionally(IOException(reason))
        session.finish(reason)
        if (activeSession === session && stateFlow.value is HelperConnectionState.Ready) {
            eventFlow.emit(HelperEvent("helper_exit", listOf(reason)))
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
            for (signal in session.writable) {
                val batch = session.batch()
                if (batch.isEmpty()) continue
                out.write(batch.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } catch (_: IOException) {
            session.finish("免 Root 引擎写入失败")
        }
    }

    private fun failureText(session: ConnectionSession): String {
        val proc = session.process
        val exitCode = runCatching { proc.exitValue() }.getOrNull()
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
        private const val CONTROL_RESERVE = 64
        private val CANCELLABLE = setOf("exec", "diag", "apps", "launch")
    }
}
