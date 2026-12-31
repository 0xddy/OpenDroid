package io.opendroid.app

import io.opendroid.image.BuiltInRomCatalog
import io.opendroid.image.VromInspection
import io.opendroid.image.VromManifest
import io.opendroid.runtime.BundledRomInfo
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun preloadsAreOptInAndNeverSelectABundledServiceVariant() {
        val defaults = CreateInstanceOptions("Vanilla")
        assertFalse(defaults.containerRootEnabled)
        assertFalse(defaults.lsposedEnabled)
        assertFalse(defaults.googleServicesEnabled)
        assertFalse(defaults.installAuroraStore)
        assertFalse(defaults.keepAliveScreenOff)
        assertTrue(defaults.gappsArchivePath.isEmpty())
        assertTrue(defaults.extraAutoInstallApkPaths.isEmpty())
        assertTrue(BuiltInRomCatalog.entries.none { it.includesGoogleServices })
        val clean = BuiltInRomCatalog.entries.first { it.id == BuiltInRomCatalog.ID_ANDROID13_VANILLA }
        val legacy = clean.copy(id = "legacy", includesGoogleServices = true)
        val choices = VmVersionCatalog.buildChoices(
            localVroms = emptyList(),
            builtInRoms = listOf(BuiltInRomStatus(legacy, null), BuiltInRomStatus(clean, null)),
            bundledGmsApiLevels = emptySet(),
        )
        assertEquals(listOf(clean), choices.first { it.apiLevel == 33 }.builtInRoms.map { it.spec })
    }

    @Test
    fun versionCatalogFiltersRomsByVersionAndDeduplicatesGappsAndPresetVariants() {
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
        assertEquals(1, a16.readyLocalRoms.size)

        assertTrue(a13.bundledGmsAvailable)
        assertTrue(a13.isCompatibleWithHost(4096))
        assertFalse(a13.isCompatibleWithHost(16384))
        // GApps-bundled ROM and ColorOS preset duplicate are excluded; only the clean Android 13 base ROM remains.
        assertEquals(listOf(BuiltInRomCatalog.ID_ANDROID13_VANILLA), a13.builtInRoms.map { it.spec.id })
    }

    @Test
    fun versionCatalogOmitsCatalogRomWhenSameLocalFileIsAlreadyScanned() {
        val localFile = File("/tmp/od13.vrom")
        val local13 = LocalVromEntry(
            file = localFile,
            manifest = manifest(33, listOf(4096), "OpenDroid13"),
        )
        val builtIn = BuiltInRomCatalog.entries.map { spec ->
            BuiltInRomStatus(spec, if (spec.id == BuiltInRomCatalog.ID_ANDROID13_VANILLA) localFile else null)
        }

        val a13 = VmVersionCatalog.buildChoices(
            localVroms = listOf(local13),
            builtInRoms = builtIn,
            bundledGmsApiLevels = setOf(33, 36),
        ).first { it.apiLevel == 33 }

        assertEquals(1, a13.readyLocalRoms.size)
        assertTrue(a13.builtInRoms.isEmpty())
    }

    @Test
    fun preferredApiLevelPrefersReadyThenSelectableOverEmptyVersion() {
        val builtIn = BuiltInRomCatalog.entries.map { BuiltInRomStatus(it, null) }
        val choicesNoLocal = VmVersionCatalog.buildChoices(
            localVroms = emptyList(),
            builtInRoms = builtIn,
            bundledGmsApiLevels = setOf(33, 36),
        )
        // On a 4 KB host without local .vrom files, Android 13 has a selectable built-in ROM while Android 16 does not.
        assertEquals(33, VmVersionCatalog.preferredApiLevel(choicesNoLocal, 4096))
        // On a 16 KB host without local .vrom files, only Android 16 is compatible.
        assertEquals(36, VmVersionCatalog.preferredApiLevel(choicesNoLocal, 16384))

        val local16 = LocalVromEntry(
            file = File("/tmp/od16-lineage23-4k16k.vrom"),
            manifest = manifest(36, listOf(4096, 16384), "LineageOS 23.0"),
        )
        val choicesWithLocal16 = VmVersionCatalog.buildChoices(
            localVroms = listOf(local16),
            builtInRoms = builtIn,
            bundledGmsApiLevels = setOf(33, 36),
        )
        assertEquals(36, VmVersionCatalog.preferredApiLevel(choicesWithLocal16, 4096))
    }

    @Test
    fun selectionUsesCompatibleLocalThenCachedThenRemoteAndHonorsManualChoice() {
        val local = LocalVromEntry(File("local.vrom"), manifest(33, listOf(4096), "local"))
        val corrupt = LocalVromEntry(File("bad.vrom"), manifest(33, listOf(4096, 4096), "bad"))
        val remote = BuiltInRomStatus(BuiltInRomCatalog.entries.first().copy(id = "remote"), null)
        val cached = BuiltInRomStatus(remote.spec.copy(id = "cached"), File("cached.vrom"))
        val choice = VmVersionCatalog.buildChoices(listOf(corrupt, local), listOf(remote, cached), emptySet())
            .first { it.apiLevel == 33 }
        assertFalse(LocalVromEntry(File("unreadable"), null).supportsPageSize(4096))
        assertFalse(corrupt.supportsPageSize(4096))
        assertFalse(choice.isCompatibleWithHost(8192))
        assertEquals(SelectedRomSource.LocalFile(local), choice.resolveRom(4096, "", "", false, null))
        assertEquals(SelectedRomSource.BuiltInCatalogRom(remote), choice.resolveRom(4096, "", "remote", false, null))
        assertEquals(SelectedRomSource.BuiltInCatalogRom(cached),
            choice.copy(readyLocalRoms = listOf(corrupt)).resolveRom(4096, "", "", false, null))
        assertNull(choice.resolveRom(16384, "", "", false, null))
        assertNull(choice.resolveRom(4096, "", "", true, VromPreviewState.Inspecting("pending")))
        assertNull(choice.resolveRom(4096, "", "", true, VromPreviewState.Invalid("bad", "failed")))
    }

    @Test
    fun pickedRomAddsItsVersionAndMustStillMatchTheHost() {
        val m = manifest(35, listOf(16384), "Android 15")
        val file = File("picked.vrom")
        val preview = VromPreviewState.Valid(
            VromInspection(file.path, file.name, 42, 84, 168, m, "a".repeat(64)), "test", file, true,
        )
        val choices = VmVersionCatalog.buildChoices(emptyList(), emptyList(), emptySet(), pickedManifest = m)
        val choice = choices.first { it.apiLevel == 35 }
        assertEquals(SelectedRomSource.PickedPreview(preview), choice.resolveRom(16384, "", "", true, preview))
        assertNull(choice.resolveRom(4096, "", "", true, preview))
        assertNull(choices.first { it.apiLevel == 36 }.resolveRom(16384, "", "", true, preview))
    }

    @Test
    fun bundledRomsMarkBothVersionsReadyAndHideRemoteCatalogDuplicates() {
        val rom16 = BundledRomInfo(
            id = "bundled_a16_lineage23",
            fileName = "od16-lineage23-4k16k.vrom",
            displayName = "Android 16 ARM64 4K/16K",
            androidVersion = "16",
            apiLevel = 36,
            pageSizes = listOf(4096, 16384),
            assetPath = "addons/roms/od16-lineage23-4k16k.vrom",
            sizeBytes = 900L * 1024 * 1024,
            unpackedBytes = 2_100_000_000L,
        )
        val rom13 = BundledRomInfo(
            id = "bundled_a13_lineage20",
            fileName = "od13-lineage20-4k.vrom",
            displayName = "OpenDroid13",
            androidVersion = "13",
            apiLevel = 33,
            pageSizes = listOf(4096),
            assetPath = "addons/roms/od13-lineage20-4k.vrom",
            sizeBytes = 740L * 1024 * 1024,
            unpackedBytes = 1_868_000_000L,
        )
        val builtIn = BuiltInRomCatalog.entries.map { BuiltInRomStatus(it, null) }
        val choices = VmVersionCatalog.buildChoices(
            localVroms = emptyList(),
            builtInRoms = builtIn,
            bundledGmsApiLevels = setOf(33, 36),
            bundledRoms = listOf(rom16, rom13),
        )

        val a16 = choices.first { it.apiLevel == 36 }
        val a13 = choices.first { it.apiLevel == 33 }
        assertTrue(a16.hasReadyRomForHost(4096))
        assertTrue(a16.hasReadyRomForHost(16384))
        assertEquals(SelectedRomSource.BundledAsset(rom16), a16.resolveRom(4096, "", "", false, null))
        assertEquals(SelectedRomSource.BundledAsset(rom16), a16.resolveRom(16384, "", "", false, null))
        assertTrue(a16.builtInRoms.isEmpty())

        assertTrue(a13.hasReadyRomForHost(4096))
        assertFalse(a13.hasReadyRomForHost(16384))
        assertEquals(SelectedRomSource.BundledAsset(rom13), a13.resolveRom(4096, "", "", false, null))
        assertTrue(a13.builtInRoms.isEmpty())

        // Both 4K and 16K hosts prefer Android 16 when its bundled dual-page ROM is ready.
        assertEquals(36, VmVersionCatalog.preferredApiLevel(choices, 4096))
        assertEquals(36, VmVersionCatalog.preferredApiLevel(choices, 16384))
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
