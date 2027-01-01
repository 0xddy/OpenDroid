package io.opendroid.engine.wayondroid

import io.opendroid.engine.api.EngineExecResult
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import java.util.Locale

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

    fun escape(text: String): String {
        val out = StringBuilder(text.length)
        for (c in text) {
            when (c) {
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\\' -> out.append("\\\\")
                else -> out.append(c)
            }
        }
        return out.toString()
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
        (listOf(id, command) + args.map(::escape)).joinToString("\t")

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

    fun touchLine(action: TouchAction, actionIndex: Int, contacts: List<TouchContact>): String {
        val sb = StringBuilder("touch ")
            .append(action.protocolCode)
            .append(' ')
            .append(actionIndex)
            .append(' ')
            .append(contacts.size)
        for (contact in contacts) {
            sb.append(' ').append(contact.id).append(' ')
            sb.append(
                String.format(
                    Locale.ROOT,
                    "%.4f %.4f",
                    contact.normalizedX.coerceIn(0f, 1f),
                    contact.normalizedY.coerceIn(0f, 1f),
                ),
            )
        }
        return sb.toString()
    }

    fun keyLine(keyCode: Int, down: Boolean): String = "key $keyCode ${if (down) 1 else 0}"

    fun textLine(text: String): String = "text " + escape(text)
}
