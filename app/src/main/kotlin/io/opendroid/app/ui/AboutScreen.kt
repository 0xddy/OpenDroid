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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.BuildConfig
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.ui.theme.OpenDroidColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AboutScreen(
    vm: OpenDroidViewModel,
) {
    val compat by vm.compatibility.collectAsStateWithLifecycle()
    val sanitizedReport by vm.sanitizedReportText.collectAsStateWithLifecycle()
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        vm.loadSanitizedReport(null)
    }

    val exportReport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) vm.exportSanitizedReport(uri)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = {
                    Column {
                        Text("系统与关于", style = MaterialTheme.typography.titleLarge)
                        Text(
                            "宿主兼容体检、引擎基线与脱敏诊断",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = {
                        vm.refreshEnvironment()
                        vm.loadSanitizedReport(null)
                    }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "刷新体检")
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
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!banner.isNullOrBlank()) {
                BannerMessageCard(banner.orEmpty(), onDismiss = { vm.clearBanner() })
            }

            SettingsSectionHeader("宿主硬件兼容体检")
            SettingsGroupCard {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        if (compat.isCompatible) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                        contentDescription = null,
                        tint = if (compat.isCompatible) OpenDroidColors.Emerald else OpenDroidColors.Crimson,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (compat.isCompatible) "全部必要条件检查通过" else "存在兼容性限制",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            "${compat.deviceModel} · Android ${compat.androidRelease} (API ${compat.apiLevel})",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                SettingsGroupDivider()
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("CPU 架构：${compat.supportedAbis.joinToString()}", style = MaterialTheme.typography.bodySmall)
                    Text("内核内存页：${compat.pageSizeBytes / 1024} KB", style = MaterialTheme.typography.bodySmall)
                    Text("可用存储空间：${formatBytes(compat.freeStorageBytes)}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "原生引擎组件：${if (compat.missingBinaries.isEmpty() && compat.nativeLoaded) "全部就绪 (10/10)" else "缺失 ${compat.missingBinaries.joinToString()}"}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            SettingsSectionHeader("版本与引擎基线")
            SettingsGroupCard {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Filled.Memory, contentDescription = null, tint = OpenDroidColors.Indigo)
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("OpenDroid ${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})", style = MaterialTheme.typography.titleSmall)
                        Text("引擎：${vm.capabilities.engineName} ${vm.capabilities.engineVersion}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("锁定提交：${vm.capabilities.engineCommitShort} (${vm.capabilities.engineCommit.take(12)}…)", style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                        Text("适配层版本：${vm.capabilities.adapterVersion} · 开源协议：GNU GPL v3.0", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            SettingsSectionHeader("脱敏诊断报告（R10）")
            SettingsGroupCard {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("白名单脱敏预览", style = MaterialTheme.typography.titleSmall)
                        Button(
                            onClick = {
                                if (vm.snapshotSanitizedReportForExport()) {
                                    exportReport.launch("opendroid-report-${vm.capabilities.engineCommitShort}.txt")
                                }
                            },
                        ) { Text("确认导出") }
                    }
                    Text(
                        "仅导出白名单字段，用户确认保存位置后才写入本地文件，绝不自动上传。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        sanitizedReport.ifBlank { "暂无诊断内容" },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}
