package io.opendroid.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.AlertDialog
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.BuiltInRomStatus
import io.opendroid.app.CreateInstanceOptions
import io.opendroid.app.DisplayResolutionPreset
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.VromPreviewState
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.OpenDroidSemantics
import io.opendroid.image.BuiltInRomCatalog
import io.opendroid.instance.DeviceEnvironmentProfile
import io.opendroid.instance.DeviceProfilePresets
import java.io.File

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
    val localVroms by vm.localVroms.collectAsStateWithLifecycle()
    val localGapps by vm.localGapps.collectAsStateWithLifecycle()
    val vromPreview by vm.vromPreview.collectAsStateWithLifecycle()
    val romDownload by vm.romDownload.collectAsStateWithLifecycle()
    val isCreating by vm.isCreatingInstance.collectAsStateWithLifecycle()
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()

    val initialBuiltIn = BuiltInRomCatalog.preferredRom(compat.pageSizeBytes)
    // Prefer a compatible built-in image. Until a universal ROM ships, 16 KB hosts open local import.
    var sourceTab by rememberSaveable {
        mutableIntStateOf(if (!initialLocalVromPath.isNullOrBlank() || initialBuiltIn == null) 1 else 0)
    }
    var selectedBuiltInId by rememberSaveable { mutableStateOf(initialBuiltIn?.id.orEmpty()) }
    var selectedLocalPath by rememberSaveable { mutableStateOf(initialLocalVromPath.orEmpty()) }

    var customNameEdited by rememberSaveable { mutableStateOf(false) }
    var instanceName by rememberSaveable { mutableStateOf(initialBuiltIn?.defaultInstanceName ?: "OpenDroid") }
    var selectedPresetId by rememberSaveable { mutableStateOf(initialBuiltIn?.defaultPresetId ?: "host") }
    var resolutionId by rememberSaveable { mutableStateOf(DisplayResolutionPreset.AUTO.id) }
    var ramMb by rememberSaveable { mutableIntStateOf(2048) }
    var rootEnabled by rememberSaveable { mutableStateOf(false) }
    var gmsEnabled by rememberSaveable { mutableStateOf(initialBuiltIn?.includesGoogleServices == true) }
    var screenOffEnabled by rememberSaveable { mutableStateOf(false) }

    var showNameDialog by remember { mutableStateOf(false) }
    var showPresetDialog by remember { mutableStateOf(false) }
    var showSpecDialog by remember { mutableStateOf(false) }

    val pickVrom = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            selectedLocalPath = ""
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

    // Update default name when a local file preview succeeds (unless user manually edited name).
    LaunchedEffect(vromPreview, sourceTab) {
        val valid = vromPreview as? VromPreviewState.Valid ?: return@LaunchedEffect
        if (sourceTab == 1 && !customNameEdited) {
            instanceName = valid.inspection.manifest.displayName.ifBlank { "OpenDroid" }
        }
    }

    val selectedBuiltInStatus = builtInRoms.firstOrNull { it.spec.id == selectedBuiltInId }
    val resolution = DisplayResolutionPreset.entries.firstOrNull { it.id == resolutionId }
        ?: DisplayResolutionPreset.AUTO
    val presetLabel = DeviceProfilePresets.all.firstOrNull { it.id == selectedPresetId }?.label
        ?: "与宿主一致"

    fun applyBuiltInSelection(status: BuiltInRomStatus) {
        selectedBuiltInId = status.spec.id
        if (!customNameEdited) {
            instanceName = status.spec.defaultInstanceName
        }
        selectedPresetId = status.spec.defaultPresetId
        gmsEnabled = status.spec.includesGoogleServices
    }

    val localPreview = vromPreview as? VromPreviewState.Valid
    val selectedApi = if (sourceTab == 0) selectedBuiltInStatus?.spec?.apiLevel else localPreview?.inspection?.manifest?.apiLevel
    val selectedHasBuiltInGms = if (sourceTab == 0) {
        selectedBuiltInStatus?.spec?.includesGoogleServices == true
    } else {
        localPreview?.includesGapps == true
    }
    val coreGapps = selectedApi?.let(BuiltInRomCatalog::coreGappsFor)
    val hasCachedGapps = localGapps.any { it.summary.valid && it.summary.apiLevel == selectedApi }
    val gmsAvailable = selectedHasBuiltInGms || hasCachedGapps || coreGapps != null

    fun buildOptions(autoStart: Boolean) = CreateInstanceOptions(
        name = instanceName.trim().ifBlank { "OpenDroid" },
        presetId = selectedPresetId,
        resolution = resolution,
        ramMb = ramMb,
        containerRootEnabled = rootEnabled,
        googleServicesEnabled = gmsEnabled && gmsAvailable,
        keepAliveScreenOff = screenOffEnabled,
        autoStart = autoStart,
    )

    val busy = isCreating || romDownload != null
    val canSubmit = compat.isCompatible && !busy && when (sourceTab) {
        0 -> selectedBuiltInStatus != null && compat.pageSizeBytes in selectedBuiltInStatus.spec.pageSizes
        else -> vromPreview is VromPreviewState.Valid
    }
    val needsGappsDownload = gmsEnabled && coreGapps != null && !selectedHasBuiltInGms && !hasCachedGapps
    val needsRomDownload = sourceTab == 0 && selectedBuiltInStatus != null && !selectedBuiltInStatus.isReadyLocally
    val needsDownload = needsRomDownload || needsGappsDownload

    if (showNameDialog) {
        var draft by remember { mutableStateOf(instanceName) }
        AlertDialog(
            onDismissRequest = { showNameDialog = false },
            shape = RoundedCornerShape(28.dp),
            icon = { Icon(OpenDroidIcons.EditName, contentDescription = null, modifier = Modifier.size(22.dp)) },
            title = { Text("虚拟机名称") },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it.take(28) },
                    singleLine = true,
                    placeholder = { Text("输入名称") },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val trimmed = draft.trim()
                        if (trimmed.isNotBlank()) {
                            instanceName = trimmed
                            customNameEdited = true
                        }
                        showNameDialog = false
                    },
                    shape = RoundedCornerShape(50),
                ) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { showNameDialog = false }) { Text("取消") }
            },
        )
    }

    if (showPresetDialog) {
        AlertDialog(
            onDismissRequest = { showPresetDialog = false },
            shape = RoundedCornerShape(28.dp),
            icon = { Icon(OpenDroidIcons.DeviceIdentity, contentDescription = null, modifier = Modifier.size(22.dp)) },
            title = { Text("机型环境") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(380.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (preset in DeviceProfilePresets.all) {
                        val selected = preset.id == selectedPresetId
                        FilledTonalButton(
                            onClick = {
                                selectedPresetId = preset.id
                                showPresetDialog = false
                            },
                            shape = RoundedCornerShape(16.dp),
                            colors = if (selected) {
                                ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            } else {
                                ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    contentColor = MaterialTheme.colorScheme.onSurface,
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = if (selected) "✓ ${preset.label}" else preset.label,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = preset.summary,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPresetDialog = false }) { Text("关闭") }
            },
        )
    }

    if (showSpecDialog) {
        val ramOptions = listOf(2048 to "2 GB", 4096 to "4 GB", 6144 to "6 GB")
        AlertDialog(
            onDismissRequest = { showSpecDialog = false },
            shape = RoundedCornerShape(28.dp),
            icon = { Icon(OpenDroidIcons.DisplaySpec, contentDescription = null, modifier = Modifier.size(22.dp)) },
            title = { Text("分辨率与内存") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("分辨率", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (opt in DisplayResolutionPreset.entries) {
                            val selected = opt.id == resolutionId
                            FilledTonalButton(
                                onClick = { resolutionId = opt.id },
                                shape = RoundedCornerShape(14.dp),
                                colors = if (selected) {
                                    ButtonDefaults.filledTonalButtonColors(
                                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                } else {
                                    ButtonDefaults.filledTonalButtonColors(
                                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        contentColor = MaterialTheme.colorScheme.onSurface,
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = if (selected) "✓ ${opt.label}" else opt.label,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                    Text("内存", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for ((mb, label) in ramOptions) {
                            val selected = ramMb == mb
                            FilledTonalButton(
                                onClick = { ramMb = mb },
                                shape = RoundedCornerShape(50),
                                colors = if (selected) {
                                    ButtonDefaults.filledTonalButtonColors(
                                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                } else {
                                    ButtonDefaults.filledTonalButtonColors(
                                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        contentColor = MaterialTheme.colorScheme.onSurface,
                                    )
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(label, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = { showSpecDialog = false }, shape = RoundedCornerShape(50)) { Text("完成") }
            },
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = { Text("新建虚拟机", style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(onClick = onBack, enabled = !isCreating) {
                        Icon(OpenDroidIcons.ArrowBack, contentDescription = "返回", modifier = Modifier.size(22.dp))
                    }
                },
            )
        },
        bottomBar = {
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
                                    text = if (romDownload != null) "下载镜像中…" else "创建虚拟机中…",
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }
                        if (romDownload != null) {
                            FilledTonalButton(
                                onClick = { vm.cancelRomDownload() },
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
                    } else {
                        Button(
                            onClick = {
                                val opts = buildOptions(autoStart = true)
                                if (sourceTab == 0) {
                                    vm.createFromBuiltInRom(selectedBuiltInId, opts) { id -> onCreated(id, true) }
                                } else {
                                    vm.createInstanceFromPendingPreview(opts) { id -> onCreated(id, true) }
                                }
                            },
                            enabled = canSubmit,
                            shape = RoundedCornerShape(50),
                            modifier = Modifier
                                .weight(1f)
                                .height(44.dp),
                        ) {
                            Icon(
                                imageVector = if (needsDownload) OpenDroidIcons.DownloadCloud else OpenDroidIcons.PowerStart,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (needsDownload) "下载并启动" else "创建并启动",
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        if (!needsDownload) {
                            FilledTonalButton(
                                onClick = {
                                    val opts = buildOptions(autoStart = false)
                                    if (sourceTab == 0) {
                                        vm.createFromBuiltInRom(selectedBuiltInId, opts) { id -> onCreated(id, false) }
                                    } else {
                                        vm.createInstanceFromPendingPreview(opts) { id -> onCreated(id, false) }
                                    }
                                },
                                enabled = canSubmit,
                                shape = RoundedCornerShape(50),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = semantics.tonalSurface,
                                    contentColor = semantics.onTonalSurface,
                                ),
                                contentPadding = PaddingValues(horizontal = 18.dp),
                                modifier = Modifier.height(44.dp),
                            ) {
                                Text("仅创建", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }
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
                tabs = listOf("内置镜像", "本地文件"),
                selectedIndex = sourceTab,
                onSelect = { idx ->
                    sourceTab = idx
                    if (idx == 0) {
                        selectedBuiltInStatus?.let { applyBuiltInSelection(it) }
                    }
                },
            )

            romDownload?.let { dl ->
                val specTitle = BuiltInRomCatalog.findById(dl.romId)?.title ?: "镜像"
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
                            Text("正在下载 $specTitle", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "${(dl.fraction * 100).toInt()}%",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        LinearProgressIndicator(
                            progress = { dl.fraction.coerceIn(0.02f, 1f) },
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
                                "${formatBytes(dl.downloadedBytes)} / ${formatBytes(dl.totalBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (dl.bytesPerSecond > 0L) {
                                Text(
                                    "${formatBytes(dl.bytesPerSecond)}/s",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            if (sourceTab == 0) {
                ExpressiveSectionHeader("选择系统")
                if (initialBuiltIn == null) {
                    Text(
                        "暂无适配本机 ${compat.pageSizeBytes / 1024} KB 页的内置镜像。请从「本地文件」导入兼容的 .vrom。",
                        modifier = Modifier.padding(horizontal = 12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ExpressiveTileGroup {
                    for (entry in builtInRoms) {
                        tile {
                            val selected = entry.spec.id == selectedBuiltInId
                            BuiltInRomTile(
                                icon = builtInRomIcon(entry.spec.id),
                                entry = entry,
                                compatible = compat.pageSizeBytes in entry.spec.pageSizes,
                                selected = selected,
                                onClick = { applyBuiltInSelection(entry) },
                            )
                        }
                    }
                }
            } else {
                ExpressiveSectionHeader("本地镜像")
                ExpressiveTileGroup {
                    tile {
                        ExpressiveActionRow(
                            icon = OpenDroidIcons.LocalFile,
                            title = "从文件管理器选择 .vrom",
                            subtitle = if (selectedLocalPath.isBlank() && vromPreview is VromPreviewState.Valid) {
                                (vromPreview as VromPreviewState.Valid).inspection.fileName
                            } else {
                                "ARM64 · 本机 ${compat.pageSizeBytes / 1024} KB 页"
                            },
                            enabled = compat.isCompatible && !busy,
                            onClick = { pickVrom.launch(arrayOf("*/*")) },
                        )
                    }
                    for (file in localVroms) {
                        tile {
                            val selected = selectedLocalPath == file.absolutePath
                            LocalVromSelectableRow(
                                file = file,
                                selected = selected,
                                onClick = {
                                    selectedLocalPath = file.absolutePath
                                    vm.inspectLocalVrom(file)
                                },
                            )
                        }
                    }
                }

                vromPreview?.let { preview ->
                    CompactLocalPreviewStatus(preview = preview)
                }
            }

            ExpressiveSectionHeader("基本配置")
            ExpressiveTileGroup {
                tile {
                    ExpressiveActionRow(
                        icon = OpenDroidIcons.EditName,
                        title = "名称",
                        trailingText = instanceName.ifBlank { "OpenDroid" },
                        onClick = { showNameDialog = true },
                    )
                }
                tile {
                    ExpressiveActionRow(
                        icon = OpenDroidIcons.DeviceIdentity,
                        title = "机型环境",
                        trailingText = presetLabel,
                        onClick = { showPresetDialog = true },
                    )
                }
                tile {
                    ExpressiveActionRow(
                        icon = OpenDroidIcons.DisplaySpec,
                        title = "分辨率与内存",
                        trailingText = "${resolution.label} · ${ramMb / 1024} GB",
                        onClick = { showSpecDialog = true },
                    )
                }
            }

            ExpressiveSectionHeader("初始功能")
            ExpressiveTileGroup {
                tile {
                    ExpressiveToggleRow(
                        icon = OpenDroidIcons.RootHash,
                        title = "Root (su)",
                        subtitle = "仅限本虚拟机",
                        checked = rootEnabled,
                        onCheckedChange = { rootEnabled = it },
                    )
                }
                tile {
                    val gmsSub = when {
                        selectedApi == null -> "请先选择兼容的系统镜像"
                        !gmsAvailable -> "暂无匹配 API $selectedApi 的扩展包"
                        selectedHasBuiltInGms -> "镜像已内置 · Play 商店与服务"
                        gmsEnabled && hasCachedGapps -> "已就绪 · 启动时自动注入"
                        gmsEnabled && coreGapps != null -> "将自动获取 Play 核心包（${formatBytes(coreGapps.expectedBytes)}）"
                        else -> "Play 商店与服务"
                    }
                    ExpressiveToggleRow(
                        icon = OpenDroidIcons.GooglePlay,
                        title = "Google 服务",
                        subtitle = gmsSub,
                        checked = gmsEnabled && gmsAvailable,
                        enabled = gmsAvailable,
                        onCheckedChange = { gmsEnabled = it },
                    )
                }
                tile {
                    ExpressiveToggleRow(
                        icon = OpenDroidIcons.ScreenOffKeepAlive,
                        title = "熄屏运行",
                        subtitle = "后台挂机 · 增加耗电",
                        checked = screenOffEnabled,
                        onCheckedChange = { screenOffEnabled = it },
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

private fun pageLabel(sizes: List<Int>) = sizes.sorted().joinToString("·") { "${it / 1024}K" }

private fun builtInRomIcon(romId: String): ImageVector = when (romId) {
    BuiltInRomCatalog.ID_COLOROS_13 -> OpenDroidIcons.ColorOsEmblem
    BuiltInRomCatalog.ID_ANDROID13_GAPPS -> OpenDroidIcons.GooglePlay
    else -> OpenDroidIcons.RomDisc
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
private fun LocalVromSelectableRow(
    file: File,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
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
                text = file.name,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = formatBytes(file.length()),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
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
    when (preview) {
        is VromPreviewState.Inspecting -> {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.2.dp)
                    Text(
                        "校验 ${preview.displayLabel}…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        is VromPreviewState.Valid -> {
            val ins = preview.inspection
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = semantics.runningContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = OpenDroidIcons.DeviceCertify,
                        contentDescription = null,
                        tint = semantics.running,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        "校验通过 · Android ${ins.manifest.androidVersion} · ${pageLabel(ins.manifest.pageSizes)} · ${formatBytes(ins.fileSizeBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = semantics.running,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }

        is VromPreviewState.Invalid -> {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = semantics.dangerContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = preview.reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = semantics.danger,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
    }
}
