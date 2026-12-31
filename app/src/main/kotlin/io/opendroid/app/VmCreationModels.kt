package io.opendroid.app

import io.opendroid.image.BuiltInRomCatalog
import io.opendroid.image.ImageCompatibility
import io.opendroid.image.VromManifest
import io.opendroid.image.supportsPageSize
import io.opendroid.runtime.BundledRomInfo
import java.io.File

/** Local `.vrom` archive scanned on device with its lightweight parsed manifest (no payload hash). */
data class LocalVromEntry(
    val file: File,
    val manifest: VromManifest?,
) {
    val apiLevel: Int? get() = manifest?.apiLevel
    val androidVersion: String? get() = manifest?.androidVersion
    val displayName: String get() = manifest?.displayName?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension
    val pageSizes: List<Int> get() = manifest?.pageSizes.orEmpty()
    val includesGapps: Boolean
        get() = manifest.hasGappsHint(file.name)

    fun supportsPageSize(hostPageSize: Int): Boolean = pageSizes.supportsPageSize(hostPageSize)
}

internal fun VromManifest?.hasGappsHint(fileName: String): Boolean =
    fileName.contains("gapps", ignoreCase = true) ||
        this?.displayName.orEmpty().contains("gapps", ignoreCase = true) ||
        this?.description.orEmpty().contains("gapps", ignoreCase = true)

internal fun BuiltInRomStatus.supportsPageSize(hostPageSize: Int): Boolean =
    spec.pageSizes.supportsPageSize(hostPageSize)

/** Represents an Android major release choice in Step 2 of the VM creation wizard. */
data class AndroidVersionChoice(
    val apiLevel: Int,
    val androidVersion: String,
    val label: String,
    val subtitle: String,
    val supports16Kb: Boolean,
    val bundledGmsAvailable: Boolean,
    val bundledRoms: List<BundledRomInfo> = emptyList(),
    val readyLocalRoms: List<LocalVromEntry>,
    val builtInRoms: List<BuiltInRomStatus>,
) {
    // A version may allow picking a file even when no compatible ROM is cached.
    fun isCompatibleWithHost(hostPageSize: Int): Boolean = when (hostPageSize) {
        ImageCompatibility.PAGE_4K -> true
        ImageCompatibility.PAGE_16K -> supports16Kb || hasSelectableRomForHost(hostPageSize)
        else -> false
    }

    fun hasReadyRomForHost(hostPageSize: Int): Boolean =
        bundledRoms.any { it.supportsPageSize(hostPageSize) } ||
            readyLocalRoms.any { it.supportsPageSize(hostPageSize) } ||
            builtInRoms.any { it.isReadyLocally && it.supportsPageSize(hostPageSize) }

    fun hasSelectableRomForHost(hostPageSize: Int): Boolean =
        bundledRoms.any { it.supportsPageSize(hostPageSize) } ||
            readyLocalRoms.any { it.supportsPageSize(hostPageSize) } ||
            builtInRoms.any { it.supportsPageSize(hostPageSize) }
}

/** Unified ROM choice selected in Step 3 (`选择 ROM`). */
sealed interface SelectedRomSource {
    data class BundledAsset(val rom: BundledRomInfo) : SelectedRomSource
    data class LocalFile(val entry: LocalVromEntry) : SelectedRomSource
    data class BuiltInCatalogRom(val status: BuiltInRomStatus) : SelectedRomSource
    data class PickedPreview(val preview: VromPreviewState.Valid) : SelectedRomSource
}

