package io.opendroid.app.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.AndroidVersionChoice
import io.opendroid.app.BuiltInRomStatus
import io.opendroid.app.CreateInstanceOptions
import io.opendroid.app.DisplayResolutionPreset
import io.opendroid.app.LocalVromEntry
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.SelectedRomSource
import io.opendroid.app.VmVersionCatalog
import io.opendroid.app.VromPreviewState
import io.opendroid.app.resolveRom
import io.opendroid.app.supportsPageSize
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.OpenDroidSemantics
import io.opendroid.image.BuiltInRomCatalog
import io.opendroid.engine.api.DeviceEnvironmentProfile
import io.opendroid.engine.api.DeviceProfilePresets
import io.opendroid.runtime.BundledAddonsInfo
import io.opendroid.runtime.BundledRomInfo
import java.io.File
import kotlin.math.roundToInt

private const val STEP_BASIC = 0
private const val STEP_ANDROID_VERSION = 1
private const val STEP_ROM = 2
private const val STEP_SERVICES = 3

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
        mutableIntStateOf(if (!initialLocalVromPath.isNullOrBlank()) STEP_ROM else STEP_BASIC)
    }

    // Step 1: Basic config
    val hostMaxRamMb = compat.totalRamMb.coerceAtLeast(1024)
    val minRamMb = 1024.coerceAtMost(hostMaxRamMb)
    var selectedApiLevel by rememberSaveable { mutableIntStateOf(defaultApiLevel) }
    var userSelectedVersion by rememberSaveable { mutableStateOf(initialBundledRom != null) }
    var customNameEdited by rememberSaveable { mutableStateOf(false) }
    var instanceName by rememberSaveable { mutableStateOf("Android ${defaultApiLevel - 20}") }
    var selectedPresetId by rememberSaveable { mutableStateOf(DeviceEnvironmentProfile.PRESET_HOST) }
    var resolutionId by rememberSaveable { mutableStateOf(DisplayResolutionPreset.AUTO.id) }
    var ramMb by rememberSaveable { mutableIntStateOf(2048.coerceIn(minRamMb, hostMaxRamMb)) }

    // Step 3: ROM selection
    var selectedBundledId by rememberSaveable { mutableStateOf(initialBundledRom?.id.orEmpty()) }
    var selectedLocalPath by rememberSaveable { mutableStateOf("") }
    var selectedBuiltInId by rememberSaveable { mutableStateOf("") }
    var usePickedPreview by rememberSaveable {
        mutableStateOf(!initialLocalVromPath.isNullOrBlank() && initialBundledRom == null)
    }

    // Step 4: Initial services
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

    // Keep selectedApiLevel valid and aligned with the best available ROM until the user explicitly chooses a version.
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

    // Sync picked local .vrom preview into selectedApiLevel and default name.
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
        STEP_BASIC -> instanceName.isNotBlank()
        STEP_ANDROID_VERSION -> currentVersionChoice.isCompatibleWithHost(compat.pageSizeBytes)
        STEP_ROM -> activeRomSource != null
        else -> canSubmitFinal
    }

    BackHandler(enabled = !busy && currentStep > STEP_BASIC) {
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
                            if (currentStep > STEP_BASIC) currentStep -= 1 else onBack()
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
                onPrevStep = { if (currentStep > STEP_BASIC) currentStep -= 1 },
                onNextStep = { if (currentStep < STEP_SERVICES) currentStep += 1 },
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
                STEP_BASIC -> StepBasicConfig(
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

                STEP_ANDROID_VERSION -> StepAndroidVersion(
                    versionChoices = versionChoices,
                    selectedApiLevel = selectedApiLevel,
                    hostPageSize = compat.pageSizeBytes,
                    onSelectVersion = ::selectVersion,
                )

                STEP_ROM -> StepRomSelection(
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

@Composable
private fun WizardStepIndicator(
    currentStep: Int,
    onSelectStep: (Int) -> Unit,
) {
    val labels = listOf("1 配置", "2 版本", "3 ROM", "4 预载服务")
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        labels.forEachIndexed { idx, label ->
            val active = idx == currentStep
            val completed = idx < currentStep
            val containerColor = when {
                active -> MaterialTheme.colorScheme.primaryContainer
                completed -> MaterialTheme.colorScheme.surfaceContainerHigh
                else -> MaterialTheme.colorScheme.surfaceContainer
            }
            val textColor = when {
                active -> MaterialTheme.colorScheme.onPrimaryContainer
                completed -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = containerColor,
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(enabled = completed) { onSelectStep(idx) },
            ) {
                Box(
                    modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (completed) "✓ ${label.substringAfter(' ')}" else label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (active || completed) FontWeight.SemiBold else FontWeight.Medium,
                        color = textColor,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun StepBasicConfig(
    instanceName: String,
    presetLabel: String,
    resolution: DisplayResolutionPreset,
    ramMb: Int,
    onNameChange: (String) -> Unit,
    onEditPreset: () -> Unit,
    onEditSpec: () -> Unit,
) {
    ExpressiveSectionHeader("基本配置")
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "虚拟机名称",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = instanceName,
                onValueChange = onNameChange,
                singleLine = true,
                placeholder = { Text("输入名称") },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    ExpressiveTileGroup {
        tile {
            ExpressiveActionRow(
                icon = OpenDroidIcons.DeviceIdentity,
                title = "机型环境",
                trailingText = presetLabel,
                onClick = onEditPreset,
            )
        }
        tile {
            ExpressiveActionRow(
                icon = OpenDroidIcons.DisplaySpec,
                title = "分辨率与内存",
                trailingText = "${resolution.label} · $ramMb MB",
                onClick = onEditSpec,
            )
        }
    }
}

@Composable
private fun StepAndroidVersion(
    versionChoices: List<AndroidVersionChoice>,
    selectedApiLevel: Int,
    hostPageSize: Int,
    onSelectVersion: (AndroidVersionChoice) -> Unit,
) {
    ExpressiveSectionHeader("选择安卓版本")
    ExpressiveTileGroup {
        for (choice in versionChoices) {
            tile {
                AndroidVersionRow(
                    choice = choice,
                    hostPageSize = hostPageSize,
                    selected = choice.apiLevel == selectedApiLevel,
                    onClick = { onSelectVersion(choice) },
                )
            }
        }
    }
}

@Composable
private fun StepRomSelection(
    versionChoice: AndroidVersionChoice,
    hostPageSize: Int,
    selectedSource: SelectedRomSource?,
    vromPreview: VromPreviewState?,
    compatOk: Boolean,
    busy: Boolean,
    onSelectBundled: (BundledRomInfo) -> Unit,
    onSelectLocal: (LocalVromEntry) -> Unit,
    onSelectBuiltIn: (BuiltInRomStatus) -> Unit,
    onPickLocalVrom: () -> Unit,
) {
    val semantics = OpenDroidSemantics.current

    ExpressiveSectionHeader("选择 ROM · Android ${versionChoice.androidVersion}")
    ExpressiveTileGroup {
        for (rom in versionChoice.bundledRoms) {
            tile {
                val compatible = rom.supportsPageSize(hostPageSize)
                val selected = (selectedSource as? SelectedRomSource.BundledAsset)?.rom?.id == rom.id
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (compatible) 1f else 0.6f)
                        .clickable(enabled = compatible) { onSelectBundled(rom) }
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = OpenDroidIcons.RomDisc,
                        contentDescription = null,
                        tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                        Text(
                            text = rom.title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "纯净版 · ${rom.sizeBytes.formatBytes()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = if (compatible) semantics.runningContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = if (compatible) "已就绪" else rom.pageSizes.pageMismatchLabel(),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (compatible) semantics.running else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    ExpressiveCheckCircle(selected = selected)
                }
            }
        }

        for (entry in versionChoice.readyLocalRoms) {
            tile {
                val compatible = entry.supportsPageSize(hostPageSize)
                val selected = (selectedSource as? SelectedRomSource.LocalFile)?.entry == entry
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (compatible) 1f else 0.6f)
                        .clickable(enabled = compatible) { onSelectLocal(entry) }
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = OpenDroidIcons.RomDisc,
                        contentDescription = null,
                        tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                        val vromTitle = entry.file.nameWithoutExtension
                        val localSubtitle = if (entry.displayName != vromTitle) {
                            "${entry.displayName} · ${entry.file.length().formatBytes()}"
                        } else {
                            entry.file.length().formatBytes()
                        }
                        Text(
                            text = vromTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = localSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = if (compatible) semantics.runningContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = if (compatible) "已就绪" else entry.pageSizes.pageMismatchLabel(),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (compatible) semantics.running else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    ExpressiveCheckCircle(selected = selected)
                }
            }
        }

        for (entry in versionChoice.builtInRoms) {
            tile {
                val compatible = entry.supportsPageSize(hostPageSize)
                val selected = (selectedSource as? SelectedRomSource.BuiltInCatalogRom)?.status == entry
                BuiltInRomTile(
                    entry = entry,
                    compatible = compatible,
                    selected = selected,
                    onClick = { onSelectBuiltIn(entry) },
                )
            }
        }

        tile {
            val validPicked = (selectedSource as? SelectedRomSource.PickedPreview)?.preview
            ExpressiveActionRow(
                icon = OpenDroidIcons.LocalFile,
                title = "从本地选择 .vrom",
                subtitle = validPicked?.inspection?.fileName
                    ?: "导入 Android ${versionChoice.androidVersion} 镜像",
                enabled = compatOk && !busy,
                onClick = onPickLocalVrom,
            )
        }
    }

    if (vromPreview != null) {
        CompactLocalPreviewStatus(preview = vromPreview)
    }
}

@Composable
private fun StepInitialServices(
    apiLevel: Int,
    romIncludesGms: Boolean,
    bundledAddons: BundledAddonsInfo,
    hasLocalGapps: Boolean,
    gmsEnabled: Boolean,
    rootEnabled: Boolean,
    lsposedEnabled: Boolean,
    auroraStoreEnabled: Boolean,
    screenOffEnabled: Boolean,
    onGmsChange: (Boolean) -> Unit,
    onRootChange: (Boolean) -> Unit,
    onLsposedChange: (Boolean) -> Unit,
    onAuroraChange: (Boolean) -> Unit,
    onScreenOffChange: (Boolean) -> Unit,
) {
    val bundledGms = bundledAddons.gappsFor(apiLevel)
    val gmsAvailable = romIncludesGms || bundledGms != null || hasLocalGapps

    ExpressiveSectionHeader("预载服务")
    Text(if (romIncludesGms) "导入的镜像自带 Google 服务。其他选项仅应用到本虚拟机。"
        else "默认全部关闭。只为本虚拟机添加选中的服务。", style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    ExpressiveTileGroup {
        tile {
            val gmsSub = when {
                romIncludesGms -> "外部镜像自带"
                bundledGms != null -> "Play 商店、Play 服务和服务框架"
                hasLocalGapps -> "使用本地 GApps 包"
                else -> "需导入 API $apiLevel 本地 GApps 包"
            }
            ExpressiveToggleRow(
                icon = OpenDroidIcons.GooglePlay,
                title = "Google Play 商店与服务",
                subtitle = gmsSub,
                checked = gmsEnabled && gmsAvailable,
                enabled = gmsAvailable,
                onCheckedChange = onGmsChange,
            )
        }
        tile {
            ExpressiveToggleRow(
                icon = OpenDroidIcons.RootHash,
                title = "Root (su)",
                subtitle = "仅限本虚拟机",
                checked = rootEnabled,
                onCheckedChange = onRootChange,
            )
        }
        tile {
            val lspSub = if (bundledAddons.lsposedBundled) {
                "${bundledAddons.lsposedVersion} · Xposed 模块"
            } else {
                "当前版本不可用"
            }
            ExpressiveToggleRow(
                icon = OpenDroidIcons.LSPosedHook,
                title = "LSPosed",
                subtitle = lspSub,
                checked = lsposedEnabled && bundledAddons.lsposedBundled,
                enabled = bundledAddons.lsposedBundled,
                onCheckedChange = onLsposedChange,
            )
        }
        tile {
            val auroraSub = if (bundledAddons.auroraStoreBundled) {
                "免登录开源应用市场"
            } else {
                "当前版本不可用"
            }
            ExpressiveToggleRow(
                icon = OpenDroidIcons.InstallApk,
                title = "Aurora Store",
                subtitle = auroraSub,
                checked = auroraStoreEnabled && bundledAddons.auroraStoreBundled,
                enabled = bundledAddons.auroraStoreBundled,
                onCheckedChange = onAuroraChange,
            )
        }
        tile {
            ExpressiveToggleRow(
                icon = OpenDroidIcons.ScreenOffKeepAlive,
                title = "熄屏运行",
                subtitle = "后台挂机 · 增加耗电",
                checked = screenOffEnabled,
                onCheckedChange = onScreenOffChange,
            )
        }
    }
}

@Composable
private fun AndroidVersionRow(
    choice: AndroidVersionChoice,
    hostPageSize: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val semantics = OpenDroidSemantics.current
    val compatible = choice.isCompatibleWithHost(hostPageSize)
    val readyBundledCount = choice.bundledRoms.count { it.supportsPageSize(hostPageSize) }
    val readyLocalCount = choice.readyLocalRoms.count { it.supportsPageSize(hostPageSize) }
    val readyBuiltInCount = choice.builtInRoms.count { it.isReadyLocally && it.supportsPageSize(hostPageSize) }
    val statusText = when {
        !compatible -> "仅 4 KB 页"
        readyBundledCount > 0 || readyLocalCount > 0 || readyBuiltInCount > 0 -> "已就绪"
        choice.builtInRoms.any { it.supportsPageSize(hostPageSize) } -> "可下载"
        else -> "本地导入"
    }
    val isReady = compatible && (readyBundledCount > 0 || readyLocalCount > 0 || readyBuiltInCount > 0)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (compatible) 1f else 0.58f)
            .clickable(enabled = compatible, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = OpenDroidIcons.AndroidVersion,
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(
                text = choice.label,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = choice.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Surface(
            shape = RoundedCornerShape(50),
            color = if (isReady) semantics.runningContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelSmall,
                color = if (isReady) semantics.running else MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        ExpressiveCheckCircle(selected = selected)
    }
}

@Composable
private fun CreateBottomBar(
    currentStep: Int,
    busy: Boolean,
    isDownloading: Boolean,
    needsRomDownload: Boolean,
    canSubmitFinal: Boolean,
    canAdvanceStep: Boolean,
    onCancelDownload: () -> Unit,
    onPrevStep: () -> Unit,
    onNextStep: () -> Unit,
    onSubmitStart: () -> Unit,
    onSubmitOnly: () -> Unit,
) {
    val semantics = OpenDroidSemantics.current
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (busy) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = if (isDownloading) "下载镜像中…" else "创建虚拟机中…",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
                if (isDownloading) {
                    FilledTonalButton(
                        onClick = onCancelDownload,
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = semantics.dangerContainer,
                            contentColor = semantics.danger,
                        ),
                        modifier = Modifier.height(44.dp),
                    ) {
                        Text("取消", maxLines = 1, softWrap = false)
                    }
                }
            } else if (currentStep < STEP_SERVICES) {
                if (currentStep > STEP_BASIC) {
                    FilledTonalButton(
                        onClick = onPrevStep,
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = semantics.tonalSurface,
                            contentColor = semantics.onTonalSurface,
                        ),
                        contentPadding = PaddingValues(horizontal = 18.dp),
                        modifier = Modifier.height(44.dp),
                    ) {
                        Text("上一步", maxLines = 1, softWrap = false)
                    }
                }
                val nextLabel = when (currentStep) {
                    STEP_BASIC -> "下一步：选择版本"
                    STEP_ANDROID_VERSION -> "下一步：选择 ROM"
                    else -> "下一步 · 预载服务"
                }
                Button(
                    onClick = onNextStep,
                    enabled = canAdvanceStep,
                    shape = RoundedCornerShape(50),
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp),
                ) {
                    Text(nextLabel, maxLines = 1, softWrap = false)
                }
            } else {
                FilledTonalButton(
                    onClick = onPrevStep,
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = semantics.tonalSurface,
                        contentColor = semantics.onTonalSurface,
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    modifier = Modifier.height(44.dp),
                ) {
                    Text("上一步", maxLines = 1, softWrap = false)
                }
                Button(
                    onClick = onSubmitStart,
                    enabled = canSubmitFinal,
                    shape = RoundedCornerShape(50),
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp),
                ) {
                    Icon(
                        imageVector = if (needsRomDownload) OpenDroidIcons.DownloadCloud else OpenDroidIcons.PowerStart,
                        contentDescription = null,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (needsRomDownload) "下载并启动" else "创建并启动",
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                if (!needsRomDownload) {
                    FilledTonalButton(
                        onClick = onSubmitOnly,
                        enabled = canSubmitFinal,
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = semantics.tonalSurface,
                            contentColor = semantics.onTonalSurface,
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        modifier = Modifier.height(44.dp),
                    ) {
                        Text("仅创建", maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

@Composable
private fun RomDownloadProgressCard(
    title: String,
    downloadedBytes: Long,
    totalBytes: Long,
    fraction: Float,
    bytesPerSecond: Long,
) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "正在下载 $title",
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 12.dp),
                )
                Text(
                    text = "${(fraction * 100).toInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            LinearProgressIndicator(
                progress = { fraction.coerceIn(0.02f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(RoundedCornerShape(50)),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "${downloadedBytes.formatBytes()} / ${totalBytes.formatBytes()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (bytesPerSecond > 0L) {
                    Text(
                        "${bytesPerSecond.formatBytes()}/s",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun DevicePresetPickerDialog(
    selectedPresetId: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    ExpressiveBottomSheet(
        title = "机型环境",
        onDismiss = onDismiss,
    ) {
        ExpressiveTileGroup {
            for (preset in DeviceProfilePresets.all) {
                tile {
                    ExpressiveSelectRow(
                        title = preset.label,
                        subtitle = preset.summary,
                        selected = preset.id == selectedPresetId,
                        onClick = { onSelect(preset.id) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpecPickerDialog(
    resolutionId: String,
    ramMb: Int,
    minRamMb: Int,
    hostMaxRamMb: Int,
    onResolutionChange: (String) -> Unit,
    onRamChange: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val maxRamMb = hostMaxRamMb.coerceAtLeast(minRamMb)
    val clampedRam = ramMb.coerceIn(minRamMb, maxRamMb)
    val presetStops = remember(minRamMb, maxRamMb) {
        buildRamPresetStops(minRamMb, maxRamMb)
    }

    ExpressiveBottomSheet(
        title = "分辨率与内存",
        onDismiss = onDismiss,
        footer = {
            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(50),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp),
            ) { Text("完成") }
        },
    ) {
        ExpressiveSectionHeader("分辨率")
        ExpressiveTileGroup {
            for (opt in DisplayResolutionPreset.entries) {
                tile {
                    ExpressiveSelectRow(
                        title = opt.label,
                        subtitle = when (opt) {
                            DisplayResolutionPreset.AUTO -> "自动匹配当前设备屏幕比例"
                            DisplayResolutionPreset.HD_720 -> "低负载 · 320 DPI"
                            DisplayResolutionPreset.FHD_1080 -> "高清显示 · 420 DPI"
                        },
                        selected = opt.id == resolutionId,
                        onClick = { onResolutionChange(opt.id) },
                    )
                }
            }
        }

        ExpressiveSectionHeader("运行内存")
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "分配大小",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "$clampedRam MB",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                Slider(
                    value = clampedRam.toFloat(),
                    onValueChange = { raw ->
                        val snapped = snapRamMb(raw, minRamMb, maxRamMb)
                        onRamChange(snapped)
                    },
                    valueRange = minRamMb.toFloat()..maxRamMb.toFloat(),
                    enabled = maxRamMb > minRamMb,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "$minRamMb MB",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "宿主机上限 $maxRamMb MB",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (presetStops.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        for (stop in presetStops) {
                            val selected = clampedRam == stop
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                },
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .clickable { onRamChange(stop) },
                            ) {
                                Text(
                                    text = "${stop}M",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun snapRamMb(raw: Float, minRamMb: Int, maxRamMb: Int): Int {
    if (maxRamMb <= minRamMb) return minRamMb
    if (raw >= maxRamMb - 64f) return maxRamMb
    val step = 128
    val snapped = ((raw / step).roundToInt() * step)
    return snapped.coerceIn(minRamMb, maxRamMb)
}

internal fun buildRamPresetStops(minRamMb: Int, maxRamMb: Int): List<Int> {
    if (maxRamMb <= minRamMb) return listOf(minRamMb)
    val candidates = listOf(1024, 2048, 3072, 4096, 6144, 8192, 12288)
    val stops = candidates.filter { it in minRamMb..maxRamMb }.toMutableList()
    if (stops.isEmpty()) stops.add(minRamMb)
    if (maxRamMb - stops.last() >= 256) {
        stops.add(maxRamMb)
    }
    return stops.distinct()
}


@Composable
private fun BuiltInRomTile(
    entry: BuiltInRomStatus,
    compatible: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val semantics = OpenDroidSemantics.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (compatible) 1f else 0.65f)
            .clickable(enabled = compatible, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = OpenDroidIcons.RomDisc,
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(
                text = entry.spec.fileName.removeSuffix(".vrom"),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = entry.spec.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Surface(
            shape = RoundedCornerShape(50),
            color = if (compatible && entry.isReadyLocally) semantics.runningContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Text(
                text = when {
                    !compatible -> entry.spec.pageSizes.pageMismatchLabel()
                    entry.isReadyLocally -> "已就绪"
                    else -> entry.spec.expectedBytes.formatBytes()
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (compatible && entry.isReadyLocally) semantics.running else MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        ExpressiveCheckCircle(selected = selected)
    }
}

@Composable
private fun CompactLocalPreviewStatus(preview: VromPreviewState) {
    val semantics = OpenDroidSemantics.current
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = when (preview) {
            is VromPreviewState.Invalid -> semantics.dangerContainer
            else -> MaterialTheme.colorScheme.surfaceContainer
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (preview) {
                is VromPreviewState.Inspecting -> {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(
                        text = "正在校验 ${preview.displayLabel}…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                is VromPreviewState.Valid -> {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "${preview.inspection.fileName.removeSuffix(".vrom")} · 校验通过",
                            style = MaterialTheme.typography.titleSmall,
                            color = semantics.running,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "Android ${preview.inspection.manifest.androidVersion} · ${preview.inspection.fileSizeBytes.formatBytes()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                is VromPreviewState.Invalid -> {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "${preview.displayLabel} 校验失败",
                            style = MaterialTheme.typography.titleSmall,
                            color = semantics.danger,
                        )
                        Text(
                            text = preview.reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = semantics.danger,
                        )
                    }
                }
            }
        }
    }
}
