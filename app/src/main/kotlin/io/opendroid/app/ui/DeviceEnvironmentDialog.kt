package io.opendroid.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.opendroid.instance.DeviceEnvironmentProfile
import io.opendroid.instance.DeviceProfileMode
import io.opendroid.instance.DeviceProfilePresets
import io.opendroid.instance.ResolvedDeviceEnvironment

@Composable
internal fun DeviceEnvironmentEditorDialog(
    initialProfile: DeviceEnvironmentProfile,
    hostSnapshot: ResolvedDeviceEnvironment,
    onDismiss: () -> Unit,
    onSave: (DeviceEnvironmentProfile) -> Unit,
) {
    var mode by remember { mutableStateOf(initialProfile.mode) }
    var presetId by remember { mutableStateOf(initialProfile.presetId) }
    var brand by remember { mutableStateOf(initialProfile.brand.ifBlank { hostSnapshot.brand }) }
    var manufacturer by remember { mutableStateOf(initialProfile.manufacturer.ifBlank { hostSnapshot.manufacturer }) }
    var model by remember { mutableStateOf(initialProfile.model.ifBlank { hostSnapshot.model }) }
    var device by remember { mutableStateOf(initialProfile.device.ifBlank { hostSnapshot.device }) }
    var productName by remember { mutableStateOf(initialProfile.productName.ifBlank { hostSnapshot.productName }) }
    var board by remember { mutableStateOf(initialProfile.board.ifBlank { hostSnapshot.board }) }
    var hardware by remember { mutableStateOf(initialProfile.hardware.ifBlank { hostSnapshot.hardware }) }
    var socManufacturer by remember { mutableStateOf(initialProfile.socManufacturer.ifBlank { hostSnapshot.socManufacturer }) }
    var socModel by remember { mutableStateOf(initialProfile.socModel.ifBlank { hostSnapshot.socModel }) }
    var buildId by remember { mutableStateOf(initialProfile.buildId.ifBlank { hostSnapshot.buildId }) }
    var buildDisplayId by remember { mutableStateOf(initialProfile.buildDisplayId.ifBlank { hostSnapshot.buildDisplayId }) }
    var buildIncremental by remember { mutableStateOf(initialProfile.buildIncremental.ifBlank { hostSnapshot.buildIncremental }) }
    var buildFingerprint by remember { mutableStateOf(initialProfile.buildFingerprint.ifBlank { hostSnapshot.buildFingerprint }) }
    var securityPatch by remember { mutableStateOf(initialProfile.securityPatch.ifBlank { hostSnapshot.securityPatch }) }
    var timezone by remember { mutableStateOf(initialProfile.timezone.ifBlank { hostSnapshot.timezone }) }
    var locale by remember { mutableStateOf(initialProfile.locale.ifBlank { hostSnapshot.locale }) }
    var carrierName by remember { mutableStateOf(initialProfile.carrierName.ifBlank { hostSnapshot.carrierName }) }
    var operatorNumeric by remember { mutableStateOf(initialProfile.operatorNumeric.ifBlank { hostSnapshot.operatorNumeric }) }
    var simCountryIso by remember { mutableStateOf(initialProfile.simCountryIso.ifBlank { hostSnapshot.simCountryIso }) }
    var networkType by remember { mutableStateOf(initialProfile.networkType.ifBlank { hostSnapshot.networkType }) }
    var mirrorHostBattery by remember { mutableStateOf(initialProfile.mirrorHostBattery) }
    var customBatteryText by remember { mutableStateOf(initialProfile.customBatteryLevel.toString()) }
    var customBatteryCharging by remember { mutableStateOf(initialProfile.customBatteryCharging) }
    var mirrorHostVibrator by remember { mutableStateOf(initialProfile.mirrorHostVibrator) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设备环境与硬件仿真配置") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("快速预设（点击即应用，可继续编辑下方任意字段）：", style = MaterialTheme.typography.labelLarge)
                for (preset in DeviceProfilePresets.all) {
                    val selected = (preset.id == DeviceEnvironmentProfile.PRESET_HOST && mode == DeviceProfileMode.MIRROR_HOST) ||
                        (preset.id == presetId && mode == DeviceProfileMode.CUSTOM)
                    OutlinedButton(
                        onClick = {
                            presetId = preset.id
                            mode = preset.profile.mode
                            if (preset.profile.mode == DeviceProfileMode.CUSTOM) {
                                brand = preset.profile.brand
                                manufacturer = preset.profile.manufacturer
                                model = preset.profile.model
                                device = preset.profile.device
                                productName = preset.profile.productName
                                board = preset.profile.board
                                hardware = preset.profile.hardware
                                socManufacturer = preset.profile.socManufacturer
                                socModel = preset.profile.socModel
                                buildId = preset.profile.buildId
                                buildDisplayId = preset.profile.buildDisplayId
                                buildIncremental = preset.profile.buildIncremental
                                buildFingerprint = preset.profile.buildFingerprint
                                securityPatch = preset.profile.securityPatch
                                timezone = preset.profile.timezone
                                locale = preset.profile.locale
                                carrierName = preset.profile.carrierName
                                operatorNumeric = preset.profile.operatorNumeric
                                simCountryIso = preset.profile.simCountryIso
                                networkType = preset.profile.networkType
                            } else {
                                brand = hostSnapshot.brand
                                manufacturer = hostSnapshot.manufacturer
                                model = hostSnapshot.model
                                device = hostSnapshot.device
                                productName = hostSnapshot.productName
                                board = hostSnapshot.board
                                hardware = hostSnapshot.hardware
                                socManufacturer = hostSnapshot.socManufacturer
                                socModel = hostSnapshot.socModel
                                buildId = hostSnapshot.buildId
                                buildDisplayId = hostSnapshot.buildDisplayId
                                buildIncremental = hostSnapshot.buildIncremental
                                buildFingerprint = hostSnapshot.buildFingerprint
                                securityPatch = hostSnapshot.securityPatch
                                timezone = hostSnapshot.timezone
                                locale = hostSnapshot.locale
                                carrierName = hostSnapshot.carrierName
                                operatorNumeric = hostSnapshot.operatorNumeric
                                simCountryIso = hostSnapshot.simCountryIso
                                networkType = hostSnapshot.networkType
                            }
                        },
                        colors = if (selected) {
                            ButtonDefaults.outlinedButtonColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                        } else {
                            ButtonDefaults.outlinedButtonColors()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                if (selected) "✓ ${preset.label}" else preset.label,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(preset.summary, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
                Text("硬件层桥接策略：", style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("实时同步宿主电量与充电状态（IHealth）", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    Switch(checked = mirrorHostBattery, onCheckedChange = { mirrorHostBattery = it })
                }
                if (!mirrorHostBattery) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = customBatteryText,
                            onValueChange = { customBatteryText = it.filter(Char::isDigit).take(3) },
                            label = { Text("自定义电量 %") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Text("充电中", style = MaterialTheme.typography.bodySmall)
                        Switch(checked = customBatteryCharging, onCheckedChange = { customBatteryCharging = it })
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("同步宿主震动马达与触感反馈（IVibrator）", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    Switch(checked = mirrorHostVibrator, onCheckedChange = { mirrorHostVibrator = it })
                }

                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("自定义设备标识字段", style = MaterialTheme.typography.labelLarge)
                    if (mode == DeviceProfileMode.MIRROR_HOST) {
                        TextButton(onClick = {
                            mode = DeviceProfileMode.CUSTOM
                            presetId = "custom"
                        }) { Text("手动编辑") }
                    }
                }
                if (mode == DeviceProfileMode.MIRROR_HOST) {
                    Text(
                        "当前处于「与宿主一致」模式：每次启动自动读取宿主设备（${hostSnapshot.brand} ${hostSnapshot.model} / ${hostSnapshot.board}）的真实属性并去除一切容器特征。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    EnvTextField("品牌 (Brand)", brand) { brand = it; presetId = "custom" }
                    EnvTextField("厂商 (Manufacturer)", manufacturer) { manufacturer = it; presetId = "custom" }
                    EnvTextField("机型型号 (Model)", model) { model = it; presetId = "custom" }
                    EnvTextField("设备代号 (Device)", device) { device = it; presetId = "custom" }
                    EnvTextField("产品名称 (Product)", productName) { productName = it; presetId = "custom" }
                    EnvTextField("主板平台 (Board)", board) { board = it; presetId = "custom" }
                    EnvTextField("硬件标识 (Hardware)", hardware) { hardware = it; presetId = "custom" }
                    EnvTextField("SoC 型号", socModel) { socModel = it; presetId = "custom" }
                    EnvTextField("Build 指纹 (Fingerprint)", buildFingerprint) { buildFingerprint = it; presetId = "custom" }
                    EnvTextField("时区 (Timezone)", timezone) { timezone = it; presetId = "custom" }
                    EnvTextField("语言地区 (Locale)", locale) { locale = it; presetId = "custom" }
                    EnvTextField("运营商名称 (Carrier)", carrierName) { carrierName = it; presetId = "custom" }
                    EnvTextField("运营商代码 (PLMN)", operatorNumeric) { operatorNumeric = it; presetId = "custom" }
                    EnvTextField("SIM 国家码 (ISO)", simCountryIso) { simCountryIso = it; presetId = "custom" }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val lvl = customBatteryText.toIntOrNull()?.coerceIn(1, 100) ?: 82
                    onSave(
                        DeviceEnvironmentProfile(
                            mode = mode,
                            presetId = if (mode == DeviceProfileMode.MIRROR_HOST) DeviceEnvironmentProfile.PRESET_HOST else presetId,
                            brand = brand.trim(),
                            manufacturer = manufacturer.trim(),
                            model = model.trim(),
                            device = device.trim(),
                            productName = productName.trim(),
                            board = board.trim(),
                            hardware = hardware.trim(),
                            socManufacturer = socManufacturer.trim(),
                            socModel = socModel.trim(),
                            buildId = buildId.trim(),
                            buildDisplayId = buildDisplayId.trim(),
                            buildIncremental = buildIncremental.trim(),
                            buildFingerprint = buildFingerprint.trim(),
                            securityPatch = securityPatch.trim(),
                            timezone = timezone.trim(),
                            locale = locale.trim(),
                            carrierName = carrierName.trim(),
                            operatorNumeric = operatorNumeric.trim(),
                            simCountryIso = simCountryIso.trim(),
                            networkType = networkType.trim(),
                            mirrorHostBattery = mirrorHostBattery,
                            customBatteryLevel = lvl,
                            customBatteryCharging = customBatteryCharging,
                            mirrorHostVibrator = mirrorHostVibrator,
                        ),
                    )
                },
            ) { Text("保存配置") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun EnvTextField(label: String, value: String, onValueChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}
