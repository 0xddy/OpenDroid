package io.opendroid.app.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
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
import kotlin.math.roundToInt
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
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
import io.opendroid.app.VmQuickTemplate
import io.opendroid.app.VmQuickTemplates
import io.opendroid.app.VmVersionCatalog
import io.opendroid.app.VromPreviewState
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.OpenDroidSemantics
import io.opendroid.image.BuiltInRomCatalog
import io.opendroid.instance.DeviceProfilePresets
import io.opendroid.runtime.BundledAddonsInfo
import java.io.File

private const val MODE_QUICK = 0
private const val MODE_STANDARD = 1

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
    val semantics = OpenDroidSemantics.current
    val compat by vm.compatibility.collectAsStateWithLifecycle()
    val builtInRoms by vm.builtInRoms.collectAsStateWithLifecycle()
    val localVromEntries by vm.localVromEntries.collectAsStateWithLifecycle()
    val localGapps by vm.localGapps.collectAsStateWithLifecycle()
    val vromPreview by vm.vromPreview.collectAsStateWithLifecycle()
    val romDownload by vm.romDownload.collectAsStateWithLifecycle()
    val isCreating by vm.isCreatingInstance.collectAsStateWithLifecycle()
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()
    val bundledAddons = vm.bundledAddons

    val versionChoices = remember(localVromEntries, builtInRoms, bundledAddons) {
        VmVersionCatalog.buildChoices(
            localVroms = localVromEntries,
            builtInRoms = builtInRoms,
            bundledGmsApiLevels = bundledAddons.gappsByApi.keys,
        )
    }

    val defaultApiLevel = remember(versionChoices, compat.pageSizeBytes) {
        versionChoices.firstOrNull { it.hasReadyRomForHost(compat.pageSizeBytes) }?.apiLevel
            ?: versionChoices.firstOrNull { it.isCompatibleWithHost(compat.pageSizeBytes) }?.apiLevel
            ?: 36
    }

    var createMode by rememberSaveable {
        mutableIntStateOf(if (!initialLocalVromPath.isNullOrBlank()) MODE_STANDARD else MODE_QUICK)
    }
    var standardStep by rememberSaveable {
        mutableIntStateOf(if (!initialLocalVromPath.isNullOrBlank()) STEP_ROM else STEP_BASIC)
    }

    // Quick Create template
    var selectedTemplateId by rememberSaveable { mutableStateOf(VmQuickTemplates.ID_CLEAN) }
    val selectedTemplate = VmQuickTemplates.all.firstOrNull { it.id == selectedTemplateId } ?: VmQuickTemplates.all.first()

    // Shared configuration state
    val hostMaxRamMb = compat.totalRamMb.coerceAtLeast(1024)
    val minRamMb = 1024.coerceAtMost(hostMaxRamMb)
    var selectedApiLevel by rememberSaveable { mutableIntStateOf(defaultApiLevel) }
    var customNameEdited by rememberSaveable { mutableStateOf(false) }
    var instanceName by rememberSaveable {
        mutableStateOf(VmQuickTemplates.defaultNameFor(selectedTemplate, (defaultApiLevel - 20).toString()))
    }
    var selectedPresetId by rememberSaveable { mutableStateOf(selectedTemplate.defaultPresetId) }
    var resolutionId by rememberSaveable { mutableStateOf(selectedTemplate.defaultResolution.id) }
    var ramMb by rememberSaveable { mutableIntStateOf(selectedTemplate.defaultRamMb.coerceIn(minRamMb, hostMaxRamMb)) }

    // Standard Create ROM selection
    var selectedLocalPath by rememberSaveable { mutableStateOf(initialLocalVromPath.orEmpty()) }
    var selectedBuiltInId by rememberSaveable { mutableStateOf("") }
    var usePickedPreview by rememberSaveable { mutableStateOf(false) }

    // Initial feature services (all offline bundled inside APK)
    var gmsEnabled by rememberSaveable { mutableStateOf(selectedTemplate.gmsEnabled) }
    var rootEnabled by rememberSaveable { mutableStateOf(selectedTemplate.rootEnabled) }
    var lsposedEnabled by rememberSaveable { mutableStateOf(selectedTemplate.lsposedEnabled) }
    var auroraStoreEnabled by rememberSaveable { mutableStateOf(selectedTemplate.auroraStoreEnabled) }
    var screenOffEnabled by rememberSaveable { mutableStateOf(false) }

    var showNameDialog by remember { mutableStateOf(false) }
    var showPresetDialog by remember { mutableStateOf(false) }
    var showSpecDialog by remember { mutableStateOf(false) }

    val pickVrom = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            selectedLocalPath = ""
            selectedBuiltInId = ""
            usePickedPreview = true
            vm.inspectDocumentUri(uri)
        }
    }

    LaunchedEffect(Unit) {
        vm.refreshLocalFiles()
        if (!initialLocalVromPath.isNullOrBlank()) {
            val file = File(initialLocalVromPath)
            if (file.isFile) {
                vm.inspectLocalVrom(file)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { vm.cancelVromPreview() }
    }

    // Keep selectedApiLevel valid whenever scanned local ROMs arrive.
    LaunchedEffect(versionChoices, compat.pageSizeBytes) {
        val currentChoice = versionChoices.firstOrNull { it.apiLevel == selectedApiLevel }
        if (currentChoice == null || !currentChoice.isCompatibleWithHost(compat.pageSizeBytes)) {
            val best = versionChoices.firstOrNull { it.hasReadyRomForHost(compat.pageSizeBytes) }
                ?: versionChoices.firstOrNull { it.isCompatibleWithHost(compat.pageSizeBytes) }
            if (best != null) {
                selectedApiLevel = best.apiLevel
                if (!customNameEdited) {
                    instanceName = VmQuickTemplates.defaultNameFor(selectedTemplate, best.androidVersion)
                }
            }
        }
    }

    // Sync picked local .vrom preview into selectedApiLevel and default name.
    LaunchedEffect(vromPreview) {
        val valid = vromPreview as? VromPreviewState.Valid ?: return@LaunchedEffect
        selectedApiLevel = valid.inspection.manifest.apiLevel
        if (selectedLocalPath.isNotBlank()) {
            usePickedPreview = false
        }
        if (!customNameEdited) {
            instanceName = valid.inspection.manifest.displayName.ifBlank {
                "Android ${valid.inspection.manifest.androidVersion}"
            }
        }
    }

    val currentVersionChoice = versionChoices.firstOrNull { it.apiLevel == selectedApiLevel }
        ?: versionChoices.first()

    // Ensure Standard Create Step 3 always has a valid ROM preselected when switching Android versions.
    LaunchedEffect(currentVersionChoice, compat.pageSizeBytes, createMode) {
        if (createMode != MODE_STANDARD) return@LaunchedEffect
        val validPicked = (vromPreview as? VromPreviewState.Valid)
            ?.takeIf { usePickedPreview && it.inspection.manifest.apiLevel == currentVersionChoice.apiLevel }
        if (validPicked != null) return@LaunchedEffect

        val localMatch = currentVersionChoice.readyLocalRoms
            .firstOrNull { it.file.absolutePath == selectedLocalPath && it.supportsPageSize(compat.pageSizeBytes) }
        val builtInMatch = currentVersionChoice.builtInRoms
            .firstOrNull { it.spec.id == selectedBuiltInId && compat.pageSizeBytes in it.spec.pageSizes }
        if (localMatch == null && builtInMatch == null) {
            val autoLocal = currentVersionChoice.readyLocalRoms.firstOrNull { it.supportsPageSize(compat.pageSizeBytes) }
            val autoBuiltIn = currentVersionChoice.builtInRoms.firstOrNull {
                it.isReadyLocally && compat.pageSizeBytes in it.spec.pageSizes
            } ?: currentVersionChoice.builtInRoms.firstOrNull { compat.pageSizeBytes in it.spec.pageSizes }
            selectedLocalPath = autoLocal?.file?.absolutePath.orEmpty()
            selectedBuiltInId = if (autoLocal == null) autoBuiltIn?.spec?.id.orEmpty() else ""
            usePickedPreview = false
        }
    }

    fun applyTemplate(template: VmQuickTemplate) {
        selectedTemplateId = template.id
        selectedPresetId = template.defaultPresetId
        resolutionId = template.defaultResolution.id
        ramMb = template.defaultRamMb.coerceIn(minRamMb, hostMaxRamMb)
        rootEnabled = template.rootEnabled
        lsposedEnabled = template.lsposedEnabled && bundledAddons.lsposedBundled
        gmsEnabled = template.gmsEnabled
        auroraStoreEnabled = template.auroraStoreEnabled
        if (!customNameEdited) {
            instanceName = VmQuickTemplates.defaultNameFor(template, currentVersionChoice.androidVersion)
        }
    }

    fun selectVersion(choice: AndroidVersionChoice) {
        if (!choice.isCompatibleWithHost(compat.pageSizeBytes)) return
        selectedApiLevel = choice.apiLevel
        if (usePickedPreview) {
            val picked = vromPreview as? VromPreviewState.Valid
            if (picked == null || picked.inspection.manifest.apiLevel != choice.apiLevel) {
                usePickedPreview = false
            }
        }
        if (!customNameEdited) {
            instanceName = if (createMode == MODE_QUICK) {
                VmQuickTemplates.defaultNameFor(selectedTemplate, choice.androidVersion)
            } else {
                "Android ${choice.androidVersion}"
            }
        }
    }

    // Resolve active ROM source for either mode.
    val pickedPreviewForVersion = (vromPreview as? VromPreviewState.Valid)
        ?.takeIf { it.inspection.manifest.apiLevel == currentVersionChoice.apiLevel }

    val resolvedQuickRom: SelectedRomSource? = if (usePickedPreview && pickedPreviewForVersion != null) {
        SelectedRomSource.PickedPreview(pickedPreviewForVersion)
    } else {
        VmVersionCatalog.resolveQuickRom(currentVersionChoice, selectedTemplate, compat.pageSizeBytes)
    }

    val resolvedStandardRom: SelectedRomSource? = when {
        usePickedPreview && pickedPreviewForVersion != null -> SelectedRomSource.PickedPreview(pickedPreviewForVersion)
        selectedLocalPath.isNotBlank() -> currentVersionChoice.readyLocalRoms
            .firstOrNull { it.file.absolutePath == selectedLocalPath && it.supportsPageSize(compat.pageSizeBytes) }
            ?.let(SelectedRomSource::LocalFile)
        selectedBuiltInId.isNotBlank() -> currentVersionChoice.builtInRoms
            .firstOrNull { it.spec.id == selectedBuiltInId && compat.pageSizeBytes in it.spec.pageSizes }
            ?.let(SelectedRomSource::BuiltInCatalogRom)
        else -> null
    }

    val activeRomSource = if (createMode == MODE_QUICK) resolvedQuickRom else resolvedStandardRom

    val activeRomIncludesGms = when (activeRomSource) {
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
        val useRoot = if (createMode == MODE_QUICK) selectedTemplate.rootEnabled else rootEnabled
        val useLsposed = if (createMode == MODE_QUICK) {
            selectedTemplate.lsposedEnabled && bundledAddons.lsposedBundled
        } else {
            lsposedEnabled && bundledAddons.lsposedBundled
        }
        val useGms = (if (createMode == MODE_QUICK) selectedTemplate.gmsEnabled else gmsEnabled) && gmsAvailable
        val useAurora = (if (createMode == MODE_QUICK) selectedTemplate.auroraStoreEnabled else auroraStoreEnabled) &&
            bundledAddons.auroraStoreBundled
        val opts = CreateInstanceOptions(
            name = instanceName.trim().ifBlank { "Android ${currentVersionChoice.androidVersion}" },
            presetId = selectedPresetId,
            resolution = resolution,
            ramMb = ramMb.coerceIn(minRamMb, hostMaxRamMb),
            containerRootEnabled = useRoot,
            lsposedEnabled = useLsposed,
            googleServicesEnabled = useGms,
            installAuroraStore = useAurora,
            keepAliveScreenOff = if (createMode == MODE_QUICK) false else screenOffEnabled,
            autoStart = autoStart,
        )
        when (source) {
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
    val canAdvanceStep = when (standardStep) {
        STEP_BASIC -> instanceName.isNotBlank()
        STEP_ANDROID_VERSION -> currentVersionChoice.isCompatibleWithHost(compat.pageSizeBytes)
        STEP_ROM -> resolvedStandardRom != null
        else -> canSubmitFinal
    }

    BackHandler(enabled = !busy && createMode == MODE_STANDARD && standardStep > STEP_BASIC) {
        standardStep -= 1
    }

    // --- Dialogs ---
    if (showNameDialog) {
        NameEditDialog(
            initial = instanceName,
            onDismiss = { showNameDialog = false },
            onConfirm = { trimmed ->
                instanceName = trimmed
                customNameEdited = true
                showNameDialog = false
            },
        )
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
                            if (createMode == MODE_STANDARD && standardStep > STEP_BASIC) {
                                standardStep -= 1
                            } else {
                                onBack()
                            }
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
                createMode = createMode,
                standardStep = standardStep,
                busy = busy,
                isDownloading = romDownload != null,
                needsRomDownload = needsRomDownload,
                canSubmitFinal = canSubmitFinal,
                canAdvanceStep = canAdvanceStep,
                onCancelDownload = { vm.cancelRomDownload() },
                onPrevStep = { if (standardStep > STEP_BASIC) standardStep -= 1 },
                onNextStep = { if (standardStep < STEP_SERVICES) standardStep += 1 },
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

            ExpressiveSegmentedTabs(
                tabs = listOf("快速创建", "标准创建"),
                selectedIndex = createMode,
                onSelect = { idx ->
                    createMode = idx
                    if (idx == MODE_QUICK && !customNameEdited) {
                        instanceName = VmQuickTemplates.defaultNameFor(selectedTemplate, currentVersionChoice.androidVersion)
                    }
                },
            )

            romDownload?.let { dl ->
                RomDownloadProgressCard(
                    title = BuiltInRomCatalog.findById(dl.romId)?.title ?: "镜像",
                    downloadedBytes = dl.downloadedBytes,
                    totalBytes = dl.totalBytes,
                    fraction = dl.fraction,
                    bytesPerSecond = dl.bytesPerSecond,
                )
            }

            if (createMode == MODE_QUICK) {
                QuickCreateContent(
                    selectedTemplate = selectedTemplate,
                    instanceName = instanceName,
                    presetLabel = presetLabel,
                    resolution = resolution,
                    ramMb = ramMb,
                    versionChoices = versionChoices,
                    selectedApiLevel = selectedApiLevel,
                    hostPageSize = compat.pageSizeBytes,
                    resolvedRom = resolvedQuickRom,
                    bundledAddons = bundledAddons,
                    vromPreview = vromPreview,
                    busy = busy,
                    compatOk = compat.isCompatible,
                    onSelectTemplate = ::applyTemplate,
                    onEditName = { showNameDialog = true },
                    onEditPreset = { showPresetDialog = true },
                    onEditSpec = { showSpecDialog = true },
                    onSelectVersion = ::selectVersion,
                    onPickLocalVrom = { pickVrom.launch(arrayOf("*/*")) },
                )
            } else {
                StandardStepIndicator(
                    currentStep = standardStep,
                    onSelectStep = { target ->
                        if (target < standardStep) standardStep = target
                    },
                )

                when (standardStep) {
                    STEP_BASIC -> StandardStepBasicConfig(
                        instanceName = instanceName,
                        presetLabel = presetLabel,
                        resolution = resolution,
                        ramMb = ramMb,
                        onNameChange = {
                            instanceName = it.take(28)
                            customNameEdited = true
                        },
                        onEditPreset = { showPresetDialog = true },
                        onEditSpec = { showSpecDialog = true },
                    )

                    STEP_ANDROID_VERSION -> StandardStepAndroidVersion(
                        versionChoices = versionChoices,
                        selectedApiLevel = selectedApiLevel,
                        hostPageSize = compat.pageSizeBytes,
                        onSelectVersion = ::selectVersion,
                    )

                    STEP_ROM -> StandardStepRomSelection(
                        versionChoice = currentVersionChoice,
                        hostPageSize = compat.pageSizeBytes,
                        selectedLocalPath = selectedLocalPath,
                        selectedBuiltInId = selectedBuiltInId,
                        usePickedPreview = usePickedPreview,
                        vromPreview = vromPreview,
                        compatOk = compat.isCompatible,
                        busy = busy,
                        onSelectLocal = { entry ->
                            selectedLocalPath = entry.file.absolutePath
                            selectedBuiltInId = ""
                            usePickedPreview = false
                            if (!customNameEdited) instanceName = entry.displayName
                        },
                        onSelectBuiltIn = { status ->
                            selectedBuiltInId = status.spec.id
                            selectedLocalPath = ""
                            usePickedPreview = false
                            if (!customNameEdited) instanceName = status.spec.defaultInstanceName
                            if (status.spec.defaultPresetId != "host") {
                                selectedPresetId = status.spec.defaultPresetId
                            }
                            if (status.spec.includesGoogleServices) {
                                gmsEnabled = true
                            }
                        },
                        onPickLocalVrom = { pickVrom.launch(arrayOf("*/*")) },
                    )

                    else -> StandardStepInitialServices(
                        instanceName = instanceName.ifBlank { "Android ${currentVersionChoice.androidVersion}" },
                        androidVersion = currentVersionChoice.androidVersion,
                        apiLevel = currentVersionChoice.apiLevel,
                        romTitle = romSourceDisplayTitle(resolvedStandardRom),
                        presetLabel = presetLabel,
                        ramMb = ramMb,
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
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickCreateContent(
    selectedTemplate: VmQuickTemplate,
    instanceName: String,
    presetLabel: String,
    resolution: DisplayResolutionPreset,
    ramMb: Int,
    versionChoices: List<AndroidVersionChoice>,
    selectedApiLevel: Int,
    hostPageSize: Int,
    resolvedRom: SelectedRomSource?,
    bundledAddons: BundledAddonsInfo,
    vromPreview: VromPreviewState?,
    busy: Boolean,
    compatOk: Boolean,
    onSelectTemplate: (VmQuickTemplate) -> Unit,
    onEditName: () -> Unit,
    onEditPreset: () -> Unit,
    onEditSpec: () -> Unit,
    onSelectVersion: (AndroidVersionChoice) -> Unit,
    onPickLocalVrom: () -> Unit,
) {
    val semantics = OpenDroidSemantics.current

    ExpressiveSectionHeader("选择模板")
    ExpressiveTileGroup {
        for (template in VmQuickTemplates.all) {
            tile {
                val selected = template.id == selectedTemplate.id
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelectTemplate(template) }
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = templateIcon(template.id),
                        contentDescription = null,
                        tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                        Text(
                            text = template.title,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = template.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (tag in template.tags.take(2)) {
                            ExpressivePillTag(tag)
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    SelectionIndicator(selected = selected)
                }
            }
        }
    }

    ExpressiveSectionHeader("基础配置")
    ExpressiveTileGroup {
        tile {
            ExpressiveActionRow(
                icon = OpenDroidIcons.EditName,
                title = "名称",
                trailingText = instanceName.ifBlank { "OpenDroid" },
                onClick = onEditName,
            )
        }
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

    ExpressiveSectionHeader("安卓版本")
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

    // Show matched ROM status or inline local .vrom import when no ROM is cached for the selected version.
    if (resolvedRom != null) {
        val activeServices = buildList {
            if (selectedTemplate.gmsEnabled) add("GMS")
            if (selectedTemplate.rootEnabled) add("Root")
            if (selectedTemplate.lsposedEnabled && bundledAddons.lsposedBundled) add("LSPosed")
        }
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "自动匹配 ROM",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val readyNow = resolvedRom !is SelectedRomSource.BuiltInCatalogRom || resolvedRom.status.isReadyLocally
                    Text(
                        text = if (readyNow) "本机就绪" else "首次需获取镜像",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (readyNow) semantics.running else MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    text = romSourceDisplayTitle(resolvedRom),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (activeServices.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (tag in activeServices) {
                            ExpressivePillTag(tag)
                        }
                    }
                }
            }
        }
    } else {
        ExpressiveTileGroup {
            tile {
                ExpressiveActionRow(
                    icon = OpenDroidIcons.LocalFile,
                    title = "导入 Android ${selectedApiLevel - 20} 本地 .vrom",
                    subtitle = "本机尚未发现该版本镜像 · 适配 ${hostPageSize / 1024} KB 页",
                    enabled = compatOk && !busy,
                    onClick = onPickLocalVrom,
                )
            }
        }
    }

    if (vromPreview != null && resolvedRom == null) {
        CompactLocalPreviewStatus(preview = vromPreview)
    }
}

@Composable
private fun StandardStepIndicator(
    currentStep: Int,
    onSelectStep: (Int) -> Unit,
) {
    val labels = listOf("1 配置", "2 版本", "3 ROM", "4 服务")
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
private fun StandardStepBasicConfig(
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
private fun StandardStepAndroidVersion(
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
private fun StandardStepRomSelection(
    versionChoice: AndroidVersionChoice,
    hostPageSize: Int,
    selectedLocalPath: String,
    selectedBuiltInId: String,
    usePickedPreview: Boolean,
    vromPreview: VromPreviewState?,
    compatOk: Boolean,
    busy: Boolean,
    onSelectLocal: (LocalVromEntry) -> Unit,
    onSelectBuiltIn: (BuiltInRomStatus) -> Unit,
    onPickLocalVrom: () -> Unit,
) {
    val semantics = OpenDroidSemantics.current

    if (versionChoice.readyLocalRoms.isNotEmpty()) {
        ExpressiveSectionHeader("本机 Android ${versionChoice.androidVersion} 镜像")
        ExpressiveTileGroup {
            for (entry in versionChoice.readyLocalRoms) {
                tile {
                    val compatible = entry.supportsPageSize(hostPageSize)
                    val selected = !usePickedPreview && selectedLocalPath == entry.file.absolutePath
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
                            Text(
                                text = entry.displayName,
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${pageLabel(entry.pageSizes)} · ${formatBytes(entry.file.length())} · ${entry.file.name}",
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
                                text = if (compatible) "本机就绪" else "仅 ${entry.pageSizes.first() / 1024} KB 页",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (compatible) semantics.running else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        SelectionIndicator(selected = selected)
                    }
                }
            }
        }
    }

    if (versionChoice.builtInRoms.isNotEmpty()) {
        ExpressiveSectionHeader("预设 Android ${versionChoice.androidVersion} ROM")
        ExpressiveTileGroup {
            for (entry in versionChoice.builtInRoms) {
                tile {
                    val compatible = hostPageSize in entry.spec.pageSizes
                    val selected = !usePickedPreview && selectedLocalPath.isBlank() && selectedBuiltInId == entry.spec.id
                    BuiltInRomTile(
                        icon = builtInRomIcon(entry.spec.id),
                        entry = entry,
                        compatible = compatible,
                        selected = selected,
                        onClick = { onSelectBuiltIn(entry) },
                    )
                }
            }
        }
    }

    ExpressiveSectionHeader("本地导入")
    ExpressiveTileGroup {
        tile {
            val validPicked = (vromPreview as? VromPreviewState.Valid)?.takeIf { usePickedPreview }
            ExpressiveActionRow(
                icon = OpenDroidIcons.LocalFile,
                title = "从文件管理器选择 .vrom",
                subtitle = validPicked?.inspection?.fileName
                    ?: "支持 Android ${versionChoice.androidVersion} · ${hostPageSize / 1024} KB 页镜像",
                enabled = compatOk && !busy,
                onClick = onPickLocalVrom,
            )
        }
    }

    if (usePickedPreview && vromPreview != null) {
        CompactLocalPreviewStatus(preview = vromPreview)
    }
}

@Composable
private fun StandardStepInitialServices(
    instanceName: String,
    androidVersion: String,
    apiLevel: Int,
    romTitle: String,
    presetLabel: String,
    ramMb: Int,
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

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = instanceName,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Android $androidVersion · $romTitle · $presetLabel · $ramMb MB",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    ExpressiveSectionHeader("初始服务")
    ExpressiveTileGroup {
        tile {
            val gmsSub = when {
                romIncludesGms || bundledGms != null -> "Play 商店与服务"
                hasLocalGapps -> "使用本地 GApps 包"
                else -> "需导入 API $apiLevel 本地 GApps 包"
            }
            ExpressiveToggleRow(
                icon = OpenDroidIcons.GooglePlay,
                title = "Google 服务",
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
    val readyLocalCount = choice.readyLocalRoms.count { it.supportsPageSize(hostPageSize) }
    val readyBuiltInCount = choice.builtInRoms.count { it.isReadyLocally && hostPageSize in it.spec.pageSizes }
    val statusText = when {
        !compatible -> "仅 4 KB 页"
        readyLocalCount > 0 || readyBuiltInCount > 0 -> "已就绪"
        choice.builtInRoms.any { hostPageSize in it.spec.pageSizes } -> "内置可选"
        else -> "本地导入"
    }
    val isReady = compatible && (readyLocalCount > 0 || readyBuiltInCount > 0)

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
                color = MaterialTheme.colorScheme.onSurface,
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
        SelectionIndicator(selected = selected)
    }
}

@Composable
private fun CreateBottomBar(
    createMode: Int,
    standardStep: Int,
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
            } else if (createMode == MODE_STANDARD && standardStep < STEP_SERVICES) {
                if (standardStep > STEP_BASIC) {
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
                val nextLabel = when (standardStep) {
                    STEP_BASIC -> "下一步：选择版本"
                    STEP_ANDROID_VERSION -> "下一步：选择 ROM"
                    else -> "下一步：初始服务"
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
                if (createMode == MODE_STANDARD) {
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
                Text("正在下载 $title", style = MaterialTheme.typography.titleSmall)
                Text(
                    "${(fraction * 100).toInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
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
                    "${formatBytes(downloadedBytes)} / ${formatBytes(totalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (bytesPerSecond > 0L) {
                    Text(
                        "${formatBytes(bytesPerSecond)}/s",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun NameEditDialog(
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var draft by remember { mutableStateOf(initial) }
    ExpressiveBottomSheet(
        title = "虚拟机名称",
        onDismiss = onDismiss,
        footer = {
            Button(
                onClick = {
                    val trimmed = draft.trim()
                    if (trimmed.isNotBlank()) onConfirm(trimmed) else onDismiss()
                },
                enabled = draft.trim().isNotBlank(),
                shape = RoundedCornerShape(50),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp),
            ) { Text("保存") }
        },
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it.take(28) },
                singleLine = true,
                placeholder = { Text("输入名称") },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            )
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

private fun pageLabel(sizes: List<Int>) = sizes.sorted().joinToString("·") { "${it / 1024}K" }

private fun templateIcon(templateId: String): ImageVector = when (templateId) {
    VmQuickTemplates.ID_GOOGLE -> OpenDroidIcons.GooglePlay
    VmQuickTemplates.ID_COLOROS -> OpenDroidIcons.ColorOsEmblem
    VmQuickTemplates.ID_DEV_XPOSED -> OpenDroidIcons.LSPosedHook
    else -> OpenDroidIcons.RomDisc
}

private fun builtInRomIcon(romId: String): ImageVector = when (romId) {
    BuiltInRomCatalog.ID_COLOROS_13 -> OpenDroidIcons.ColorOsEmblem
    BuiltInRomCatalog.ID_ANDROID13_GAPPS -> OpenDroidIcons.GooglePlay
    else -> OpenDroidIcons.RomDisc
}

private fun romSourceDisplayTitle(source: SelectedRomSource?): String = when (source) {
    is SelectedRomSource.LocalFile -> source.entry.displayName
    is SelectedRomSource.BuiltInCatalogRom -> source.status.spec.title
    is SelectedRomSource.PickedPreview -> source.preview.inspection.manifest.displayName
    null -> "未选择"
}

@Composable
private fun BuiltInRomTile(
    icon: ImageVector,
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
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(
                text = entry.spec.title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${pageLabel(entry.spec.pageSizes)} · ${entry.spec.subtitle}",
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
                    !compatible -> "仅 ${entry.spec.pageSizes.first() / 1024} KB 页"
                    entry.isReadyLocally -> "已就绪"
                    else -> formatBytes(entry.spec.expectedBytes)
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
        SelectionIndicator(selected = selected)
    }
}

@Composable
private fun SelectionIndicator(selected: Boolean) {
    Box(
        modifier = Modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(
                imageVector = OpenDroidIcons.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(13.dp),
            )
        }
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
                            text = "${preview.inspection.manifest.displayName} · 校验通过",
                            style = MaterialTheme.typography.titleSmall,
                            color = semantics.running,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "Android ${preview.inspection.manifest.androidVersion} · ${pageLabel(preview.inspection.manifest.pageSizes)} · ${formatBytes(preview.inspection.fileSizeBytes)}",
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
