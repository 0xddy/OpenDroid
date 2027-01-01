package io.opendroid.engine.wayondroid

import io.opendroid.engine.api.EngineExecResult
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact

internal data class HelperReply(
    val ok: Boolean,
    val payload: String,
    val timedOut: Boolean = false,
)

internal fun HelperReply.toGuestExecResult(): EngineExecResult {
    if (!ok) return EngineExecResult(-1, "", payload)
    val header = payload.substringBefore('\n')
    val body = payload.substringAfter('\n', "")
    if (header == "exit=timeout") return EngineExecResult(-1, body, "客体命令超时", timedOut = true)
    val code = header.takeIf { it.startsWith("exit=") }?.removePrefix("exit=")?.toIntOrNull()
        ?: return EngineExecResult(-1, "", "无效的客体命令响应")
    return EngineExecResult(code, body)
}

internal data class HelperEvent(
    val name: String,
    val fields: List<String>,
)

internal sealed interface HelperMessage {
    data class Reply(val id: String, val reply: HelperReply) : HelperMessage

    data class Event(val event: HelperEvent) : HelperMessage
}

internal data class HelperGuestStatus(
    val state: String,
    val initPid: Int,
    val bootSeen: Boolean,
    val canPause: Boolean,
    val error: String,
)

internal object WayondroidHelperProtocol {
    const val HELPER_BINARY = "libvine_helper.so"

    fun rootlessCommand(
        nativeLibraryDir: String,
        instancesBaseDir: String,
        debugSocketPath: String? = null,
    ): List<String> {
        val cmd = mutableListOf(
            "$nativeLibraryDir/$HELPER_BINARY",
            "--rootless",
            "--base",
            instancesBaseDir,
        )
        if (!debugSocketPath.isNullOrBlank()) {
            cmd += listOf("--debug-socket", debugSocketPath)
        }
        return cmd
    }

    fun escape(text: String): String = buildString(text.length) { appendEscaped(text) }

    private fun StringBuilder.appendEscaped(text: String) {
        for (c in text) {
            when (c) {
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\\' -> append("\\\\")
                else -> append(c)
            }
        }
    }

    fun unescape(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length) {
                i++
                out.append(
                    when (val next = text[i]) {
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        else -> next
                    },
                )
            } else {
                out.append(c)
            }
            i++
        }
        return out.toString()
    }

    fun encodeRequest(id: String, command: String, args: List<String>): String =
        buildString(64) {
            append(id).append('\t').append(command)
            for (arg in args) {
                append('\t')
                appendEscaped(arg)
            }
        }

    fun parseLine(line: String): HelperMessage? {
        val fields = line.split('\t')
        if (fields.size < 2) return null
        if (fields[0] == "*") {
            return HelperMessage.Event(HelperEvent(fields[1], fields.drop(2).map(::unescape)))
        }
        if (fields.size < 3) return null
        return HelperMessage.Reply(fields[0], HelperReply(fields[1] == "ok", unescape(fields[2])))
    }

    fun parseKeyValues(payload: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (line in payload.lineSequence()) {
            val eq = line.indexOf('=')
            if (eq > 0) map[line.substring(0, eq)] = line.substring(eq + 1)
        }
        return map
    }

    fun parseStatus(payload: String): HelperGuestStatus {
        val kv = parseKeyValues(payload)
        return HelperGuestStatus(
            state = kv["state"]?.trim()?.takeIf { it.isNotEmpty() } ?: "unknown",
            initPid = kv["init_pid"]?.toIntOrNull() ?: -1,
            bootSeen = kv["boot"] == "1",
            canPause = kv["can_pause"] == "1",
            error = unescape(kv["error"].orEmpty()),
        )
    }

    // The wire format is always a normalized fraction with four decimal
    // digits. Avoid constructing a Formatter for every pointer in a MOVE.
    private fun StringBuilder.appendCoordinate(value: Float) {
        val scaled = (value.coerceIn(0f, 1f).toDouble() * 10_000 + 0.5).toInt()
        if (scaled == 10_000) {
            append("1.0000")
            return
        }
        append("0.")
        append('0' + scaled / 1000)
        append('0' + scaled / 100 % 10)
        append('0' + scaled / 10 % 10)
        append('0' + scaled % 10)
    }

    fun touchLine(action: TouchAction, actionIndex: Int, contacts: List<TouchContact>): String =
        buildString(16 + contacts.size * 18) {
            append("touch ").append(action.protocolCode).append(' ').append(actionIndex)
            append(' ').append(contacts.size)
            for (contact in contacts) {
                append(' ').append(contact.id).append(' ')
                appendCoordinate(contact.normalizedX)
                append(' ')
                appendCoordinate(contact.normalizedY)
            }
        }

    fun keyLine(keyCode: Int, down: Boolean): String = "key $keyCode ${if (down) 1 else 0}"

    fun textLine(text: String): String = "text " + escape(text)
}
