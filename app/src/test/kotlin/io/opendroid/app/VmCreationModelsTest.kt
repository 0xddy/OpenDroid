package io.opendroid.app

import io.opendroid.image.BuiltInRomCatalog
import io.opendroid.image.VromManifest
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VmCreationModelsTest {

    private fun manifest(api: Int, pageSizes: List<Int>, name: String) = VromManifest(
        kind = "waydroid",
        displayName = name,
        androidVersion = (api - 20).toString(),
        apiLevel = api,
        supportedAbis = listOf("arm64-v8a"),
        sha256 = mapOf("system.img" to "a".repeat(64)),
        pageSizes = pageSizes,
    )

    @Test
    fun versionCatalogExposesAndroid16And13WithAccuratePageSizeAndBundledGmsFlags() {
        val local16 = LocalVromEntry(
            file = File("/tmp/od16-lineage23-4k16k.vrom"),
            manifest = manifest(36, listOf(4096, 16384), "LineageOS 23.0"),
        )
        val builtIn = BuiltInRomCatalog.entries.map { BuiltInRomStatus(it, null) }

        val choices = VmVersionCatalog.buildChoices(
            localVroms = listOf(local16),
            builtInRoms = builtIn,
            bundledGmsApiLevels = setOf(33, 36),
        )

        val a16 = choices.first { it.apiLevel == 36 }
        val a13 = choices.first { it.apiLevel == 33 }

        assertTrue(a16.bundledGmsAvailable)
        assertTrue(a16.isCompatibleWithHost(4096))
        assertTrue(a16.isCompatibleWithHost(16384))
        assertTrue(a16.hasReadyRomForHost(16384))

        assertTrue(a13.bundledGmsAvailable)
        assertTrue(a13.isCompatibleWithHost(4096))
        assertFalse(a13.isCompatibleWithHost(16384))
    }

    @Test
    fun quickCreatePrefersLocalDualPageRomOn16KbHostAndBlocks4KbOnlyRom() {
        val local16 = LocalVromEntry(
            file = File("/tmp/od16-lineage23-4k16k.vrom"),
            manifest = manifest(36, listOf(4096, 16384), "LineageOS 23.0"),
        )
        val builtIn = BuiltInRomCatalog.entries.map { BuiltInRomStatus(it, null) }
        val choices = VmVersionCatalog.buildChoices(
            localVroms = listOf(local16),
            builtInRoms = builtIn,
            bundledGmsApiLevels = setOf(33, 36),
        )
        val a16 = choices.first { it.apiLevel == 36 }
        val a13 = choices.first { it.apiLevel == 33 }
        val devTemplate = VmQuickTemplates.all.first { it.id == VmQuickTemplates.ID_DEV_XPOSED }

        val resolved16 = VmVersionCatalog.resolveQuickRom(a16, devTemplate, hostPageSize = 16384)
        assertTrue(resolved16 is SelectedRomSource.LocalFile)
        assertEquals(local16.file, (resolved16 as SelectedRomSource.LocalFile).entry.file)

        // Android 13 built-in ROMs are 4K-only -> must not resolve on a 16 KB host.
        assertNull(VmVersionCatalog.resolveQuickRom(a13, devTemplate, hostPageSize = 16384))

        // On 4K host, Google template with bundled offline GMS resolves a ready vanilla ROM without forcing GApps ROM download.
        val cachedVanilla = BuiltInRomCatalog.entries.map { spec ->
            BuiltInRomStatus(spec, if (spec.id == BuiltInRomCatalog.ID_ANDROID13_VANILLA) File("/tmp/vanilla.vrom") else null)
        }
        val a13WithCache = VmVersionCatalog.buildChoices(emptyList(), cachedVanilla, setOf(33, 36)).first { it.apiLevel == 33 }
        val googleTemplate = VmQuickTemplates.all.first { it.id == VmQuickTemplates.ID_GOOGLE }
        val resolved13 = VmVersionCatalog.resolveQuickRom(a13WithCache, googleTemplate, hostPageSize = 4096)
        assertNotNull(resolved13)
        assertTrue(resolved13 is SelectedRomSource.BuiltInCatalogRom)
        assertEquals(BuiltInRomCatalog.ID_ANDROID13_VANILLA, (resolved13 as SelectedRomSource.BuiltInCatalogRom).status.spec.id)
    }

    @Test
    fun ramSliderStopsAndSnappingNeverExceedHostRam() {
        val stops4k = io.opendroid.app.ui.buildRamPresetStops(1024, 3840)
        assertTrue(stops4k.all { it in 1024..3840 })
        assertEquals(listOf(1024, 2048, 3072, 3840), stops4k)

        val stops12k = io.opendroid.app.ui.buildRamPresetStops(1024, 12288)
        assertEquals(listOf(1024, 2048, 3072, 4096, 6144, 8192, 12288), stops12k)

        assertEquals(2048, io.opendroid.app.ui.snapRamMb(2050f, 1024, 3840))
        assertEquals(3840, io.opendroid.app.ui.snapRamMb(3830f, 1024, 3840))
        assertEquals(3840, io.opendroid.app.ui.snapRamMb(9999f, 1024, 3840))
        assertEquals(1024, io.opendroid.app.ui.snapRamMb(512f, 1024, 3840))
    }
}
