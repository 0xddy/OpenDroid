package io.opendroid.runtime

import android.content.res.AssetManager
import io.opendroid.guest.GappsOverlayInstaller
import io.opendroid.image.DefaultImageManager
import io.opendroid.image.ImageCompatibility
import io.opendroid.image.supportsPageSize
import org.json.JSONObject

data class GappsPackageSummary(
    val valid: Boolean,
    val fileName: String,
    val sizeBytes: Long,
    val apkCount: Int,
    val permissionXmlCount: Int,
    val hasPlayStore: Boolean,
    val hasPlayServices: Boolean,
    val hasGsf: Boolean,
    val reason: String = "",
    val apiLevel: Int? = null,
)

/** Keep malformed arrays ineligible. Only an absent field has the legacy 4 KB default. */
private fun JSONObject.declaredPageSizes(): List<Int> {
    if (!has("pageSizes")) return listOf(ImageCompatibility.PAGE_4K)
    val pages = optJSONArray("pageSizes") ?: return emptyList()
    return List(pages.length()) { pages.opt(it) as? Int ?: return emptyList() }
}

data class BundledRomInfo(
    val id: String,
    val fileName: String,
    val displayName: String,
    val androidVersion: String,
    val apiLevel: Int,
    val pageSizes: List<Int>,
    val description: String = "",
    val assetPath: String,
    val sizeBytes: Long,
    val unpackedBytes: Long,
    val sha256: String = "",
) {
    val assetUri: String get() = "${DefaultImageManager.ASSET_URI_PREFIX}$assetPath"
    val title: String get() = fileName.removeSuffix(".vrom")
    val includesGapps: Boolean
        get() = listOf(fileName, displayName, description).any { it.contains("gapps", ignoreCase = true) }

    fun supportsPageSize(hostPageSize: Int): Boolean = pageSizes.supportsPageSize(hostPageSize)
}

data class BundledGappsInfo(
    val apiLevel: Int,
    val androidVersion: String,
    val title: String,
    val assetPath: String,
    val sizeBytes: Long,
) {
    val assetUri: String get() = "${GappsOverlayInstaller.ASSET_URI_PREFIX}$assetPath"
}

data class BundledAddonsInfo(
    val roms: List<BundledRomInfo> = emptyList(),
    val gappsByApi: Map<Int, BundledGappsInfo> = emptyMap(),
    val lsposedBundled: Boolean = false,
    val lsposedVersion: String = "",
    val lsposedSizeBytes: Long = 0L,
    val auroraStoreBundled: Boolean = false,
    val auroraStoreVersion: String = "",
    val auroraStoreAssetUri: String = "",
    val auroraStoreSizeBytes: Long = 0L,
) {
    fun gappsFor(apiLevel: Int): BundledGappsInfo? = gappsByApi[apiLevel]
    fun romsFor(apiLevel: Int): List<BundledRomInfo> = roms.filter { it.apiLevel == apiLevel }
}

/**
 * Loads the offline-bundled ROM, GApps, LSPosed, and Aurora Store catalog from `assets/addons/manifest.json`
 * with direct asset probing fallback.
 */
internal object BundledAddonsCatalog {
    const val LSPOSED_DAEMON_ASSET = "addons/lsposed/daemon.apk"
    const val LSPOSED_MANAGER_ASSET = "addons/lsposed/manager.apk"
    const val LSPOSED_ZYGISK_ASSET = "addons/lsposed/libvector_zygisk.so"
    const val AURORA_ASSET_PATH = "addons/apps/AuroraStore.apk"

    fun assetExists(assets: AssetManager, assetPath: String): Boolean =
        runCatching { assets.open(assetPath).use { true } }.getOrDefault(false)