/** Resolve the row highlight and the actual creation source together. Never replace a pending picker result. */
internal fun AndroidVersionChoice.resolveRom(
    hostPageSize: Int,
    localPath: String,
    builtInId: String,
    usePreview: Boolean,
    preview: VromPreviewState?,
    bundledId: String = "",
): SelectedRomSource? {
    if (usePreview) {
        val picked = preview as? VromPreviewState.Valid ?: return null
        val manifest = picked.inspection.manifest
        if (manifest.apiLevel != apiLevel || !manifest.pageSizes.supportsPageSize(hostPageSize)) return null
        return SelectedRomSource.PickedPreview(picked)
    }

    val bundled = bundledRoms.filter { it.supportsPageSize(hostPageSize) }
    val local = readyLocalRoms.filter { it.supportsPageSize(hostPageSize) }
    val catalog = builtInRoms.filter { it.supportsPageSize(hostPageSize) }
    bundled.firstOrNull { it.id == bundledId }?.let { return SelectedRomSource.BundledAsset(it) }
    local.firstOrNull { it.file.absolutePath == localPath }?.let { return SelectedRomSource.LocalFile(it) }
    catalog.firstOrNull { it.spec.id == builtInId }?.let { return SelectedRomSource.BuiltInCatalogRom(it) }
    bundled.firstOrNull()?.let { return SelectedRomSource.BundledAsset(it) }
    local.firstOrNull()?.let { return SelectedRomSource.LocalFile(it) }
    return (catalog.firstOrNull { it.isReadyLocally } ?: catalog.firstOrNull())
        ?.let(SelectedRomSource::BuiltInCatalogRom)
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
        pickedManifest: VromManifest? = null,
        bundledRoms: List<BundledRomInfo> = emptyList(),
    ): List<AndroidVersionChoice> {
        val knownApis = linkedSetOf(36, 33)
        for (rom in bundledRoms) {
            if (rom.apiLevel in 33..37) knownApis.add(rom.apiLevel)
        }
        for (entry in localVroms) {
            val api = entry.apiLevel
            if (api != null && api in 33..37) knownApis.add(api)
        }
        pickedManifest?.apiLevel?.takeIf { it in 33..37 }?.let(knownApis::add)
        val orderedApis = knownApis.sortedDescending()
        return orderedApis.map { api ->
            val ver = (api - 20).toString()
            val matchingBundled = bundledRoms.filter { it.apiLevel == api }
            val matchingLocal = localVroms.filter { it.apiLevel == api }
            // Keep clean base ROMs per Android version; when APK already bundles a ROM for this
            // Android version, omit redundant remote catalog downloads.
            val localCanonPaths = matchingLocal.map { it.file.absolutePath }.toSet()
            val matchingBuiltIn = if (matchingBundled.isNotEmpty()) {
                emptyList()
            } else {
                builtInRoms
                    .filter { it.spec.apiLevel == api }
                    .filterNot { it.spec.includesGoogleServices && api in bundledGmsApiLevels }
                    .filterNot { it.spec.id == BuiltInRomCatalog.ID_COLOROS_13 }
                    .filterNot { it.cachedFile != null && it.cachedFile.absolutePath in localCanonPaths }
            }
            val supports16k = api >= 35 ||
                matchingBundled.any { it.supportsPageSize(ImageCompatibility.PAGE_16K) } ||
                matchingLocal.any { it.supportsPageSize(ImageCompatibility.PAGE_16K) } ||
                matchingBuiltIn.any { it.supportsPageSize(ImageCompatibility.PAGE_16K) } ||
                (pickedManifest?.apiLevel == api && pickedManifest.pageSizes.supportsPageSize(ImageCompatibility.PAGE_16K))
            val subtitle = when {
                supports16k -> "API $api · 4K / 16K 页"
                api == 33 -> "API 33 · 仅 4K 页"
                else -> "API $api"
            }
            AndroidVersionChoice(
                apiLevel = api,
                androidVersion = ver,
                label = "Android $ver",
                subtitle = subtitle,
                supports16Kb = supports16k,
                bundledGmsAvailable = api in bundledGmsApiLevels,
                bundledRoms = matchingBundled,
                readyLocalRoms = matchingLocal,
                builtInRoms = matchingBuiltIn,
            )
        }
    }
}
