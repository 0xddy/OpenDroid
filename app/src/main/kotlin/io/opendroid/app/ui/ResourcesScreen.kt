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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shop
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.opendroid.app.OpenDroidViewModel
import io.opendroid.app.ui.theme.OpenDroidColors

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
                title = {
                    Column {
                        Text("镜像与扩展库", style = MaterialTheme.typography.titleLarge)
                        Text(
                            "管理 .vrom 镜像、Google 服务包与预装 APK",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { vm.refreshEnvironment() }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "重新扫描")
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

            // Section 1: System ROM images (.vrom)
            SettingsSectionHeader("系统镜像库（.vrom）")
            SettingsGroupCard {
                SettingsActionRow(
                    icon = Icons.Filled.Add,
                    iconTint = OpenDroidColors.Indigo,
                    iconBg = OpenDroidColors.IndigoBg,
                    title = "导入本地 .vrom 镜像",
                    subtitle = "支持 Waydroid Android 13（VANILLA / GAPPS）或 repacked 国产/第三方镜像",
                    enabled = compat.isCompatible,
                    onClick = { pickVrom.launch(arrayOf("*/*")) },
                )
                for (file in localVroms) {
                    SettingsGroupDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(file.name, style = MaterialTheme.typography.titleSmall)
                            Text(
                                "${formatBytes(file.length())} · 目录 ${file.parentFile?.name.orEmpty()}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        OutlinedButton(
                            onClick = { vm.inspectLocalVrom(file) },
                            enabled = compat.isCompatible,
                        ) { Text("预览创建") }
                    }
                }
            }

            // Section 2: Google Services / MindTheGapps ZIP add-ons
            SettingsSectionHeader("Google 服务扩展包（Play 商店 & Play 服务）")
            SettingsGroupCard {
                SettingsActionRow(
                    icon = Icons.Filled.Shop,
                    iconTint = OpenDroidColors.Emerald,
                    iconBg = OpenDroidColors.EmeraldBg,
                    title = if (isImportingAddon) "正在校验并导入…" else "导入 MindTheGapps / GApps ZIP",
                    subtitle = "选择 Android 13 arm64 GApps 压缩包；启用后启动前自动特权注入到 /system/product/priv-app，无需重做镜像",
                    enabled = !isImportingAddon,
                    onClick = { pickGapps.launch(arrayOf("application/zip", "*/*")) },
                )
                if (localGapps.isEmpty()) {
                    SettingsGroupDivider()
                    Text(
                        "尚未导入 GApps 扩展包。若你的 .vrom 镜像本身是 GAPPS 版，则无需额外导入，直接在实例「管理 → 系统」开启 Google 服务即可。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                } else {
                    for (entry in localGapps) {
                        SettingsGroupDivider()
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(entry.file.name, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                                StatusPill(
                                    text = if (entry.summary.valid) "可用" else "格式不符",
                                    dotColor = if (entry.summary.valid) OpenDroidColors.Emerald else OpenDroidColors.Crimson,
                                    containerColor = if (entry.summary.valid) OpenDroidColors.EmeraldBg else OpenDroidColors.CrimsonBg,
                                )
                            }
                            if (entry.summary.valid) {
                                val tags = buildList {
                                    if (entry.summary.hasPlayStore) add("Play 商店")
                                    if (entry.summary.hasPlayServices) add("Play 服务")
                                    if (entry.summary.hasGsf) add("GSF 框架")
                                }.joinToString(" · ").ifBlank { "系统扩展" }
                                Text(
                                    "${formatBytes(entry.file.length())} · ${entry.summary.apkCount} 个系统 APK · ${entry.summary.permissionXmlCount} 项权限配置（$tags）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                Text(entry.summary.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            // Section 3: Reusable Preset APK Library
            SettingsSectionHeader("预装应用库（开机自动安装）")
            SettingsGroupCard {
                SettingsActionRow(
                    icon = Icons.Filled.Android,
                    iconTint = OpenDroidColors.Cyan,
                    iconBg = OpenDroidColors.CyanBg,
                    title = "添加 APK 到预装应用库",
                    subtitle = "放入此库的 APK 可在任意虚拟机实例中勾选，容器启动完成后自动静默安装",
                    enabled = !isImportingAddon,
                    onClick = { pickPresetApk.launch(arrayOf("application/vnd.android.package-archive", "*/*")) },
                )
                if (localApks.isEmpty()) {
                    SettingsGroupDivider()
                    Text(
                        "预装应用库为空，点击上方导入常用工具、商店或测试 APK。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                } else {
                    for (apk in localApks) {
                        SettingsGroupDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(apk.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                                Text(
                                    "${formatBytes(apk.length())} · ${apk.parentFile?.name.orEmpty()}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            SpecTag("可预装")
                        }
                    }
                }
            }

            SettingsGroupCard {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(Icons.Filled.Storage, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        "提示：也可以直接通过文件管理器或 ADB 将 .vrom / GApps .zip / .apk 放入外部存储 Download 或应用私有目录，点右上角刷新即可识别。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}
