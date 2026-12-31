package io.opendroid.guest

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Offline, zero-fingerprint LSPosed (Vector v2.2) overlay provisioner for rootless containers.
 *
 * Stages Vector's ARM64 16 KB-aligned Zygisk module, daemon, framework DEX, Dobby, and neutral
 * `libzygote_bridge.so` into `rootfs/system/`, and arms `LD_PRELOAD` exclusively on the primary
 * `service zygote` entry inside `init.zygote64*.rc` (preserving pristine backups outside `rootfs`
 * for lossless rollback whenever LSPosed is disabled).
 */
class LSPosedOverlayInstaller(
    private val openAsset: (String) -> InputStream,
    private val chmodFn: (File, Int) -> Unit,
) {
    fun apply(
        instanceDir: File,
        rootfs: File,
        enabled: Boolean,
    ) {
        if (!enabled) {
            rollback(instanceDir, rootfs)
            return
        }

        // Stage native libraries into /system/lib64 (all ARM64 16 KB aligned).
        copyAsset("guest/libzygote_bridge.so", File(rootfs, LIB_BRIDGE_REL), GuestOverlayProvisioner.MODE_FILE)
        copyAsset("addons/lsposed/libvector_zygisk.so", File(rootfs, LIB_VECTOR_REL), GuestOverlayProvisioner.MODE_FILE)
        copyAsset("addons/lsposed/libdaemon.so", File(rootfs, LIB_DAEMON_REL), GuestOverlayProvisioner.MODE_FILE)
        copyAsset("addons/lsposed/libdobby.so", File(rootfs, LIB_DOBBY_REL), GuestOverlayProvisioner.MODE_FILE)

        // Stage module payload under neutral /system/etc/xposed/.
        copyAsset("addons/lsposed/daemon.apk", File(rootfs, "$MODULE_DIR_REL/daemon.apk"), GuestOverlayProvisioner.MODE_FILE)
        copyAsset("addons/lsposed/manager.apk", File(rootfs, "$MODULE_DIR_REL/manager.apk"), GuestOverlayProvisioner.MODE_FILE)
        copyAsset(
            "addons/lsposed/framework/vector.dex",
            File(rootfs, "$MODULE_DIR_REL/framework/vector.dex"),
            GuestOverlayProvisioner.MODE_FILE,
        )
        copyAsset("addons/lsposed/module.prop", File(rootfs, "$MODULE_DIR_REL/module.prop"), GuestOverlayProvisioner.MODE_FILE)

        writeTextAtomically(
            File(rootfs, "$MODULE_DIR_REL/start_daemon.sh"),
            START_DAEMON_SCRIPT,
            GuestOverlayProvisioner.MODE_EXEC,
        )
        writeTextAtomically(
            File(rootfs, INIT_RC_REL),
            INIT_RC_CONTENT,
            GuestOverlayProvisioner.MODE_FILE,
        )

        patchZygoteInitRc(instanceDir, rootfs)
    }

    private fun rollback(instanceDir: File, rootfs: File) {
        restoreZygoteInitRc(instanceDir, rootfs)
        for (rel in listOf(LIB_BRIDGE_REL, LIB_VECTOR_REL, LIB_DAEMON_REL, LIB_DOBBY_REL, INIT_RC_REL)) {
            runCatching { Files.deleteIfExists(File(rootfs, rel).toPath()) }
        }
        val moduleDir = File(rootfs, MODULE_DIR_REL)
        if (moduleDir.exists()) {
            runCatching { moduleDir.deleteRecursively() }
        }
    }

    private fun patchZygoteInitRc(instanceDir: File, rootfs: File) {
        val backupRoot = File(instanceDir, BACKUP_ROOT_REL)
        for (rel in ZYGOTE_RC_CANDIDATES) {
            val target = File(rootfs, rel)
            if (!target.isFile) continue
            val backup = File(backupRoot, rel)
            val original = if (backup.isFile) {
                backup.readText(Charsets.UTF_8)
            } else {
                val orig = target.readText(Charsets.UTF_8)
                writeTextAtomically(backup, orig, GuestOverlayProvisioner.MODE_FILE)
                orig
            }
            val patched = injectZygotePreload(original)
            if (patched != runCatching { target.readText(Charsets.UTF_8) }.getOrNull()) {
                writeTextAtomically(target, patched, GuestOverlayProvisioner.MODE_FILE)
            }
        }
    }

    private fun restoreZygoteInitRc(instanceDir: File, rootfs: File) {
        val backupRoot = File(instanceDir, BACKUP_ROOT_REL)
        for (rel in ZYGOTE_RC_CANDIDATES) {
            val target = File(rootfs, rel)
            val backup = File(backupRoot, rel)
            if (backup.isFile && target.isFile) {
                val orig = runCatching { backup.readText(Charsets.UTF_8) }.getOrNull() ?: continue
                if (orig != runCatching { target.readText(Charsets.UTF_8) }.getOrNull()) {
                    writeTextAtomically(target, orig, GuestOverlayProvisioner.MODE_FILE)
                }
            }
        }
    }

    private fun copyAsset(assetPath: String, dest: File, mode: Int) {
        val parent = dest.parentFile ?: throw IOException("Missing parent for ${dest.absolutePath}")
        parent.mkdirs()
        val tmp = File(parent, ".${dest.name}.tmp.${System.nanoTime()}")
        try {
            openAsset(assetPath).use { input ->
                tmp.outputStream().buffered(128 * 1024).use { output ->
                    input.copyTo(output, bufferSize = 128 * 1024)
                }
            }
            chmodFn(tmp, mode)
            moveReplacing(tmp, dest)
            chmodFn(dest, mode)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
            if (e is IOException) throw e
            throw IOException("Failed to stage LSPosed asset $assetPath: ${e.message}", e)
        }
    }

    private fun writeTextAtomically(dest: File, content: String, mode: Int) {
        val parent = dest.parentFile ?: throw IOException("Missing parent for ${dest.absolutePath}")
        parent.mkdirs()
        val tmp = File(parent, ".${dest.name}.tmp.${System.nanoTime()}")
        try {
            tmp.writeText(content, Charsets.UTF_8)
            chmodFn(tmp, mode)
            moveReplacing(tmp, dest)
            chmodFn(dest, mode)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
            if (e is IOException) throw e
            throw IOException("Failed to write ${dest.name}: ${e.message}", e)
        }
    }

    private fun moveReplacing(tmp: File, dest: File) {
        try {
            Files.move(
                tmp.toPath(),
                dest.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private const val BACKUP_ROOT_REL = "rootless/.orig_props"
        private const val MODULE_DIR_REL = "system/etc/xposed"
        private const val INIT_RC_REL = "system/etc/init/init.xposed.rc"
        private const val LIB_BRIDGE_REL = "system/lib64/libzygote_bridge.so"
        private const val LIB_VECTOR_REL = "system/lib64/libvector_zygisk.so"
        private const val LIB_DAEMON_REL = "system/lib64/libdaemon.so"
        private const val LIB_DOBBY_REL = "system/lib64/libdobby.so"
        private const val PRELOAD_LINE = "    setenv LD_PRELOAD /system/lib64/libzygote_bridge.so"

        private val ZYGOTE_RC_CANDIDATES = listOf(
            "system/etc/init/hw/init.zygote64.rc",
            "system/etc/init/hw/init.zygote64_32.rc",
        )

        private val START_DAEMON_SCRIPT = """
            #!/system/bin/sh
            mkdir -p /data/adb/xposed/framework /data/adb/lspd/config /data/adb/lspd/log
            cp -f /system/etc/xposed/daemon.apk /data/adb/xposed/daemon.apk
            cp -f /system/etc/xposed/manager.apk /data/adb/xposed/manager.apk
            cp -f /system/etc/xposed/module.prop /data/adb/xposed/module.prop
            cp -f /system/etc/xposed/framework/vector.dex /data/adb/xposed/framework/vector.dex
            chmod 0644 /data/adb/xposed/daemon.apk /data/adb/xposed/manager.apk /data/adb/xposed/module.prop /data/adb/xposed/framework/vector.dex
            cd /data/adb/xposed || exit 1
            wait_count=0
            while [ ! -S "/dev/socket/zygote" ] && [ "${'$'}wait_count" -lt 100 ]; do
                sleep 0.1
                wait_count=${'$'}((wait_count + 1))
            done
            exec /system/bin/app_process64 \
                -Djava.class.path=/data/adb/xposed/daemon.apk \
                -Djava.library.path=/system/lib64 \
                /system/bin --nice-name=vectord \
                org.matrix.vector.daemon.VectorDaemon --system-server-max-retry=3
        """.trimIndent() + "\n"

        private val INIT_RC_CONTENT = """
            on post-fs-data
                mkdir /data/adb 0700 root root
                mkdir /data/adb/xposed 0755 root root
                mkdir /data/adb/xposed/framework 0755 root root
                mkdir /data/adb/lspd 0755 root root
                mkdir /data/adb/lspd/config 0755 root root
                mkdir /data/adb/lspd/log 0755 root root

            service xposed_daemon /system/etc/xposed/start_daemon.sh
                class main
                user root
                group root
        """.trimIndent() + "\n"

        /**
         * Injects `setenv LD_PRELOAD /system/lib64/libzygote_bridge.so` right under the primary
         * `service zygote /system/bin/app_process64 ...` definition without affecting secondary
         * zygotes (`zygote_secondary`, `webview_zygote`). Idempotent.
         */
        fun injectZygotePreload(rcText: String): String {
            if (rcText.contains(PRELOAD_LINE)) return rcText
            val lines = rcText.lines()
            val out = ArrayList<String>(lines.size + 1)
            var injected = false
            for (line in lines) {
                out.add(line)
                val trimmed = line.trimStart()
                if (!injected && trimmed.startsWith("service zygote ") && "app_process64" in trimmed) {
                    out.add(PRELOAD_LINE)
                    injected = true
                }
            }
            return out.joinToString("\n")
        }
    }
}
