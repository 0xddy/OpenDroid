package io.opendroid.guest

import io.opendroid.engine.api.AtomicFiles
import io.opendroid.engine.api.ResolvedDeviceEnvironment
import java.io.File

/**
 * Rewrites guest `build.prop` partitions to match the target [ResolvedDeviceEnvironment]
 * while keeping lossless backups outside `rootfs` and stripping Waydroid/Lineage markers.
 */
internal object BuildPropSanitizer {
    private val PROP_REL_PATHS = listOf(
        "system/build.prop",
        "system/product/etc/build.prop",
        "system/system_ext/etc/build.prop",
        "system/system_dlkm/etc/build.prop",
        "vendor/build.prop",
        "vendor/odm/etc/build.prop",
        "vendor/odm_dlkm/etc/build.prop",
        "vendor/vendor_dlkm/etc/build.prop",
    )

    fun applyDeviceEnvironmentProps(
        instanceDir: File,
        rootfs: File,
        env: ResolvedDeviceEnvironment,
        chmodFn: (File, Int) -> Unit,
    ) {
        val backupRoot = File(instanceDir, "rootless/.orig_props")
        for (rel in PROP_REL_PATHS) {
            val target = File(rootfs, rel)
            if (!target.isFile) continue
            val backup = File(backupRoot, rel)
            val sourceText = if (backup.isFile) {
                backup.readText(Charsets.UTF_8)
            } else {
                val orig = target.readText(Charsets.UTF_8)
                AtomicFiles.writeText(backup, orig, chmodFn, GuestOverlayProvisioner.MODE_FILE)
                orig
            }

            val appendExtras = (rel == "system/product/etc/build.prop")
            val sanitized = sanitizeBuildProp(sourceText, env, appendGlobalOverrides = appendExtras)
            if (sanitized != runCatching { target.readText(Charsets.UTF_8) }.getOrNull()) {
                AtomicFiles.writeText(target, sanitized, chmodFn, GuestOverlayProvisioner.MODE_FILE)
            }
        }
        if (env.timezone.isNotBlank() && env.timezone.all { it.isLetterOrDigit() || it in "/_-+" }) {
            val tzRc = File(rootfs, "vendor/etc/init/init.tz.rc")
            tzRc.writeConfigIfChanged(
                "on post-fs-data\n    setprop persist.sys.timezone ${env.timezone}\n",
                chmodFn,
            )
        }
    }

    fun sanitizeBuildProp(
        original: String,
        env: ResolvedDeviceEnvironment,
        appendGlobalOverrides: Boolean = false,
    ): String {
        val description = "${env.productName}-${env.buildType} 13 ${env.buildId} ${env.buildIncremental} ${env.buildTags}"
        val flavor = "${env.productName}-${env.buildType}"
        val out = StringBuilder(original.length + 512)
        val seenKeys = mutableSetOf<String>()

        for (rawLine in original.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                if (!trimmed.contains("waydroid", ignoreCase = true) && !trimmed.contains("lineage", ignoreCase = true)) {
                    out.appendLine(rawLine)
                }
                continue
            }
            val eq = rawLine.indexOf('=')
            if (eq <= 0) {
                out.appendLine(rawLine)
                continue
            }
            val key = rawLine.substring(0, eq).trim()
            if (key.startsWith("ro.lineage.") || key == "ro.modversion" || key == "ro.lineagelegal.url" ||
                key.startsWith("waydroid.")
            ) {
                continue
            }
            seenKeys.add(key)

            val replacement: String? = when {
                key == "ro.product.brand" || key.matches(Regex("""^ro\.product\.[a-z_]+\.brand$""")) -> env.brand
                key == "ro.product.manufacturer" || key.matches(Regex("""^ro\.product\.[a-z_]+\.manufacturer$""")) -> env.manufacturer
                key == "ro.product.model" || key.matches(Regex("""^ro\.product\.[a-z_]+\.model$""")) -> env.model
                key == "ro.product.device" || key.matches(Regex("""^ro\.product\.[a-z_]+\.device$""")) -> env.device
                key == "ro.product.name" || key.matches(Regex("""^ro\.product\.[a-z_]+\.name$""")) -> env.productName
                key == "ro.build.product" -> env.device
                key == "ro.build.fingerprint" || key.matches(Regex("""^ro\.[a-z_]+\.build\.fingerprint$""")) -> env.buildFingerprint
                key == "ro.build.id" || key.matches(Regex("""^ro\.[a-z_]+\.build\.id$""")) -> env.buildId
                key == "ro.build.display.id" -> env.buildDisplayId
                key == "ro.build.description" -> description
                key == "ro.build.flavor" -> flavor
                key == "ro.build.tags" || key.matches(Regex("""^ro\.[a-z_]+\.build\.tags$""")) -> env.buildTags
                key == "ro.build.type" || key.matches(Regex("""^ro\.[a-z_]+\.build\.type$""")) -> env.buildType
                key == "ro.debuggable" -> "0"
                key == "ro.build.user" -> "android-build"
                key == "ro.build.host" -> "build-host"
                key == "ro.build.version.incremental" || key.matches(Regex("""^ro\.[a-z_]+\.build\.version\.incremental$""")) -> env.buildIncremental
                key == "ro.build.version.security_patch" -> env.securityPatch
                key == "ro.board.platform" || key == "ro.product.board" -> env.board
                key == "ro.hardware" -> env.hardware
                key == "ro.soc.manufacturer" -> env.socManufacturer
                key == "ro.soc.model" -> env.socModel
                key == "ro.product.locale" -> env.locale
                key == "persist.sys.timezone" -> env.timezone
                key == "persist.sys.locale" -> env.locale
                else -> null
            }

            if (replacement != null) {
                out.append(key).append('=').append(replacement).append('\n')
            } else {
                out.appendLine(rawLine)
            }
        }

