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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.OpenDroidSemantics
import io.opendroid.image.BuiltInRomCatalog

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ResourcesScreen(
    vm: OpenDroidViewModel,
    onOpenCreateWithVrom: (vromPath: String?) -> Unit,
) {
    val compat by vm.compatibility.collectAsStateWithLifecycle()
    val localVroms by vm.localVroms.collectAsStateWithLifecycle()
    val localGapps by vm.localGapps.collectAsStateWithLifecycle()
    val localApks by vm.localApks.collectAsStateWithLifecycle()
    val builtInGapps by vm.builtInGapps.collectAsStateWithLifecycle()
    val builtInApps by vm.builtInApps.collectAsStateWithLifecycle()
    val romDownload by vm.romDownload.collectAsStateWithLifecycle()
    val isImportingAddon by vm.isImportingAddon.collectAsStateWithLifecycle()
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()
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
                if (localVroms.isEmpty()) {
                    tile {
                        ExpressiveActionRow(
                            icon = OpenDroidIcons.RomDisc,
                            title = "下载或导入系统镜像",
                            subtitle = "ColorOS 13 · Android 13",
                            enabled = compat.isCompatible,
                            onClick = { onOpenCreateWithVrom(null) },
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
                                    onClick = { onOpenCreateWithVrom(file.absolutePath) },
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

            // Section 2: Built-in + Local Google Services / GApps packages
            val activeAddonDl = romDownload?.takeIf {
                it.romId == BuiltInRomCatalog.ID_GAPPS_CORE ||
                    it.romId == BuiltInRomCatalog.ID_GAPPS_FULL ||
                    it.romId == BuiltInRomCatalog.ID_APP_AURORA_STORE
            }
            if (activeAddonDl != null) {
                val dlTitle = BuiltInRomCatalog.findById(activeAddonDl.romId)?.title ?: "扩展包"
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
                            Text("下载 $dlTitle", style = MaterialTheme.typography.titleSmall)
                            TextButton(onClick = { vm.cancelRomDownload() }) {
                                Text("取消", color = semantics.danger)
                            }
                        }
                        LinearProgressIndicator(
                            progress = { activeAddonDl.fraction.coerceIn(0.02f, 1f) },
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
                                "${formatBytes(activeAddonDl.downloadedBytes)} / ${formatBytes(activeAddonDl.totalBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (activeAddonDl.bytesPerSecond > 0L) {
                                Text(
                                    "${formatBytes(activeAddonDl.bytesPerSecond)}/s",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            ExpressiveSectionHeader(
                title = "Google 扩展包",
                actionLabel = if (isImportingAddon) "导入中" else "导入本地",
                actionIcon = OpenDroidIcons.Plus,
                actionEnabled = !isImportingAddon && activeAddonDl == null,
                onAction = { pickGapps.launch(arrayOf("application/zip", "*/*")) },
            )
            val builtInGappsNames = builtInGapps.map { it.spec.fileName }.toSet()
            val customLocalGapps = localGapps.filter { it.file.name !in builtInGappsNames }
            ExpressiveTileGroup {
                for (entry in builtInGapps) {
                    tile {
                        val readyLocal = entry.isReadyLocally
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Icon(
                                imageVector = if (entry.spec.id == BuiltInRomCatalog.ID_GAPPS_CORE) OpenDroidIcons.GooglePlay else OpenDroidIcons.PackageZip,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    entry.spec.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${formatBytes(entry.spec.expectedBytes)} · ${entry.spec.subtitle}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (readyLocal) {
                                Text(
                                    text = "已就绪",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = semantics.running,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            } else {
                                FilledTonalButton(
                                    onClick = { vm.downloadBuiltInGapps(entry.spec.id) },
                                    enabled = !isImportingAddon && activeAddonDl == null,
                                    shape = RoundedCornerShape(50),
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = semantics.tonalSurface,
                                        contentColor = semantics.onTonalSurface,
                                    ),
                                    contentPadding = PaddingValues(horizontal = 14.dp),
                                    modifier = Modifier.height(32.dp),
                                ) {
                                    Text("下载", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }
                for (entry in customLocalGapps) {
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

            // Section 3: Built-in Market + Local Preset APKs
            ExpressiveSectionHeader(
                title = "预装应用",
                actionLabel = "添加",
                actionIcon = OpenDroidIcons.Plus,
                actionEnabled = !isImportingAddon && activeAddonDl == null,
                onAction = { pickPresetApk.launch(arrayOf("application/vnd.android.package-archive", "*/*")) },
            )
            val builtInAppNames = builtInApps.map { it.spec.fileName }.toSet()
            val extraLocalApks = localApks.filter { it.name !in builtInAppNames }
            ExpressiveTileGroup {
                for (entry in builtInApps) {
                    tile {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Icon(
                                imageVector = OpenDroidIcons.GooglePlay,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    entry.spec.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${formatBytes(entry.spec.expectedBytes)} · ${entry.spec.subtitle}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (entry.isReadyLocally) {
                                ExpressivePillTag("可预装")
                            } else {
                                FilledTonalButton(
                                    onClick = { vm.downloadBuiltInPresetApp(entry.spec.id) },
                                    enabled = !isImportingAddon && activeAddonDl == null,
                                    shape = RoundedCornerShape(50),
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = semantics.tonalSurface,
                                        contentColor = semantics.onTonalSurface,
                                    ),
                                    contentPadding = PaddingValues(horizontal = 14.dp),
                                    modifier = Modifier.height(32.dp),
                                ) {
                                    Text("下载", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }
                for (apk in extraLocalApks) {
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

            Spacer(Modifier.height(12.dp))
        }
    }
}
