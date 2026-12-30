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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.VromPreviewState
import io.opendroid.instance.InstanceState
import io.opendroid.instance.InstanceStatus
import io.opendroid.runtime.HostCompatibilityReport

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeScreen(
    vm: OpenDroidViewModel,
    onOpenDetail: (String) -> Unit,
    onOpenDisplay: (String) -> Unit,
    onOpenAbout: () -> Unit,
) {
    val compat by vm.compatibility.collectAsStateWithLifecycle()
    val instances by vm.instances.collectAsStateWithLifecycle()
    val localVroms by vm.localVroms.collectAsStateWithLifecycle()
    val vromPreview by vm.vromPreview.collectAsStateWithLifecycle()
    val banner by vm.bannerMessage.collectAsStateWithLifecycle()

    val pickVrom = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            vm.inspectDocumentUri(uri)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("OpenDroid · 开发预览版") },
                actions = {
                    IconButton(onClick = { vm.refreshEnvironment() }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "刷新")
                    }
                    IconButton(onClick = onOpenAbout) {
                        Icon(Icons.Filled.Info, contentDescription = "关于与诊断")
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
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!banner.isNullOrBlank()) {
                BannerMessageCard(banner.orEmpty(), onDismiss = { vm.clearBanner() })
            }

            CompatibilityCard(compat = compat, engineCommitShort = vm.capabilities.engineCommitShort)

            vromPreview?.let { preview ->
                VromPreviewCard(
                    preview = preview,
                    onConfirmCreate = { autoStart ->
                        vm.confirmPendingVromImport(autoStart = autoStart) { newId ->
                            if (autoStart) onOpenDisplay(newId) else onOpenDetail(newId)
                        }
                    },
                    onReselect = {
                        vm.cancelVromPreview()
                        pickVrom.launch(arrayOf("*/*"))
                    },
                    onDismiss = { vm.cancelVromPreview() },
                )
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("导入 Android 13 镜像（.vrom）", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "支持离线导入 64 位 Waydroid LineageOS 20（VANILLA）镜像。导入前会校验版本、架构与空间需求；停机后将保留全部应用与数据。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        onClick = { pickVrom.launch(arrayOf("*/*")) },
                        enabled = compat.isCompatible,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("从文件选择器选择 .vrom 镜像")
                    }
                    if (localVroms.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text("已发现本地镜像：", style = MaterialTheme.typography.labelLarge)
                        for (file in localVroms) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(file.name, fontWeight = FontWeight.Medium)
                                    Text(
                                        "${formatBytes(file.length())} · ${file.parentFile?.name.orEmpty()}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                OutlinedButton(
                                    onClick = { vm.inspectLocalVrom(file) },
                                    enabled = compat.isCompatible,
                                ) {
                                    Text("校验预览")
                                }
                            }
                        }
                    }
                }
            }

            Text("容器实例（${instances.size}）", style = MaterialTheme.typography.titleMedium)
            if (instances.isEmpty()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "暂无实例。请先选择本地 .vrom 镜像并确认校验信息以创建 Android 13 容器。",
                        modifier = Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            } else {
                for (inst in instances) {
                    InstanceSummaryCard(
                        state = inst,
                        onStart = {
                            vm.startInstance(inst.instanceId)
                            onOpenDisplay(inst.instanceId)
                        },
                        onEnterDisplay = { onOpenDisplay(inst.instanceId) },
                        onStop = { vm.stopInstance(inst.instanceId) },
                        onDetail = { onOpenDetail(inst.instanceId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun VromPreviewCard(
    preview: VromPreviewState,
    onConfirmCreate: (autoStart: Boolean) -> Unit,
    onReselect: () -> Unit,
    onDismiss: () -> Unit,
) {
    when (preview) {
        is VromPreviewState.Inspecting -> {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        Text("正在校验镜像并计算 SHA-256…", fontWeight = FontWeight.Bold)
                        Text(preview.displayLabel, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        is VromPreviewState.Valid -> {
            val ins = preview.inspection
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("镜像清单与兼容性检查通过（R01 预览）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("说明：解包创建阶段将对 system.img / vendor.img 逐文件校验 SHA-256。", style = MaterialTheme.typography.bodySmall)
                    Text("镜像名称：${ins.manifest.displayName}")
                    Text("容器系统：Android ${ins.manifest.androidVersion} (API ${ins.manifest.apiLevel}) · 类型：${ins.manifest.kind}")
                    Text("支持架构：${ins.manifest.supportedAbis.joinToString()}")
                    Text("来源：${preview.sourceLabel}")
                    Text("镜像体积：${formatBytes(ins.fileSizeBytes)} · 预计展开：${formatBytes(ins.estimatedUnpackBytes)}")
                    Text("所需可用空间：至少 ${formatBytes(ins.requiredFreeBytes)}")
                    Text("镜像 SHA-256：${ins.archiveSha256.take(24)}…", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onConfirmCreate(true) }) { Text("创建并启动") }
                        OutlinedButton(onClick = { onConfirmCreate(false) }) { Text("仅创建实例") }
                        TextButton(onClick = onDismiss) { Text("取消") }
                    }
                }
            }
        }

        is VromPreviewState.Invalid -> {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("镜像校验未通过（原始文件已保留）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("文件：${preview.displayLabel}", style = MaterialTheme.typography.bodySmall)
                    Text(preview.reason, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onReselect) { Text("重新选择镜像") }
                        TextButton(onClick = onDismiss) { Text("关闭") }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompatibilityCard(compat: HostCompatibilityReport, engineCommitShort: String) {
    val containerColor = if (compat.isCompatible) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.errorContainer
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                if (compat.isCompatible) "设备兼容性检查通过" else "设备兼容性受限",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text("机型：${compat.deviceModel} · Android ${compat.androidRelease} (API ${compat.apiLevel})")
            Text("架构：${compat.supportedAbis.joinToString()} · 内存页：${compat.pageSizeBytes / 1024} KB")
            Text("可用存储：${formatBytes(compat.freeStorageBytes)} · 引擎：Wayondroid ($engineCommitShort)")
            if (compat.pageSizeBytes != 4096) {
                Text("当前镜像仅支持 4 KB 内存页，请更换兼容镜像。", color = MaterialTheme.colorScheme.error)
            }
            if (compat.missingBinaries.isNotEmpty()) {
                Text("缺少原生引擎组件：${compat.missingBinaries.joinToString()}", color = MaterialTheme.colorScheme.error)
            }
            if (!compat.nativeLoaded) {
                Text("libvine_runtime.so 未成功加载。", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun InstanceSummaryCard(
    state: InstanceState,
    onStart: () -> Unit,
    onEnterDisplay: () -> Unit,
    onStop: () -> Unit,
    onDetail: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(state.metadata?.name ?: state.instanceId, style = MaterialTheme.typography.titleMedium)
                Text(statusLabel(state.status), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            }
            Text(
                "渲染方式：软件渲染 · 硬件共享：${shareSummary(state.hardwareShares)} · Root：${if (state.containerRootEnabled) "开" else "关"}",
                style = MaterialTheme.typography.bodySmall,
            )
            if (state.stageMessage.isNotBlank()) {
                Text(state.stageMessage, style = MaterialTheme.typography.bodySmall)
            }
            if (state.status == InstanceStatus.UNPACKING || state.status == InstanceStatus.BOOTING) {
                LinearProgressIndicator(progress = { state.progress.coerceIn(0.05f, 1f) }, modifier = Modifier.fillMaxWidth())
            }
            if (!state.errorMessage.isNullOrBlank()) {
                Text(state.errorMessage.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.isActive) {
                    Button(onClick = onEnterDisplay) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("进入画面")
                    }
                    OutlinedButton(onClick = onStop) { Text("停止") }
                } else if (state.status == InstanceStatus.STOPPING) {
                    OutlinedButton(onClick = onStop) { Text("重试停止") }
                } else {
                    Button(
                        onClick = onStart,
                        enabled = state.status != InstanceStatus.VALIDATING && state.status != InstanceStatus.UNPACKING,
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("启动容器")
                    }
                }
                OutlinedButton(onClick = onDetail) { Text("实例详情") }
            }
        }
    }
}
