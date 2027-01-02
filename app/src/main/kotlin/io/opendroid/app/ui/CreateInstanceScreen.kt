package io.opendroid.app.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.AndroidVersionChoice
import io.opendroid.app.CreateInstanceOptions
import io.opendroid.app.DisplayResolutionPreset
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.SelectedRomSource
import io.opendroid.app.VmVersionCatalog
import io.opendroid.app.VromPreviewState
import io.opendroid.app.resolveRom
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.engine.api.DeviceEnvironmentProfile
import io.opendroid.engine.api.DeviceProfilePresets
import io.opendroid.image.BuiltInRomCatalog
import java.io.File

internal const val CREATE_STEP_BASIC = 0
internal const val CREATE_STEP_ANDROID_VERSION = 1
internal const val CREATE_STEP_ROM = 2
internal const val CREATE_STEP_SERVICES = 3

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CreateInstanceScreen(
    vm: OpenDroidViewModel,
    initialLocalVromPath: String? = null,
    onBack: () -> Unit,
    onCreated: (instanceId: String, autoStart: Boolean) -> Unit,
) {
    val compat by vm.compatibility.collectAsStateWithLifecycle()
    val builtInRoms by vm.builtInRoms.collectAsStateWithLifecycle()
    val localVromEntries by vm.localVromEntries.collectAsStateWithLifecycle()
    val localGapps by vm.localGapps.collectAsStateWithLifecycle()
    val vromPreview by vm.vromPreview.collectAsStateWithLifecycle()
    val romDownload by vm.romDownload.collectAsStateWithLifecycle()
    val isCreating by vm.isCreatingInstance.collectAsStateWithLifecycle()
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()
    val bundledAddons = vm.bundledAddons

    val pickedManifest = (vromPreview as? VromPreviewState.Valid)?.inspection?.manifest
    val versionChoices = remember(localVromEntries, builtInRoms, bundledAddons, pickedManifest) {
        VmVersionCatalog.buildChoices(
            localVroms = localVromEntries,
            builtInRoms = builtInRoms,
            bundledGmsApiLevels = bundledAddons.gappsByApi.keys,
            pickedManifest = pickedManifest,
            bundledRoms = bundledAddons.roms,
        )
    }

    val initialBundledRom = remember(initialLocalVromPath, bundledAddons) {
        if (!initialLocalVromPath.isNullOrBlank() && initialLocalVromPath.startsWith("asset://")) {
            bundledAddons.roms.firstOrNull { it.assetUri == initialLocalVromPath }
        } else {
            null
        }
    }

    val defaultApiLevel = remember(versionChoices, compat.pageSizeBytes, initialBundledRom) {
        initialBundledRom?.apiLevel
            ?: VmVersionCatalog.preferredApiLevel(versionChoices, compat.pageSizeBytes)
    }

    var currentStep by rememberSaveable {
        mutableIntStateOf(if (!initialLocalVromPath.isNullOrBlank()) CREATE_STEP_ROM else CREATE_STEP_BASIC)
    }

    val hostMaxRamMb = compat.totalRamMb.coerceAtLeast(1024)
    val minRamMb = 1024.coerceAtMost(hostMaxRamMb)
    var selectedApiLevel by rememberSaveable { mutableIntStateOf(defaultApiLevel) }
    var userSelectedVersion by rememberSaveable { mutableStateOf(initialBundledRom != null) }
    var customNameEdited by rememberSaveable { mutableStateOf(false) }
    var instanceName by rememberSaveable { mutableStateOf("Android ${defaultApiLevel - 20}") }
    var selectedPresetId by rememberSaveable { mutableStateOf(DeviceEnvironmentProfile.PRESET_HOST) }
    var resolutionId by rememberSaveable { mutableStateOf(DisplayResolutionPreset.AUTO.id) }
    var ramMb by rememberSaveable { mutableIntStateOf(2048.coerceIn(minRamMb, hostMaxRamMb)) }

    var selectedBundledId by rememberSaveable { mutableStateOf(initialBundledRom?.id.orEmpty()) }
    var selectedLocalPath by rememberSaveable { mutableStateOf("") }
    var selectedBuiltInId by rememberSaveable { mutableStateOf("") }
    var usePickedPreview by rememberSaveable {
        mutableStateOf(!initialLocalVromPath.isNullOrBlank() && initialBundledRom == null)
    }

    var gmsEnabled by rememberSaveable { mutableStateOf(false) }
    var rootEnabled by rememberSaveable { mutableStateOf(false) }
    var lsposedEnabled by rememberSaveable { mutableStateOf(false) }
    var auroraStoreEnabled by rememberSaveable { mutableStateOf(false) }
    var screenOffEnabled by rememberSaveable { mutableStateOf(false) }

    var showPresetDialog by remember { mutableStateOf(false) }
    var showSpecDialog by remember { mutableStateOf(false) }

    val pickVrom = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            selectedBundledId = ""
            selectedLocalPath = ""
            selectedBuiltInId = ""
            usePickedPreview = true
            vm.inspectDocumentUri(uri)
        }
    }

    LaunchedEffect(Unit) {
        vm.refreshLocalFiles()
        if (!initialLocalVromPath.isNullOrBlank() && initialBundledRom == null) {
            val file = File(initialLocalVromPath)
            if (file.isFile) {
                vm.inspectLocalVrom(file)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { vm.cancelVromPreview() }
    }

    LaunchedEffect(versionChoices, compat.pageSizeBytes) {
        val currentChoice = versionChoices.firstOrNull { it.apiLevel == selectedApiLevel }
        val mustFallback = currentChoice == null || !currentChoice.isCompatibleWithHost(compat.pageSizeBytes)
        val shouldAutoPrefer = !userSelectedVersion && !usePickedPreview && initialLocalVromPath.isNullOrBlank()
        if (mustFallback || shouldAutoPrefer) {
            val bestApi = VmVersionCatalog.preferredApiLevel(versionChoices, compat.pageSizeBytes)
            val best = versionChoices.firstOrNull { it.apiLevel == bestApi }
            if (best != null && best.apiLevel != selectedApiLevel) {
                selectedApiLevel = best.apiLevel
                if (!customNameEdited) {
                    instanceName = "Android ${best.androidVersion}"
                }
            }
        }
    }

    LaunchedEffect(vromPreview) {
        if (!usePickedPreview) return@LaunchedEffect
        val valid = vromPreview as? VromPreviewState.Valid ?: return@LaunchedEffect
        selectedApiLevel = valid.inspection.manifest.apiLevel
        if (!customNameEdited) {
            instanceName = valid.inspection.manifest.displayName.ifBlank {
                "Android ${valid.inspection.manifest.androidVersion}"
            }
        }
    }

    val currentVersionChoice = versionChoices.firstOrNull { it.apiLevel == selectedApiLevel }
        ?: versionChoices.first()

    fun selectVersion(choice: AndroidVersionChoice) {
        if (!choice.isCompatibleWithHost(compat.pageSizeBytes)) return
        userSelectedVersion = true
        selectedApiLevel = choice.apiLevel
        if (usePickedPreview) {
            val picked = vromPreview as? VromPreviewState.Valid
            if (picked == null || picked.inspection.manifest.apiLevel != choice.apiLevel) {
                usePickedPreview = false
            }
        }
        if (!customNameEdited) {
            instanceName = "Android ${choice.androidVersion}"
        }
    }

    val activeRomSource = currentVersionChoice.resolveRom(
        compat.pageSizeBytes, selectedLocalPath, selectedBuiltInId, usePickedPreview, vromPreview, selectedBundledId,
    )
    val activeRomIncludesGms = when (activeRomSource) {
        is SelectedRomSource.BundledAsset -> activeRomSource.rom.includesGapps
        is SelectedRomSource.LocalFile -> activeRomSource.entry.includesGapps
        is SelectedRomSource.BuiltInCatalogRom -> activeRomSource.status.spec.includesGoogleServices
        is SelectedRomSource.PickedPreview -> activeRomSource.preview.includesGapps
        null -> false
    }
    val bundledGms = bundledAddons.gappsFor(currentVersionChoice.apiLevel)
    val hasLocalGapps = localGapps.any { it.summary.valid && it.summary.apiLevel == currentVersionChoice.apiLevel }
    val gmsAvailable = activeRomIncludesGms || bundledGms != null || hasLocalGapps
    val needsRomDownload = activeRomSource is SelectedRomSource.BuiltInCatalogRom && !activeRomSource.status.isReadyLocally

    val resolution = DisplayResolutionPreset.entries.firstOrNull { it.id == resolutionId }
        ?: DisplayResolutionPreset.AUTO
    val presetLabel = DeviceProfilePresets.all.firstOrNull { it.id == selectedPresetId }?.label
        ?: "与宿主一致"

    fun submitCreation(autoStart: Boolean) {
        val source = activeRomSource ?: return
        val opts = CreateInstanceOptions(
            name = instanceName.trim().ifBlank { "Android ${currentVersionChoice.androidVersion}" },
            presetId = selectedPresetId,
            resolution = resolution,
            ramMb = ramMb.coerceIn(minRamMb, hostMaxRamMb),
            containerRootEnabled = rootEnabled,
            lsposedEnabled = lsposedEnabled && bundledAddons.lsposedBundled,
            googleServicesEnabled = gmsEnabled && gmsAvailable,
            installAuroraStore = auroraStoreEnabled && bundledAddons.auroraStoreBundled,
            keepAliveScreenOff = screenOffEnabled,
            autoStart = autoStart,
        )
        when (source) {
            is SelectedRomSource.BundledAsset ->
                vm.createFromBundledRom(source.rom, opts) { id -> onCreated(id, autoStart) }
            is SelectedRomSource.LocalFile ->
                vm.createFromLocalVrom(source.entry, opts) { id -> onCreated(id, autoStart) }
            is SelectedRomSource.BuiltInCatalogRom ->
                vm.createFromBuiltInRom(source.status.spec.id, opts) { id -> onCreated(id, autoStart) }
            is SelectedRomSource.PickedPreview ->
                vm.createInstanceFromPendingPreview(opts) { id -> onCreated(id, autoStart) }
        }
    }

    val busy = isCreating || romDownload != null
    val canSubmitFinal = compat.isCompatible && !busy && activeRomSource != null
    val canAdvanceStep = when (currentStep) {
        CREATE_STEP_BASIC -> instanceName.isNotBlank()
        CREATE_STEP_ANDROID_VERSION -> currentVersionChoice.isCompatibleWithHost(compat.pageSizeBytes)
        CREATE_STEP_ROM -> activeRomSource != null
        else -> canSubmitFinal
    }

    BackHandler(enabled = !busy && currentStep > CREATE_STEP_BASIC) {
        currentStep -= 1
    }

    if (showPresetDialog) {
        DevicePresetPickerDialog(
            selectedPresetId = selectedPresetId,
            onSelect = {
                selectedPresetId = it
                showPresetDialog = false
            },
            onDismiss = { showPresetDialog = false },
        )
    }
    if (showSpecDialog) {
        SpecPickerDialog(
            resolutionId = resolutionId,
            ramMb = ramMb.coerceIn(minRamMb, hostMaxRamMb),
            minRamMb = minRamMb,
            hostMaxRamMb = hostMaxRamMb,
            onResolutionChange = { resolutionId = it },
            onRamChange = { ramMb = it.coerceIn(minRamMb, hostMaxRamMb) },
            onDismiss = { showSpecDialog = false },
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = { Text("新建虚拟机", style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (currentStep > CREATE_STEP_BASIC) currentStep -= 1 else onBack()
                        },
                        enabled = !isCreating,
                    ) {
                        Icon(OpenDroidIcons.ArrowBack, contentDescription = "返回", modifier = Modifier.size(22.dp))
                    }
                },
            )
        },
        bottomBar = {
            CreateBottomBar(
                currentStep = currentStep,
                busy = busy,
                isDownloading = romDownload != null,
                needsRomDownload = needsRomDownload,
                canSubmitFinal = canSubmitFinal,
                canAdvanceStep = canAdvanceStep,
                onCancelDownload = { vm.cancelRomDownload() },
                onPrevStep = { if (currentStep > CREATE_STEP_BASIC) currentStep -= 1 },
                onNextStep = { if (currentStep < CREATE_STEP_SERVICES) currentStep += 1 },
                onSubmitStart = { submitCreation(autoStart = true) },
                onSubmitOnly = { submitCreation(autoStart = false) },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!banner.isNullOrBlank()) {
                BannerMessageCard(banner.orEmpty(), onDismiss = { vm.clearBanner() })
            }

            WizardStepIndicator(
                currentStep = currentStep,
                onSelectStep = { target ->
                    if (target < currentStep) currentStep = target
                },
            )

            romDownload?.let { dl ->
                RomDownloadProgressCard(
                    title = BuiltInRomCatalog.findById(dl.romId)?.fileName?.removeSuffix(".vrom") ?: "镜像",
                    downloadedBytes = dl.downloadedBytes,
                    totalBytes = dl.totalBytes,
                    fraction = dl.fraction,
                    bytesPerSecond = dl.bytesPerSecond,
                )
            }

            when (currentStep) {
                CREATE_STEP_BASIC -> StepBasicConfig(
                    instanceName = instanceName,
                    presetLabel = presetLabel,
                    resolution = resolution,
                    ramMb = ramMb.coerceIn(minRamMb, hostMaxRamMb),
                    onNameChange = {
                        instanceName = it.take(28)
                        customNameEdited = true
                    },
                    onEditPreset = { showPresetDialog = true },
                    onEditSpec = { showSpecDialog = true },
                )

                CREATE_STEP_ANDROID_VERSION -> StepAndroidVersion(
                    versionChoices = versionChoices,
                    selectedApiLevel = selectedApiLevel,
                    hostPageSize = compat.pageSizeBytes,
                    onSelectVersion = ::selectVersion,
                )

                CREATE_STEP_ROM -> StepRomSelection(
                    versionChoice = currentVersionChoice,
                    hostPageSize = compat.pageSizeBytes,
                    selectedSource = activeRomSource,
                    vromPreview = vromPreview.takeIf { usePickedPreview },
                    compatOk = compat.isCompatible,
                    busy = busy,
                    onSelectBundled = { rom ->
                        selectedBundledId = rom.id
                        selectedLocalPath = ""
                        selectedBuiltInId = ""
                        usePickedPreview = false
                        if (!customNameEdited) instanceName = "Android ${rom.androidVersion}"
                    },
                    onSelectLocal = { entry ->
                        selectedBundledId = ""
                        selectedLocalPath = entry.file.absolutePath
                        selectedBuiltInId = ""
                        usePickedPreview = false
                        if (!customNameEdited) instanceName = entry.file.nameWithoutExtension
                    },
                    onSelectBuiltIn = { status ->
                        selectedBundledId = ""
                        selectedBuiltInId = status.spec.id
                        selectedLocalPath = ""
                        usePickedPreview = false
                        if (!customNameEdited) instanceName = status.spec.defaultInstanceName
                    },
                    onPickLocalVrom = { pickVrom.launch(arrayOf("*/*")) },
                )

                else -> StepInitialServices(
                    apiLevel = currentVersionChoice.apiLevel,
                    romIncludesGms = activeRomIncludesGms,
                    bundledAddons = bundledAddons,
                    hasLocalGapps = hasLocalGapps,
                    gmsEnabled = gmsEnabled,
                    rootEnabled = rootEnabled,
                    lsposedEnabled = lsposedEnabled,
                    auroraStoreEnabled = auroraStoreEnabled,
                    screenOffEnabled = screenOffEnabled,
                    onGmsChange = { gmsEnabled = it },
                    onRootChange = { rootEnabled = it },
                    onLsposedChange = { lsposedEnabled = it },
                    onAuroraChange = { auroraStoreEnabled = it },
                    onScreenOffChange = { screenOffEnabled = it },
                )
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}