        if (appendGlobalOverrides) {
            val extras = linkedMapOf(
                "ro.product.brand" to env.brand,
                "ro.product.manufacturer" to env.manufacturer,
                "ro.product.model" to env.model,
                "ro.product.device" to env.device,
                "ro.product.name" to env.productName,
                "ro.product.board" to env.board,
                "ro.board.platform" to env.board,
                "ro.hardware" to env.hardware,
                "ro.soc.manufacturer" to env.socManufacturer,
                "ro.soc.model" to env.socModel,
                "ro.build.fingerprint" to env.buildFingerprint,
                "ro.build.id" to env.buildId,
                "ro.build.display.id" to env.buildDisplayId,
                "ro.build.description" to description,
                "ro.build.flavor" to flavor,
                "ro.build.tags" to env.buildTags,
                "ro.build.type" to env.buildType,
                "ro.build.version.incremental" to env.buildIncremental,
                "ro.build.version.security_patch" to env.securityPatch,
                "ro.product.locale" to env.locale,
                "persist.sys.timezone" to env.timezone,
                "persist.sys.locale" to env.locale,
                "gsm.operator.alpha" to env.carrierName,
                "gsm.operator.numeric" to env.operatorNumeric,
                "gsm.operator.iso-country" to env.simCountryIso,
                "gsm.sim.operator.alpha" to env.carrierName,
                "gsm.sim.operator.numeric" to env.operatorNumeric,
                "gsm.sim.operator.iso-country" to env.simCountryIso,
                "gsm.sim.state" to "READY",
                "gsm.network.type" to env.networkType,
            )
            if (env.brand.equals("OPPO", ignoreCase = true) ||
                env.brand.equals("OnePlus", ignoreCase = true) ||
                env.brand.equals("realme", ignoreCase = true)
            ) {
                val marketName = "${env.brand} ${env.model}".trim()
                extras["ro.build.version.oplusrom"] = "V13.1.0"
                extras["ro.build.version.oplusrom.display"] = "ColorOS 13.1"
                extras["ro.build.version.opporom"] = "V13.1.0"
                extras["ro.vendor.oplus.market.name"] = marketName
                extras["ro.product.marketname"] = marketName
            } else if (env.brand.equals("Xiaomi", ignoreCase = true) ||
                env.brand.equals("Redmi", ignoreCase = true)
            ) {
                extras["ro.miui.ui.version.name"] = "V140"
                extras["ro.product.marketname"] = "${env.brand} ${env.model}".trim()
            }
            for ((k, v) in extras) {
                if (k !in seenKeys && v.isNotBlank()) {
                    out.append(k).append('=').append(v).append('\n')
                }
            }
        }
        return out.toString()
    }
}
