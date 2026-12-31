package io.opendroid.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.OpenDroidSemantics

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ResourcesScreen(
    vm: OpenDroidViewModel,
    onCreatedInstance: (instanceId: String, autoStart: Boolean) -> Unit,
) {
    val compat by vm.compatibility.collectAsStateWithLifecycle()
    val localVroms by vm.localVroms.collectAsStateWithLifecycle()
    val localGapps by vm.localGapps.collectAsStateWithLifecycle()
    val localApks by vm.localApks.collectAsStateWithLifecycle()
    val vromPreview by vm.vromPreview.collectAsStateWithLifecycle()
    val isImportingAddon by vm.isImportingAddon.collectAsStateWithLifecycle()
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()
    val semantics = OpenDroidSemantics.current

    val pickVrom = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.inspectDocumentUri(uri)
    }
    val pickGapps = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importGappsZipFromUri(uri)
    }
    val pickPresetApk = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importPresetApkToLibrary(uri)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = { Text("资源", style = MaterialTheme.typography.headlineSmall) },
                actions = {
                    IconButton(onClick = { vm.refreshEnvironment() }) {
                        Icon(
                            imageVector = OpenDroidIcons.ScanRefresh,
                            contentDescription = "重新扫描",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                },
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

            vromPreview?.let { preview ->
                VromPreviewCard(
                    preview = preview,
                    onConfirmCreate = { autoStart ->
                        vm.confirmPendingVromImport(autoStart = autoStart) { newId ->
                            onCreatedInstance(newId, autoStart)
                        }
                    },
                    onReselect = {
                        vm.cancelVromPreview()
                        pickVrom.launch(arrayOf("*/*"))
                    },
                    onDismiss = { vm.cancelVromPreview() },
                )
            }

            // Section 1: System ROMs (.vrom)
            ExpressiveSectionHeader(
                title = "系统镜像",
                actionLabel = "导入",
                actionIcon = OpenDroidIcons.Plus,
                actionEnabled = compat.isCompatible,
                onAction = { pickVrom.launch(arrayOf("*/*")) },
            )
            ExpressiveTileGroup {
                if (localVroms.isEmpty()) {
                    tile {
                        ExpressiveActionRow(
                            icon = OpenDroidIcons.RomDisc,
                            title = "导入 .vrom 镜像",
                            subtitle = "Android 13 ARM64",
                            enabled = compat.isCompatible,
                            onClick = { pickVrom.launch(arrayOf("*/*")) },
                        )
                    }
                } else {
                    for (file in localVroms) {
                        tile {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 18.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                Icon(
                                    imageVector = OpenDroidIcons.RomDisc,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(22.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        file.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        formatBytes(file.length()),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                FilledTonalButton(
                                    onClick = { vm.inspectLocalVrom(file) },
                                    enabled = compat.isCompatible,
                                    shape = RoundedCornerShape(50),
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = semantics.tonalSurface,
                                        contentColor = semantics.onTonalSurface,
                                    ),
                                    contentPadding = PaddingValues(horizontal = 14.dp),
                                    modifier = Modifier.height(32.dp),
                                ) {
                                    Text("创建", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }
            }

            // Section 2: Google Services / GApps ZIP
            ExpressiveSectionHeader(
                title = "Google 扩展包",
                actionLabel = if (isImportingAddon) "导入中" else "导入",
                actionIcon = OpenDroidIcons.Plus,
                actionEnabled = !isImportingAddon,
                onAction = { pickGapps.launch(arrayOf("application/zip", "*/*")) },
            )
            ExpressiveTileGroup {
                if (localGapps.isEmpty()) {
                    tile {
                        ExpressiveActionRow(
                            icon = OpenDroidIcons.PackageZip,
                            title = "导入 GApps 扩展包",
                            subtitle = "MindTheGapps Android 13 .zip",
                            enabled = !isImportingAddon,
                            onClick = { pickGapps.launch(arrayOf("application/zip", "*/*")) },
                        )
                    }
                } else {
                    for (entry in localGapps) {
                        tile {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 18.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                Icon(
                                    imageVector = OpenDroidIcons.PackageZip,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(22.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        entry.file.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (entry.summary.valid) {
                                        val tags = buildList {
                                            if (entry.summary.hasPlayStore) add("Play 商店")
                                            if (entry.summary.hasPlayServices) add("Play 服务")
                                        }.joinToString(" · ").ifBlank { "${entry.summary.apkCount} APK" }
                                        Text(
                                            "${formatBytes(entry.file.length())} · $tags",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    } else {
                                        Text(
                                            entry.summary.reason,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = semantics.danger,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Text(
                                    text = if (entry.summary.valid) "可用" else "无效",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (entry.summary.valid) semantics.running else semantics.danger,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }

            // Section 3: Preset APKs
            ExpressiveSectionHeader(
                title = "预装应用",
                actionLabel = "添加",
                actionIcon = OpenDroidIcons.Plus,
                actionEnabled = !isImportingAddon,
                onAction = { pickPresetApk.launch(arrayOf("application/vnd.android.package-archive", "*/*")) },
            )
            ExpressiveTileGroup {
                if (localApks.isEmpty()) {
                    tile {
                        ExpressiveActionRow(
                            icon = OpenDroidIcons.AutoInstallApps,
                            title = "添加预装 APK",
                            subtitle = "开机自动安装",
                            enabled = !isImportingAddon,
                            onClick = { pickPresetApk.launch(arrayOf("application/vnd.android.package-archive", "*/*")) },
                        )
                    }
                } else {
                    for (apk in localApks) {
                        tile {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 18.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                Icon(
                                    imageVector = OpenDroidIcons.InstallApk,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(22.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        apk.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        formatBytes(apk.length()),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                ExpressivePillTag("可预装")
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}
