package io.opendroid.app.hardware

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest
import java.util.Locale

data class GuestCallerIdentity(
    val containerUid: Int,
    val packageName: String,
    val signatureSha256: String,
)

/**
 * Host-side identity resolver for R04 guest `su` authorization.
 *
 * Resolves a guest process's authentic UID (supplied by setuid opendroid-su under tawcroot)
 * directly from `<instanceDir>/rootless/data/system/packages.list` and computes the real
 * APK signing certificate SHA-256 on the host, so unprivileged guest apps cannot spoof
 * another package name or signing digest.
 */
class GuestPackageIdentityResolver(
    private val apkSignerDigestProvider: (File) -> String?,
) {
    constructor(context: Context) : this(apkSignerDigestProvider = { apk -> extractApkCertSha256(context, apk) })

    fun resolve(instanceDir: File, callerUid: Int): GuestCallerIdentity? {
        if (callerUid <= 0) return null
        if (callerUid == 2000) {
            return GuestCallerIdentity(
                containerUid = callerUid,
                packageName = "com.android.shell",
                signatureSha256 = "guest-shell-uid-2000",
            )
        }
        val packagesList = File(instanceDir, "rootless/data/system/packages.list")
        val matchingPackages = parsePackagesForUid(packagesList, callerUid)
        if (matchingPackages.isEmpty()) return null

        val primaryPkg = matchingPackages.first()
        val apkFile = findGuestApkFile(instanceDir, primaryPkg) ?: return null
        val digest = apkSignerDigestProvider(apkFile)?.trim()?.lowercase(Locale.ROOT)
        if (digest.isNullOrBlank()) return null

        return GuestCallerIdentity(
            containerUid = callerUid,
            packageName = primaryPkg,
            signatureSha256 = digest,
        )
    }

    companion object {
        fun parsePackagesForUid(packagesListFile: File, targetUid: Int): List<String> {
            if (!packagesListFile.isFile) return emptyList()
            val out = mutableListOf<String>()
            runCatching {
                packagesListFile.useLines(Charsets.UTF_8) { lines ->
                    for (raw in lines) {
                        val parts = raw.trim().split(Regex("\\s+"))
                        if (parts.size >= 2 && parts[1].toIntOrNull() == targetUid) {
                            out.add(parts[0])
                        }
                    }
                }
            }
            return out.sorted()
        }

        fun findGuestApkFile(instanceDir: File, packageName: String): File? {
            val dataApp = File(instanceDir, "rootless/data/app")
            if (dataApp.isDirectory) {
                val prefix = "$packageName-"
                dataApp.listFiles()?.forEach { level1 ->
                    if (!level1.isDirectory) return@forEach
                    if (level1.name.startsWith(prefix)) {
                        val base = File(level1, "base.apk")
                        if (base.isFile) return base
                    }
                    level1.listFiles()?.forEach { level2 ->
                        if (level2.isDirectory && level2.name.startsWith(prefix)) {
                            val base = File(level2, "base.apk")
                            if (base.isFile) return base
                        }
                    }
                }
            }

            // Fallback for preinstalled system apps (e.g., system/priv-app/<App>/<App>.apk)
            val rootfs = File(instanceDir, "rootless/rootfs")
            val searchDirs = listOf(
                File(rootfs, "system/priv-app"),
                File(rootfs, "system/app"),
                File(rootfs, "system/product/priv-app"),
                File(rootfs, "system/product/app"),
                File(rootfs, "system/system_ext/priv-app"),
                File(rootfs, "system/system_ext/app"),
            )
            val lastSeg = packageName.substringAfterLast('.')
            for (dir in searchDirs) {
                if (!dir.isDirectory) continue
                dir.listFiles()?.forEach { appDir ->
                    if (!appDir.isDirectory) return@forEach
                    if (appDir.name.equals(packageName, ignoreCase = true) ||
                        appDir.name.equals(lastSeg, ignoreCase = true)
                    ) {
                        val apk = appDir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".apk") }
                        if (apk != null) return apk
                    }
                }
            }
            return null
        }

        @Suppress("DEPRECATION")
        fun extractApkCertSha256(context: Context, apkFile: File): String? {
            if (!apkFile.isFile) return null
            val pm = context.packageManager
            val pkgInfo = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageArchiveInfo(
                        apkFile.absolutePath,
                        PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                    )
                } else {
                    pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
                }
            }.getOrNull() ?: return null

            val sigBytes = pkgInfo.signingInfo?.let { info ->
                val list = if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
                list?.firstOrNull()?.toByteArray()
            } ?: return null

            val digest = MessageDigest.getInstance("SHA-256").digest(sigBytes)
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
