package io.opendroid.app.ui

import io.opendroid.instance.BootStage
import io.opendroid.instance.InstanceStatus
import io.opendroid.permission.HardwareSharePolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class UiFormattersTest {

    @Test
    fun formatsBytesStatusesAndShareSummariesCleanly() {
        assertEquals("512 B", formatBytes(512L))
        assertEquals("1.5 KB", formatBytes(1536L))
        assertEquals("2.0 MB", formatBytes(2L * 1024 * 1024))
        assertEquals("1.50 GB", formatBytes(1536L * 1024 * 1024))
        assertEquals("运行中", statusLabel(InstanceStatus.RUNNING))
        assertEquals("3/4 · 启动 Android 13 系统服务", stageTitle(InstanceStatus.BOOTING, BootStage.STARTING))
        assertEquals("全部关闭", shareSummary(HardwareSharePolicy()))
        assertEquals("定位/相机", shareSummary(HardwareSharePolicy(location = true, camera = true)))
    }
}
