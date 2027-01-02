package io.opendroid.guest

import android.system.Os
import io.opendroid.engine.api.AtomicFiles
import java.io.File

/**
 * Android 13 (API 33) compatibility patches for modern GKI and non-GKI host kernels:
 * - Clamps `libvintf.so::gkiAndroidReleaseToLevel` abort on newer host GKI releases.
 * - Relaxes VINTF compatibility matrix kernel/HIDL entries so `VintfObject.verifyWithoutAvb()`
 *   succeeds without boot warning dialogs on `user/release-keys` builds.
 * - Neutralizes `mdnsd` FD_SET FORTIFY aborts on high container FDs.
 */
internal object Android13CompatPatcher {
    fun applyAll(rootfs: File, chmodFn: (File, Int) -> Unit) {
        patchLibvintfGkiCompat(rootfs, chmodFn)
        relaxLegacyCompatMatrixEntries(rootfs, chmodFn)
        patchMdnsService(rootfs, chmodFn)
    }

    private fun patchLibvintfGkiCompat(rootfs: File, chmodFn: (File, Int) -> Unit) {
        val lib = File(rootfs, "system/lib64/libvintf.so")
        if (!lib.isFile) return
        val bytes = runCatching { lib.readBytes() }.getOrNull() ?: return
        val patched = patchLibvintfGkiLevelClamp(bytes) ?: return
        AtomicFiles.writeBytes(lib, patched, chmodFn, GuestOverlayProvisioner.MODE_FILE)
    }

    private fun relaxLegacyCompatMatrixEntries(rootfs: File, chmodFn: (File, Int) -> Unit) {
        val dir = rootfs.resolve("system/etc/vintf")
        val hostKernel = detectHostKernelMajorMinor()
        for (level in 3..6) {
            dir.resolve("compatibility_matrix.$level.xml").patchIfPresent(chmodFn) { xml ->
                var updated = if (level == 3) xml.withOptionalLegacyHidlHals() else xml
                updated = stripKernelConfigBlocksForHost(updated, hostKernel)
                updated
            }
        }
        dir.resolve("compatibility_matrix.device.xml").patchIfPresent(chmodFn) { xml ->
            xml.replace(
                Regex("""<kernel-sepolicy-version>\d+</kernel-sepolicy-version>"""),
                "<kernel-sepolicy-version>0</kernel-sepolicy-version>",
            )
        }
        dir.resolve("compatibility_matrix.7.xml").patchIfPresent(chmodFn) { xml ->
            ensureHostKernelInCompatMatrix7(
                stripKernelConfigBlocksForHost(xml, hostKernel),
                hostKernel,
            )
        }
        rootfs.resolve("vendor/etc/vintf/manifest.xml").patchIfPresent(chmodFn) { xml ->
            ensureKernelTargetLevelInDeviceManifest(xml, targetLevel = 7)
        }
    }

    private fun detectHostKernelMajorMinor(): String? {
        val release = runCatching { Os.uname().release }.getOrNull() ?: return null
        val m = Regex("""^(\d+\.\d+)""").find(release) ?: return null
        return "${m.groupValues[1]}.0"
    }

    private fun patchMdnsService(rootfs: File, chmodFn: (File, Int) -> Unit) {
        rootfs.resolve("system/etc/init/mdnsd.rc").patchIfPresent(chmodFn) { rc ->
            val service = Regex("""(?m)^[ \t]*service[ \t]+mdnsd[ \t]+/system/bin/mdnsd[ \t]*$""")
                .find(rc) ?: return@patchIfPresent rc
            val next = Regex("""(?m)^[ \t]*(?:service|on|import)[ \t]""")
                .find(rc, service.range.last + 1)
            val replacement = """
                service mdnsd /system/bin/true
                    class main
                    user mdnsr
                    group inet
                    disabled
                    oneshot
            """.trimIndent() + "\n"
            rc.replaceRange(service.range.first, next?.range?.first ?: rc.length, replacement)
        }
    }

    fun patchLibvintfGkiLevelClamp(elfBytes: ByteArray): ByteArray? {
        if (elfBytes.size < 16) return null
        var matchOffset = -1
        var i = 0
        while (i <= elfBytes.size - 16) {
            val w0 = readLe32(elfBytes, i)
            if (w0 == 0xaa0003f4.toInt() &&
                readLe32(elfBytes, i + 4) == 0xd1001813.toInt() &&
                readLe32(elfBytes, i + 8) == 0xf100227f.toInt() &&
                (readLe32(elfBytes, i + 12) and 0xFF00001F.toInt()) == 0x54000002
            ) {
                if (matchOffset >= 0) return null
                matchOffset = i
            }
            i += 4
        }
        if (matchOffset < 0) return null
        val copy = elfBytes.copyOf()
        writeLe32(copy, matchOffset, 0xd28000f4.toInt())
        writeLe32(copy, matchOffset + 12, 0x9a943273.toInt())
        return copy
    }

    fun ensureKernelTargetLevelInDeviceManifest(xml: String, targetLevel: Int = 7): String {
        if (Regex("""<kernel\b""").containsMatchIn(xml)) return xml
        val closeIdx = xml.lastIndexOf("</manifest>")
        if (closeIdx < 0) return xml
        val prefix = if (closeIdx > 0 && xml[closeIdx - 1] != '\n') "\n" else ""
        return xml.substring(0, closeIdx) +
            "$prefix    <kernel target-level=\"$targetLevel\"/>\n" +
            xml.substring(closeIdx)
    }

    fun stripKernelConfigBlocksForHost(xml: String, hostKernelVersion: String?): String {
        if (hostKernelVersion.isNullOrBlank()) return xml
        val majorMinor = Regex("""^(\d+\.\d+)""").find(hostKernelVersion)?.groupValues?.get(1)
            ?: return xml
        val escaped = Regex.escape(majorMinor)
        val pattern = Regex(
            """[ \t]*<kernel\b[^>]*\bversion\s*=\s*["']$escaped\.\d+["'][^>]*[^/]>(?:(?!</kernel>).)*?</kernel>\s*\n?""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )
        return pattern.replace(xml, "")
    }

    fun ensureHostKernelInCompatMatrix7(xml: String, hostKernelVersion: String?): String {
        val closeIdx = xml.lastIndexOf("</compatibility-matrix>")
        if (closeIdx < 0) return xml
        val versions = linkedSetOf("6.1.0", "6.6.0", "6.12.0")
        if (!hostKernelVersion.isNullOrBlank()) versions.add(hostKernelVersion)
        val additions = buildString {
            for (ver in versions) {
                val tag = """<kernel version="$ver" level="7"/>"""
                if (!xml.contains("""<kernel version="$ver"""")) {
                    append("    ").append(tag).append('\n')
                }
            }
        }
        if (additions.isEmpty()) return xml
        return xml.substring(0, closeIdx) + additions + xml.substring(closeIdx)
    }

    private fun readLe32(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8) or
            ((buf[off + 2].toInt() and 0xFF) shl 16) or
            ((buf[off + 3].toInt() and 0xFF) shl 24)

    private fun writeLe32(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }
}
