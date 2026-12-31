package io.opendroid.app

import io.opendroid.image.BuiltInRomCatalog
import io.opendroid.image.VromManifest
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

/** Represents an Android major release choice in Step 2 of the VM creation wizard. */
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

    fun hasSelectableRomForHost(hostPageSize: Int): Boolean =
        readyLocalRoms.any { it.supportsPageSize(hostPageSize) } ||
            builtInRoms.any { hostPageSize in it.spec.pageSizes }
}

/** Unified ROM choice selected in Step 3 (`选择 ROM`). */
sealed interface SelectedRomSource {
    data class LocalFile(val entry: LocalVromEntry) : SelectedRomSource
    data class BuiltInCatalogRom(val status: BuiltInRomStatus) : SelectedRomSource
    data class PickedPreview(val preview: VromPreviewState.Valid) : SelectedRomSource
}

object VmVersionCatalog {
    fun preferredApiLevel(
        choices: List<AndroidVersionChoice>,
        hostPageSize: Int,
    ): Int =
        choices.firstOrNull { it.hasReadyRomForHost(hostPageSize) }?.apiLevel
            ?: choices.firstOrNull { it.hasSelectableRomForHost(hostPageSize) }?.apiLevel
            ?: choices.firstOrNull { it.isCompatibleWithHost(hostPageSize) }?.apiLevel
            ?: 36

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
            // Keep clean base ROMs per Android version; Google services & device presets are
            // configured in Step 1 (机型环境) and Step 4 (初始服务).
            val localCanonPaths = matchingLocal.map { it.file.absolutePath }.toSet()
            val matchingBuiltIn = builtInRoms
                .filter { it.spec.apiLevel == api }
                .filterNot { it.spec.includesGoogleServices && api in bundledGmsApiLevels }
                .filterNot { it.spec.id == BuiltInRomCatalog.ID_COLOROS_13 }
                .filterNot { it.cachedFile != null && it.cachedFile.absolutePath in localCanonPaths }
            val supports16k = api >= 35 || matchingLocal.any { 16384 in it.pageSizes }
            val subtitle = when (api) {
                36 -> "API 36 · 4K / 16K 页"
                33 -> "API 33 · 仅 4K 页"
                37 -> "API 37 · 4K / 16K 页"
                35 -> "API 35 · 4K / 16K 页"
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
}
