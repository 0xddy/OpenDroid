package io.opendroid.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.BuildConfig
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.app.ui.theme.OpenDroidSemantics
import io.opendroid.app.ui.theme.ThemeMode

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AboutScreen(
    vm: OpenDroidViewModel,
) {
    val compat by vm.compatibility.collectAsStateWithLifecycle()
    val themeMode by vm.themeMode.collectAsStateWithLifecycle()
    val sanitizedReport by vm.sanitizedReportText.collectAsStateWithLifecycle()
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()
    val semantics = OpenDroidSemantics.current

    var showThemeDialog by remember { mutableStateOf(false) }
    var showReportPreview by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        vm.loadSanitizedReport(null)
    }

    val exportReport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) vm.exportSanitizedReport(uri)
    }

    if (showThemeDialog) {
        AlertDialog(
            onDismissRequest = { showThemeDialog = false },
            shape = RoundedCornerShape(28.dp),
            icon = {
                Icon(OpenDroidIcons.AppearanceTheme, contentDescription = null, modifier = Modifier.size(24.dp))
            },
            title = { Text("外观") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (mode in ThemeMode.entries) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = themeMode == mode,
                                onClick = {
                                    vm.setThemeMode(mode)
                                    showThemeDialog = false
                                },
                            )
                            TextButton(
                                onClick = {
                                    vm.setThemeMode(mode)
                                    showThemeDialog = false
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    mode.label,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showThemeDialog = false }) { Text("关闭") }
            },
        )
    }

    if (showReportPreview) {
        AlertDialog(
            onDismissRequest = { showReportPreview = false },
            shape = RoundedCornerShape(28.dp),
            title = { Text("脱敏诊断报告") },
            text = {
                Text(
                    text = sanitizedReport.ifBlank { "暂无内容" },
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .height(340.dp)
                        .verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showReportPreview = false
                        if (vm.snapshotSanitizedReportForExport()) {
                            exportReport.launch("opendroid-report-${vm.capabilities.engineCommitShort}.txt")
                        }
                    },
                ) { Text("导出") }
            },
            dismissButton = {
                TextButton(onClick = { showReportPreview = false }) { Text("关闭") }
            },
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = { Text("关于", style = MaterialTheme.typography.headlineSmall) },
                actions = {
                    IconButton(onClick = {
                        vm.refreshEnvironment()
                        vm.loadSanitizedReport(null)
                    }) {
                        Icon(
                            imageVector = OpenDroidIcons.ScanRefresh,
                            contentDescription = "刷新",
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

            ExpressiveSectionHeader("外观")
            ExpressiveTileGroup {
                tile {
                    ExpressiveActionRow(
                        icon = OpenDroidIcons.AppearanceTheme,
                        title = "深浅模式",
                        trailingText = themeMode.label,
                        onClick = { showThemeDialog = true },
                    )
                }
            }

            ExpressiveSectionHeader("宿主环境")
            ExpressiveTileGroup {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    tile {
                        ExpressiveActionRow(
                            icon = OpenDroidIcons.DeviceCertify,
                            title = "无线调试准备宿主",
                            trailingText = "本机配对",
                            onClick = vm.wireless::show,
                        )
                    }
                }
                tile {
                    ExpressiveKeyValueRow("设备", "${compat.deviceModel} · Android ${compat.androidRelease}")
                }
                tile {
                    ExpressiveKeyValueRow("架构", "${compat.supportedAbis.firstOrNull() ?: "-"} · ${compat.pageSizeBytes / 1024} KB 页")
                }
                tile {
                    ExpressiveKeyValueRow("可用空间", formatBytes(compat.freeStorageBytes))
                }
                tile {
                    val ready = compat.missingBinaries.isEmpty() && compat.nativeLoaded
                    ExpressiveKeyValueRow(
                        label = "运行组件",
                        value = if (ready) "10 / 10 就绪" else "缺失 ${compat.missingBinaries.size} 项",
                        valueColor = if (ready) semantics.running else semantics.danger,
                    )
                }
            }

            ExpressiveSectionHeader("版本")
            ExpressiveTileGroup {
                tile {
                    ExpressiveKeyValueRow("OpenDroid", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", monospace = true)
                }
                tile {
                    ExpressiveKeyValueRow("引擎", "${vm.capabilities.engineName} · ${vm.capabilities.engineCommitShort}", monospace = true)
                }
                tile {
                    ExpressiveKeyValueRow("开源协议", "GNU GPL v3.0")
                }
            }

            ExpressiveSectionHeader("诊断")
            ExpressiveTileGroup {
                tile {
                    ExpressiveActionRow(
                        icon = OpenDroidIcons.DiagnosticDoc,
                        title = "预览并导出脱敏报告",
                        onClick = {
                            vm.loadSanitizedReport(null)
                            showReportPreview = true
                        },
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}
