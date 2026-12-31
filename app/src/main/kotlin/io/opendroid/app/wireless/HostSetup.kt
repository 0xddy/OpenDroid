package io.opendroid.app.wireless

import io.opendroid.app.PHANTOM_FLAG
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream

internal class SetupFailure(message: String) : Exception(message)

// No user-provided shell strings or paths. Keep the backup and file format
// interoperable with scripts/prepare_r14_host.py.
internal enum class HostCommand(val command: String, val maxBytes: Int = 256) {
    KERNEL("uname -r && uname -v"),
    CONFIG("cat /proc/config.gz", 1024 * 1024),
    POLICY("cat /sys/fs/selinux/policyvers"),
    MONITOR("settings get global $PHANTOM_FLAG"),
    DISABLE("settings put global $PHANTOM_FLAG false"),
    REMOVE("settings delete global $PHANTOM_FLAG"),
    ENABLE("settings put global $PHANTOM_FLAG true"),
    ONE("settings put global $PHANTOM_FLAG 1"),
}

internal fun InputStream.readBounded(maxBytes: Int): ByteArray {
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) return result.toByteArray()
        if (count > maxBytes - result.size()) throw SetupFailure("宿主返回的数据过大，已停止操作。")
        result.write(buffer, 0, count)
    }
}

internal class HostSetup(private val files: File, private val kernel: String) {
    private val info = File(files, "kernel-info")
    private val marker = File(info, "kernel")
    private val backup = File(files, "original-phantom-monitor")

    val canRestore get() = backup.isFile
    fun isCurrent() = runCatching {
        marker.length() in 1..256 && marker.readText() == kernel &&
            File(info, "config.gz").length() in 1..1048576 && File(info, "policyvers").length() in 1..5
    }.getOrDefault(false)

    fun importKernel(run: (HostCommand) -> ByteArray) {
        if (run(HostCommand.KERNEL).decodeToString() != kernel) {
            throw SetupFailure("内核版本与本机不符，已停止导入。")
        }
        val policy = run(HostCommand.POLICY)
        val config = run(HostCommand.CONFIG)
        val valid = Regex("[1-9][0-9]{0,3}\n?").matches(policy.decodeToString()) &&
            config.size in 1..1048576 && runCatching {
                GZIPInputStream(config.inputStream()).use {
                    "\nCONFIG_ARM64=y\n" in it.readBounded(4 * 1024 * 1024).decodeToString()
                }
            }.getOrDefault(false)
        if (!valid) throw SetupFailure("内核配置或策略版本无效。部分系统不允许读取这些文件。")

        // Remove the validity marker only after both inputs have been checked.
        // A partial write must never be accepted by the native launcher.
        check(info.isDirectory || info.mkdirs())
        check(!marker.exists() || marker.delete())
        File(info, "config.gz").replaceWith(config)
        File(info, "policyvers").replaceWith(policy)
        marker.replaceWith(kernel.encodeToByteArray())
    }

    fun changeMonitor(restore: Boolean, run: (HostCommand) -> ByteArray): String {
        fun current() = run(HostCommand.MONITOR).decodeToString().trim()
        val before = current()
        val original = if (backup.isFile && backup.length() in 1..8) backup.readText().trim() else null
        val target: String
        val command: HostCommand
        if (restore) {
            command = when (original) {
                "null" -> HostCommand.REMOVE
                "true" -> HostCommand.ENABLE
                "1" -> HostCommand.ONE
                else -> throw SetupFailure("没有有效的原设置备份。")
            }
            if (before == original) {
                check(backup.delete())
                return "宿主已处于原设置，已清除备份。"
            }
            if (before != "false") throw SetupFailure("宿主设置已由其他操作更改，未覆盖新值。")
            target = original
        } else {
            if (before == "false" || before == "0") return "子进程监控已停用，未更改原设置。"
            if (before !in setOf("null", "true", "1") || (backup.exists() && original != before)) {
                throw SetupFailure("设置值未知或已有其他备份，未更改宿主。")
            }
            if (!backup.exists()) backup.replaceWith(before.encodeToByteArray())
            command = HostCommand.DISABLE
            target = "false"
        }
        run(command)
        if (current() != target) throw SetupFailure("系统未应用更改，已保留原值备份。请检查开发者选项。")
        if (restore) check(backup.delete())
        return if (restore) "已恢复宿主原设置。" else "已停用子进程限制，原设置已备份。"
    }

    private fun File.replaceWith(bytes: ByteArray) {
        val tmp = File.createTempFile("od-", ".part", parentFile)
        try {
            tmp.outputStream().use { it.write(bytes); it.fd.sync() }
            check(tmp.readBytes().contentEquals(bytes) && tmp.renameTo(this))
        } finally {
            tmp.delete()
        }
    }
}