    fun load(assets: AssetManager): BundledAddonsInfo {
        val bundledRoms = mutableListOf<BundledRomInfo>()
        val gappsMap = linkedMapOf<Int, BundledGappsInfo>()
        var lsposedBundled = false
        var lsposedVersion = "Vector v2.2"
        var lsposedSize = 0L
        var auroraBundled = false
        var auroraVersion = "4.8.6"
        var auroraUri = ""
        var auroraSize = 0L

        val manifestText = runCatching {
            assets.open("addons/manifest.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()
        if (!manifestText.isNullOrBlank()) {
            runCatching {
                val root = JSONObject(manifestText)
                val romsArr = root.optJSONArray("roms")
                if (romsArr != null) {
                    for (i in 0 until romsArr.length()) {
                        val obj = romsArr.getJSONObject(i)
                        val api = obj.optInt("apiLevel", -1)
                        val path = obj.optString("assetPath", "")
                        val fileName = obj.optString("fileName", path.substringAfterLast('/'))
                        if (api in 33..37 && path.isNotBlank() && assetExists(assets, path)) {
                            bundledRoms.add(
                                BundledRomInfo(
                                    id = obj.optString("id", "bundled_api$api"),
                                    fileName = fileName,
                                    displayName = obj.optString("displayName", fileName.removeSuffix(".vrom")),
                                    androidVersion = obj.optString("androidVersion", (api - 20).toString()),
                                    apiLevel = api,
                                    pageSizes = obj.declaredPageSizes(),
                                    description = obj.optString("description", ""),
                                    assetPath = path,
                                    sizeBytes = obj.optLong("sizeBytes", 0L),
                                    unpackedBytes = obj.optLong("unpackedBytes", 0L),
                                    sha256 = obj.optString("sha256", ""),
                                ),
                            )
                        }
                    }
                }
                val gappsArr = root.optJSONArray("gapps")
                if (gappsArr != null) {
                    for (i in 0 until gappsArr.length()) {
                        val obj = gappsArr.getJSONObject(i)
                        val api = obj.optInt("apiLevel", -1)
                        val path = obj.optString("assetPath", "")
                        if (api > 0 && path.isNotBlank() && assetExists(assets, path)) {
                            gappsMap[api] = BundledGappsInfo(
                                apiLevel = api,
                                androidVersion = obj.optString("androidVersion", (api - 20).toString()),
                                title = obj.optString("title", "Google Play 核心包 · Android ${api - 20}"),
                                assetPath = path,
                                sizeBytes = obj.optLong("sizeBytes", 0L),
                            )
                        }
                    }
                }
                val lsp = root.optJSONObject("lsposed")
                if (lsp != null && assetExists(assets, LSPOSED_DAEMON_ASSET) && assetExists(assets, LSPOSED_ZYGISK_ASSET)) {
                    lsposedBundled = true
                    val rawVer = lsp.optString("version", "v2.2").substringBefore(" (").trim()
                    lsposedVersion = if (rawVer.startsWith("Vector", ignoreCase = true)) rawVer else "Vector $rawVer"
                    lsposedSize = lsp.optLong("totalBytes", 0L)
                }
                val appsArr = root.optJSONArray("apps")
                if (appsArr != null) {
                    for (i in 0 until appsArr.length()) {
                        val obj = appsArr.getJSONObject(i)
                        if (obj.optString("id") == "app_aurora_store") {
                            val path = obj.optString("assetPath", AURORA_ASSET_PATH)
                            if (assetExists(assets, path)) {
                                auroraBundled = true
                                auroraVersion = obj.optString("version", "4.8.6")
                                auroraUri = "${GappsOverlayInstaller.ASSET_URI_PREFIX}$path"
                                auroraSize = obj.optLong("sizeBytes", 0L)
                            }
                        }
                    }
                }
            }
        } else {
            for (api in listOf(33, 36)) {
                val path = GappsOverlayInstaller.bundledAssetPathFor(api)
                if (assetExists(assets, path)) {
                    gappsMap[api] = BundledGappsInfo(
                        apiLevel = api,
                        androidVersion = (api - 20).toString(),
                        title = "Google Play 核心包 · Android ${api - 20}",
                        assetPath = path,
                        sizeBytes = 0L,
                    )
                }
            }
            lsposedBundled = assetExists(assets, LSPOSED_DAEMON_ASSET) && assetExists(assets, LSPOSED_ZYGISK_ASSET)
            if (assetExists(assets, AURORA_ASSET_PATH)) {
                auroraBundled = true
                auroraUri = "${GappsOverlayInstaller.ASSET_URI_PREFIX}$AURORA_ASSET_PATH"
            }
        }
        return BundledAddonsInfo(
            roms = bundledRoms,
            gappsByApi = gappsMap,
            lsposedBundled = lsposedBundled,
            lsposedVersion = lsposedVersion,
            lsposedSizeBytes = lsposedSize,
            auroraStoreBundled = auroraBundled,
            auroraStoreVersion = auroraVersion,
            auroraStoreAssetUri = auroraUri,
            auroraStoreSizeBytes = auroraSize,
        )
    }
}
