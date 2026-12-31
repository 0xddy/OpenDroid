package io.opendroid.app.wireless

import io.opendroid.app.PHANTOM_FLAG
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream

private const val PROCESS_CONFIG = "activity_manager max_phantom_processes"
private const val LIMIT_BACKUP = "cap-null"
internal const val PROCESS_LIMIT = 160

internal class SetupFailure(message: String) : Exception(message)

// No user-provided shell strings or paths. Keep the backup and file format
// interoperable with scripts/prepare_r14_host.py.
internal enum class HostCommand(val command: String, val maxBytes: Int = 256) {
    KERNEL("uname -r && uname -v"),
    CONFIG("cat /proc/config.gz", 1024 * 1024),
    POLICY("cat /sys/fs/selinux/policyvers"),
    LIMIT("device_config get $PROCESS_CONFIG"),
    ACTIVE_LIMIT("dumpsys activity settings | grep -m1 '^[[:space:]]*max_phantom_processes='"),
    RAISE("device_config put $PROCESS_CONFIG $PROCESS_LIMIT"),
    RESET_LIMIT("device_config delete $PROCESS_CONFIG"),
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

internal class HostSetup(files: File, private val kernel: String, bootCount: Int? = null) {
    private val info = File(files, "kernel-info")
    private val marker = File(info, "kernel")
    private val backup = File(files, "original-phantom-monitor")
    private val verified = File(files, "verified-phantom-limit")
    private val stamp = bootCount?.takeIf { it >= 0 }?.let { "$it:$PROCESS_LIMIT" }

    // The backup is written BEFORE changing DeviceConfig. Require independent
    // evidence from ActivityManager, valid only until restore or a host reboot.
    private fun ownsLimit() = backup.length() == LIMIT_BACKUP.length.toLong() && backup.readText() == LIMIT_BACKUP

    fun hasVerifiedLimit() = runCatching {
        stamp != null && ownsLimit() && verified.length() == stamp.length.toLong() && verified.readText() == stamp
    }.getOrDefault(false)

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

    fun effectiveLimit(run: (HostCommand) -> ByteArray): Int? {
        val active = try {
            run(HostCommand.ACTIVE_LIMIT).decodeToString().trim()
                .substringAfter("max_phantom_processes=", "").toIntOrNull()
        } catch (_: SetupFailure) {
            null
        }
        if (active != null && active >= PROCESS_LIMIT && stamp != null && ownsLimit()) {
            if (!hasVerifiedLimit()) verified.replaceWith(stamp.encodeToByteArray())
        } else {
            clearVerification()
        }
        return active
    }

    private fun clearVerification() = check(!verified.exists() || verified.delete())

    // A DeviceConfig write can precede ActivityManager applying it. A backup
    // protects the old value, but is never proof that the new one is active.
    fun prepareLaunch(
        kernelNeeded: Boolean,
        limitNeeded: Boolean,
        pause: (Long) -> Unit = Thread::sleep,
        run: (HostCommand) -> ByteArray,
    ) {
        if (kernelNeeded && !isCurrent()) importKernel(run)
        if (!limitNeeded || run(HostCommand.MONITOR).decodeToString().trim() in setOf("false", "0")) return
        val active = effectiveLimit(run)
            ?: throw SetupFailure("无法读取系统实际采用的子进程上限，未修改设置。请检查调试权限。")
        if (active >= PROCESS_LIMIT) return
        if (run(HostCommand.LIMIT).decodeToString().trim() != PROCESS_LIMIT.toString()) {
            changeLimit(false, run)
        }
        for (attempt in 0..8) {
            if (attempt > 0) pause(250)
            if ((effectiveLimit(run) ?: 0) >= PROCESS_LIMIT) return
        }
        throw SetupFailure("系统尚未确认子进程上限，已暂停启动。请稍后重试，或在本机准备中恢复原设置。")
    }

    // Keep monitoring enabled. Only replace an absent override and never
    // delete a value that changed after our write.
    fun changeLimit(restore: Boolean, run: (HostCommand) -> ByteArray): String {
        clearVerification()
        fun current() = run(HostCommand.LIMIT).decodeToString().trim()
        val before = current()
        val raised = PROCESS_LIMIT.toString()
        if (restore) {
            if (!backup.isFile || backup.readText() != LIMIT_BACKUP) throw SetupFailure("没有上限备份。")
            if (before == "null") {
                check(backup.delete())
                return "上限已恢复默认值，已清除备份。"
            }
            if (before != raised) throw SetupFailure("上限已由其他操作更改，未覆盖新值。")
        } else {
            if (backup.exists() || before != "null") throw SetupFailure("已有备份或自定义上限，未修改宿主。")
            if ((effectiveLimit(run) ?: 0) >= PROCESS_LIMIT) return "系统的子进程上限已经足够高，未修改设置。"
            backup.replaceWith(LIMIT_BACKUP.encodeToByteArray())
        }
        verifyChange(if (restore) HostCommand.RESET_LIMIT else HostCommand.RAISE, run,
            before, if (restore) "null" else raised, restore, ::current)
        if (restore) return "已恢复系统默认的子进程上限。"
        return if (effectiveLimit(run) == PROCESS_LIMIT) "系统已确认上限为 $raised。卸载前请恢复。"
        else "已写入上限 $raised，暂未确认系统实际采用该值。卸载前请恢复。"
    }

    fun changeMonitor(restore: Boolean, run: (HostCommand) -> ByteArray): String {
        fun current() = run(HostCommand.MONITOR).decodeToString().trim()
        val original = if (backup.isFile && backup.length() in 1..8) backup.readText().trim() else null
        if (restore && original == LIMIT_BACKUP) return changeLimit(true, run)
        val before = current()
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
        verifyChange(command, run, before, target, restore, ::current)
        return if (restore) "已恢复宿主原设置。" else "已关闭系统子进程监控并备份原值。厂商的后台限制可能仍然生效。"
    }

    private fun verifyChange(
        command: HostCommand, run: (HostCommand) -> ByteArray,
        before: String, target: String, restore: Boolean, current: () -> String,
    ) {
        // A shell can report failure after applying the write, or succeed
        // without applying it. Only a fresh read can resolve either case.
        try {
            run(command)
        } catch (_: SetupFailure) {
            // Verify below. A disconnected session must leave the backup intact.
        }
        val after = current()
        if (!restore && after == before) {
            check(backup.delete())
            throw SetupFailure("宿主未应用更改，已确认设置未变。无线调试也受系统权限限制。")
        }
        if (after != target) throw SetupFailure("未能确认更改，已保留原值备份。请检查开发者选项。")
        if (restore) check(backup.delete())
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
