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
import androidx.compose.ui.graphics.vector.ImageVector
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
    onOpenCreateWithVrom: (vromPath: String?) -> Unit,
) {
    val compat by vm.compatibility.collectAsStateWithLifecycle()
    val localVromEntries by vm.localVromEntries.collectAsStateWithLifecycle()
    val localGapps by vm.localGapps.collectAsStateWithLifecycle()
    val localApks by vm.localApks.collectAsStateWithLifecycle()
    val isImportingAddon by vm.isImportingAddon.collectAsStateWithLifecycle()
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()
    val bundled = vm.bundledAddons
    val semantics = OpenDroidSemantics.current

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

            // Section 1: System ROMs (.vrom)
            ExpressiveSectionHeader(
                title = "系统镜像",
                actionLabel = "新建",
                actionIcon = OpenDroidIcons.Plus,
                actionEnabled = compat.isCompatible,
                onAction = { onOpenCreateWithVrom(null) },
            )
            ExpressiveTileGroup {
                for (rom in bundled.roms) {
                    tile {
                        val compatible = rom.supportsPageSize(compat.pageSizeBytes)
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
                                    rom.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "Android ${rom.androidVersion} 纯净版 · ${rom.sizeBytes.formatBytes()}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            FilledTonalButton(
                                onClick = { onOpenCreateWithVrom(rom.assetUri) },
                                enabled = compat.isCompatible && compatible,
                                shape = RoundedCornerShape(50),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = semantics.tonalSurface,
                                    contentColor = semantics.onTonalSurface,
                                ),
                                contentPadding = PaddingValues(horizontal = 14.dp),
                                modifier = Modifier.height(32.dp),
                            ) {
                                Text(
                                    if (compatible) "创建" else "不兼容",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
                for (entry in localVromEntries) {
                    tile {
                        val verTag = entry.androidVersion?.let { "Android $it" } ?: "未知版本"
                        val compatible = entry.supportsPageSize(compat.pageSizeBytes)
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
                                    entry.file.nameWithoutExtension,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "$verTag · ${entry.file.length().formatBytes()}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            FilledTonalButton(
                                onClick = { onOpenCreateWithVrom(entry.file.absolutePath) },
                                enabled = compat.isCompatible && compatible,
                                shape = RoundedCornerShape(50),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = semantics.tonalSurface,
                                    contentColor = semantics.onTonalSurface,
                                ),
                                contentPadding = PaddingValues(horizontal = 14.dp),
                                modifier = Modifier.height(32.dp),
                            ) {
                                Text(
                                    if (compatible) "创建" else "不兼容",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
                if (bundled.roms.isEmpty() && localVromEntries.isEmpty()) {
                    tile {
                        ExpressiveActionRow(
                            icon = OpenDroidIcons.RomDisc,
                            title = "导入本地系统镜像",
                            subtitle = "ARM64 · Android 13–17",
                            enabled = compat.isCompatible,
                            onClick = { onOpenCreateWithVrom(null) },
                        )
                    }
                }
            }

            // Section 2: System Components
            ExpressiveSectionHeader("可选预载服务")
            ExpressiveTileGroup {
                tile {
                    BundledOfflineRow(
                        icon = OpenDroidIcons.RootHash,
                        title = "Root (su)",
                        subtitle = "按应用授权 · 仅限虚拟机内",
                    )
                }
                if (bundled.lsposedBundled) {
                    tile {
                        BundledOfflineRow(
                            icon = OpenDroidIcons.LSPosedHook,
                            title = "LSPosed (${bundled.lsposedVersion})",
                            subtitle = "Xposed 框架 · Android 13–17",
                        )
                    }
                }
                for (gapps in bundled.gappsByApi.values.sortedByDescending { it.apiLevel }) {
                    tile {
                        BundledOfflineRow(
                            icon = OpenDroidIcons.GooglePlay,
                            title = gapps.title,
                            subtitle = "Play 商店、Play 服务和服务框架"
                        )
                    }
                }
                if (bundled.auroraStoreBundled) {
                    tile {
                        BundledOfflineRow(
                            icon = OpenDroidIcons.InstallApk,
                            title = "Aurora Store (v${bundled.auroraStoreVersion})",
                            subtitle = "免登录开源应用市场",
                        )
                    }
                }
            }

            // Section 3: Optional Local Custom GApps ZIPs
            ExpressiveSectionHeader(
                title = "自定义 GApps 包",
                actionLabel = if (isImportingAddon) "导入中" else "导入本地",
                actionIcon = OpenDroidIcons.Plus,
                actionEnabled = !isImportingAddon,
                onAction = { pickGapps.launch(arrayOf("application/zip", "*/*")) },
            )
            ExpressiveTileGroup {
                if (localGapps.isEmpty()) {
                    tile {
                        ExpressiveActionRow(
                            icon = OpenDroidIcons.PackageZip,
                            title = "导入自定义 GApps ZIP",
                            subtitle = "用于没有内置 Google 服务包的系统版本",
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
                                        val ver = entry.summary.apiLevel?.let { "Android ${it - 20}" } ?: "ARM64"
                                        Text(
                                            "$ver · ${entry.file.length().formatBytes()} · ${entry.summary.apkCount} APK",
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

            // Section 4: Local Preset APKs
            ExpressiveSectionHeader(
                title = "本地预装应用",
                actionLabel = "添加",
                actionIcon = OpenDroidIcons.Plus,
                actionEnabled = !isImportingAddon,
                onAction = { pickPresetApk.launch(arrayOf("application/vnd.android.package-archive", "*/*")) },
            )
            ExpressiveTileGroup {
                if (localApks.isEmpty()) {
                    tile {
                        ExpressiveActionRow(
                            icon = OpenDroidIcons.InstallApk,
                            title = "添加本地 APK 到预装库",
                            subtitle = "开机后可自动静默安装进虚拟机",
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
                                        apk.length().formatBytes(),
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

@Composable
private fun BundledOfflineRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
) {
    val semantics = OpenDroidSemantics.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = "已就绪",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = semantics.running,
            maxLines = 1,
            softWrap = false,
        )
    }
}
