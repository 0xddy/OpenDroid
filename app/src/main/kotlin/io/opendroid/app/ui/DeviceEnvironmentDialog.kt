package io.opendroid.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.engine.api.DeviceEnvironmentProfile
import io.opendroid.engine.api.DeviceProfileMode
import io.opendroid.engine.api.DeviceProfilePresets
import io.opendroid.engine.api.ResolvedDeviceEnvironment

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

    ExpressiveBottomSheet(
        title = "机型环境",
        onDismiss = onDismiss,
        maxScrollHeightDp = 540,
        footer = {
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
                shape = RoundedCornerShape(50),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp),
            ) { Text("保存") }
        },
    ) {
        ExpressiveSectionHeader("机型预设")
        ExpressiveTileGroup {
            for (preset in DeviceProfilePresets.all) {
                tile {
                    val selected = (preset.id == DeviceEnvironmentProfile.PRESET_HOST && mode == DeviceProfileMode.MIRROR_HOST) ||
                        (preset.id == presetId && mode == DeviceProfileMode.CUSTOM)
                    ExpressiveSelectRow(
                        title = preset.label,
                        subtitle = preset.summary,
                        selected = selected,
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
                    )
                }
            }
        }

        ExpressiveSectionHeader("状态同步")
        ExpressiveTileGroup {
            tile {
                ExpressiveToggleRow(
                    icon = OpenDroidIcons.ScreenOffKeepAlive,
                    title = "同步宿主电量",
                    checked = mirrorHostBattery,
                    onCheckedChange = { mirrorHostBattery = it },
                )
            }
            if (!mirrorHostBattery) {
                tile {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = customBatteryText,
                            onValueChange = { customBatteryText = it.filter(Char::isDigit).take(3) },
                            label = { Text("电量 %") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f),
                        )
                        Text("充电中", style = MaterialTheme.typography.bodyMedium)
                        ExpressiveSwitch(checked = customBatteryCharging, onCheckedChange = { customBatteryCharging = it })
                    }
                }
            }
            tile {
                ExpressiveToggleRow(
                    icon = OpenDroidIcons.DeviceIdentity,
                    title = "同步震动马达",
                    checked = mirrorHostVibrator,
                    onCheckedChange = { mirrorHostVibrator = it },
                )
            }
        }

        ExpressiveSectionHeader(
            title = "设备字段",
            actionLabel = if (mode == DeviceProfileMode.MIRROR_HOST) "手动编辑" else null,
            onAction = if (mode == DeviceProfileMode.MIRROR_HOST) {
                {
                    mode = DeviceProfileMode.CUSTOM
                    presetId = "custom"
                }
            } else {
                null
            },
        )
        if (mode == DeviceProfileMode.MIRROR_HOST) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    "当前镜像宿主：${hostSnapshot.brand} ${hostSnapshot.model}（${hostSnapshot.board}）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
                )
            }
        } else {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    EnvTextField("品牌", brand) { brand = it; presetId = "custom" }
                    EnvTextField("厂商", manufacturer) { manufacturer = it; presetId = "custom" }
                    EnvTextField("型号", model) { model = it; presetId = "custom" }
                    EnvTextField("代号", device) { device = it; presetId = "custom" }
                    EnvTextField("产品名", productName) { productName = it; presetId = "custom" }
                    EnvTextField("平台", board) { board = it; presetId = "custom" }
                    EnvTextField("硬件", hardware) { hardware = it; presetId = "custom" }
                    EnvTextField("SoC", socModel) { socModel = it; presetId = "custom" }
                    EnvTextField("Fingerprint", buildFingerprint) { buildFingerprint = it; presetId = "custom" }
                    EnvTextField("时区", timezone) { timezone = it; presetId = "custom" }
                    EnvTextField("语言地区", locale) { locale = it; presetId = "custom" }
                    EnvTextField("运营商", carrierName) { carrierName = it; presetId = "custom" }
                    EnvTextField("PLMN", operatorNumeric) { operatorNumeric = it; presetId = "custom" }
                    EnvTextField("SIM 国家码", simCountryIso) { simCountryIso = it; presetId = "custom" }
                }
            }
        }
    }
}

@Composable
private fun EnvTextField(label: String, value: String, onValueChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    )
}
