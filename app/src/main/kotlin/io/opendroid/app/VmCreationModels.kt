package io.opendroid.app

import io.opendroid.image.BuiltInRomCatalog
import io.opendroid.image.BuiltInRomSpec
import io.opendroid.image.VromManifest
import io.opendroid.instance.DeviceEnvironmentProfile
import java.io.File

/** Local `.vrom` archive scanned on device with its lightweight parsed manifest (no payload hash). */
data class LocalVromEntry(
    val file: File,
    val manifest: VromManifest?,
) {
    val apiLevel: Int? get() = manifest?.apiLevel
    val androidVersion: String? get() = manifest?.androidVersion
    val displayName: String get() = manifest?.displayName?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension
    val pageSizes: List<Int> get() = manifest?.pageSizes ?: listOf(4096)
    val includesGapps: Boolean
        get() = listOf(file.name, manifest?.displayName.orEmpty(), manifest?.description.orEmpty())
            .any { it.contains("gapps", ignoreCase = true) }

    fun supportsPageSize(hostPageSize: Int): Boolean = hostPageSize in pageSizes
}

/**
 * Preset template for Quick Create (`快速创建`).
 * Users pick a template + basic config + Android version and launch in one tap.
 */
data class VmQuickTemplate(
    val id: String,
    val title: String,
    val subtitle: String,
    val tags: List<String>,
    val defaultNamePrefix: String,
    val defaultPresetId: String,
    val defaultResolution: DisplayResolutionPreset,
    val defaultRamMb: Int,
    val rootEnabled: Boolean,
    val lsposedEnabled: Boolean,
    val gmsEnabled: Boolean,
    val auroraStoreEnabled: Boolean = false,
    val preferredBuiltInRomId: String? = null,
)

object VmQuickTemplates {
    const val ID_CLEAN = "template_clean"
    const val ID_GOOGLE = "template_google"
    const val ID_COLOROS = "template_coloros"
    const val ID_DEV_XPOSED = "template_dev_xposed"

    val all: List<VmQuickTemplate> = listOf(
        VmQuickTemplate(
            id = ID_CLEAN,
            title = "标准纯净",
            subtitle = "轻量化系统，与宿主环境一致",
            tags = listOf("纯净", "2 GB"),
            defaultNamePrefix = "Android",
            defaultPresetId = DeviceEnvironmentProfile.PRESET_HOST,
            defaultResolution = DisplayResolutionPreset.AUTO,
            defaultRamMb = 2048,
            rootEnabled = false,
            lsposedEnabled = false,
            gmsEnabled = false,
            preferredBuiltInRomId = BuiltInRomCatalog.ID_ANDROID13_VANILLA,
        ),
        VmQuickTemplate(
            id = ID_GOOGLE,
            title = "Google 生态",
            subtitle = "内置离线 Play 商店与 Google 服务",
            tags = listOf("GMS", "4 GB"),
            defaultNamePrefix = "Google",
            defaultPresetId = DeviceEnvironmentProfile.PRESET_HOST,
            defaultResolution = DisplayResolutionPreset.AUTO,
            defaultRamMb = 4096,
            rootEnabled = false,
            lsposedEnabled = false,
            gmsEnabled = true,
            preferredBuiltInRomId = BuiltInRomCatalog.ID_ANDROID13_VANILLA,
        ),
        VmQuickTemplate(
            id = ID_COLOROS,
            title = "ColorOS 仿真",
            subtitle = "OPPO Find X8 深度仿真",
            tags = listOf("OPPO", "4 GB"),
            defaultNamePrefix = "ColorOS",
            defaultPresetId = "oppo_find_x8",
            defaultResolution = DisplayResolutionPreset.AUTO,
            defaultRamMb = 4096,
            rootEnabled = false,
            lsposedEnabled = false,
            gmsEnabled = false,
            preferredBuiltInRomId = BuiltInRomCatalog.ID_COLOROS_13,
        ),
        VmQuickTemplate(
            id = ID_DEV_XPOSED,
            title = "极客调试",
            subtitle = "容器 Root + 离线 LSPosed",
            tags = listOf("Root", "LSPosed"),
            defaultNamePrefix = "Dev",
            defaultPresetId = DeviceEnvironmentProfile.PRESET_HOST,
            defaultResolution = DisplayResolutionPreset.AUTO,
            defaultRamMb = 4096,
            rootEnabled = true,
            lsposedEnabled = true,
            gmsEnabled = false,
            preferredBuiltInRomId = BuiltInRomCatalog.ID_ANDROID13_VANILLA,
        ),
    )

    fun defaultNameFor(template: VmQuickTemplate, androidVersion: String): String = when (template.id) {
        ID_CLEAN -> "Android $androidVersion"
        ID_GOOGLE -> "Android $androidVersion · GMS"
        ID_COLOROS -> "ColorOS $androidVersion"
        ID_DEV_XPOSED -> "Android $androidVersion · 调试"
        else -> "${template.defaultNamePrefix} $androidVersion"
    }
}

/** Represents an Android major release choice in both Quick Create and Standard Create. */
data class AndroidVersionChoice(
    val apiLevel: Int,
    val androidVersion: String,
    val label: String,
    val subtitle: String,
    val supports16Kb: Boolean,
    val bundledGmsAvailable: Boolean,
    val readyLocalRoms: List<LocalVromEntry>,
    val builtInRoms: List<BuiltInRomStatus>,
) {
    fun isCompatibleWithHost(hostPageSize: Int): Boolean {
        if (readyLocalRoms.any { it.supportsPageSize(hostPageSize) }) return true
        if (builtInRoms.any { hostPageSize in it.spec.pageSizes }) return true
        return hostPageSize == 4096 || supports16Kb
    }

    fun hasReadyRomForHost(hostPageSize: Int): Boolean =
        readyLocalRoms.any { it.supportsPageSize(hostPageSize) } ||
            builtInRoms.any { it.isReadyLocally && hostPageSize in it.spec.pageSizes }
}

/** Unified ROM choice used inside Standard Create Step 3 and Quick Create resolver. */
sealed interface SelectedRomSource {
    data class LocalFile(val entry: LocalVromEntry) : SelectedRomSource
    data class BuiltInCatalogRom(val status: BuiltInRomStatus) : SelectedRomSource
    data class PickedPreview(val preview: VromPreviewState.Valid) : SelectedRomSource
}

object VmVersionCatalog {
    fun buildChoices(
        localVroms: List<LocalVromEntry>,
        builtInRoms: List<BuiltInRomStatus>,
        bundledGmsApiLevels: Set<Int>,
    ): List<AndroidVersionChoice> {
        val knownApis = linkedSetOf(36, 33)
        for (entry in localVroms) {
            val api = entry.apiLevel
            if (api != null && api in 33..37) knownApis.add(api)
        }
        val orderedApis = knownApis.sortedDescending()
        return orderedApis.map { api ->
            val ver = (api - 20).toString()
            val matchingLocal = localVroms.filter { it.apiLevel == api }
            val matchingBuiltIn = builtInRoms.filter { it.spec.apiLevel == api }
            val supports16k = api >= 35 || matchingLocal.any { 16384 in it.pageSizes }
            val subtitle = when (api) {
                36 -> "API 36 · 支持 4K / 16K 页"
                33 -> "API 33 · 稳定基线 · 仅 4K 页"
                37 -> "API 37 · 前沿版本 · 支持 4K / 16K 页"
                35 -> "API 35 · 支持 4K / 16K 页"
                else -> "API $api"
            }
            AndroidVersionChoice(
                apiLevel = api,
                androidVersion = ver,
                label = "Android $ver",
                subtitle = subtitle,
                supports16Kb = supports16k,
                bundledGmsAvailable = api in bundledGmsApiLevels,
                readyLocalRoms = matchingLocal,
                builtInRoms = matchingBuiltIn,
            )
        }
    }

    /**
     * Picks the best locally ready ROM (or compatible built-in ROM) for a Quick Create template
     * and Android version, preferring locally available files so creation works offline.
     */
    fun resolveQuickRom(
        choice: AndroidVersionChoice,
        template: VmQuickTemplate,
        hostPageSize: Int,
    ): SelectedRomSource? {
        val compatibleLocal = choice.readyLocalRoms.filter { it.supportsPageSize(hostPageSize) }
        if (compatibleLocal.isNotEmpty()) {
            // Prefer non-GApps ROM when GMS is disabled or bundled offline; or matching GApps ROM if present.
            val preferredLocal = if (template.gmsEnabled && !choice.bundledGmsAvailable) {
                compatibleLocal.firstOrNull { it.includesGapps } ?: compatibleLocal.first()
            } else {
                compatibleLocal.firstOrNull { !it.includesGapps } ?: compatibleLocal.first()
            }
            return SelectedRomSource.LocalFile(preferredLocal)
        }

        val compatibleBuiltIn = choice.builtInRoms.filter { hostPageSize in it.spec.pageSizes }
        if (compatibleBuiltIn.isNotEmpty()) {
            val readyMatch = template.preferredBuiltInRomId?.let { prefId ->
                compatibleBuiltIn.firstOrNull { it.spec.id == prefId && it.isReadyLocally }
            } ?: compatibleBuiltIn.firstOrNull { it.isReadyLocally }
            if (readyMatch != null) return SelectedRomSource.BuiltInCatalogRom(readyMatch)

            val specMatch = template.preferredBuiltInRomId?.let { prefId ->
                compatibleBuiltIn.firstOrNull { it.spec.id == prefId }
            } ?: compatibleBuiltIn.first()
            return SelectedRomSource.BuiltInCatalogRom(specMatch)
        }
        return null
    }
}
