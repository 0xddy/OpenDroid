package io.opendroid.app.ui

import io.opendroid.app.ProcessLimit
import io.opendroid.app.processLimit
import io.opendroid.app.ui.icons.OpenDroidIcons
import io.opendroid.instance.BootStage
import io.opendroid.instance.InstanceStatus
import io.opendroid.permission.HardwareSharePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiFormattersTest {

    @Test
    fun suggestsPhantomProcessOptionOnlyWhenApplicable() {
        assertTrue(isEngineExit137("免 Root 引擎异常退出（exit=137） diagnostic tail"))
        assertTrue(isEngineExit137("binderd exited (137)"))
        assertTrue(isEngineExit137("Android stopped (init exited with 137)"))
        assertTrue(!isEngineExit137("容器 pm install 失败（exit=137）"))
        assertTrue(!isEngineExit137("binderd exited (1)"))
        assertTrue("子进程" !in childProcessExitHint(ProcessLimit.UNRESTRICTED, "Google"))
        assertTrue("子进程" in childProcessExitHint(ProcessLimit.DEFAULT, "Google"))
        assertTrue("子进程" in childProcessExitHint(ProcessLimit.UNKNOWN, "Google"))
        val hint = childProcessExitHint(ProcessLimit.UNRESTRICTED, "Xiaomi")
        assertTrue("子进程" !in hint && "自启动" in hint && "内存" in hint)
        assertTrue("后台运行" in childProcessExitHint(ProcessLimit.MONITORED, "OnePlus"))
    }

    @Test
    fun verifiedCapKeepsOemGuidanceWithoutAskingForPairingAgain() {
        for (brand in listOf("iQOO", "vivo", " HUAWEI ", "HONOR", "nubia", "RedMagic", "realme", "POCO")) {
            val hint = childProcessExitHint(ProcessLimit.MONITORED, brand, verifiedLimit = true)
            assertTrue(brand, "自启动" in hint && "子进程" !in hint)
        }
        assertTrue("省电策略" !in childProcessExitHint(ProcessLimit.UNKNOWN, "Other"))
    }

    @Test
    fun processLimitUsesGlobalBeforeDeveloperOverride() {
        assertEquals(ProcessLimit.UNRESTRICTED, processLimit(30, null, null))
        assertEquals(ProcessLimit.DEFAULT, processLimit(31, null, ""))
        assertEquals(ProcessLimit.UNKNOWN, processLimit(36, null, null))
        assertEquals(ProcessLimit.UNKNOWN, processLimit(36, "other", "false"))
        assertEquals(ProcessLimit.MONITORED, processLimit(36, "true", "false"))
        assertEquals(ProcessLimit.MONITORED, processLimit(36, "", "1"))
        assertEquals(ProcessLimit.UNRESTRICTED, processLimit(36, null, "false"))
        for (off in listOf("False", "0")) {
            assertEquals(ProcessLimit.UNRESTRICTED, processLimit(36, off, "true"))
        }
    }

    @Test
    fun formatsBytesStatusesAndShareCountsCleanly() {
        assertEquals("512 B", 512L.formatBytes())
        assertEquals("1.5 KB", 1536L.formatBytes())
        assertEquals("2.0 MB", (2L * 1024 * 1024).formatBytes())
        assertEquals("1.50 GB", (1536L * 1024 * 1024).formatBytes())
        assertEquals("运行中", InstanceStatus.RUNNING.statusLabel())
        assertEquals("启动中", InstanceStatus.BOOTING.stageTitle(BootStage.STARTING))
        assertNull(HardwareSharePolicy().shareCountLabel())
        assertEquals("硬件 2", HardwareSharePolicy(location = true, camera = true).shareCountLabel())
    }

    @Test
    fun pageLabelsDoNotIndexInvalidDeclarations() {
        assertEquals("4K·16K", listOf(16384, 4096).pageLabel())
        assertEquals("仅 4 KB 页", listOf(4096).pageMismatchLabel())
        for (pages in listOf(emptyList(), listOf(8192), listOf(4096, 4096))) {
            assertEquals("页大小无效", pages.pageLabel())
            assertEquals("页大小无效", pages.pageMismatchLabel())
        }
    }

    @Test
    fun allSemanticVectorIconsBuildCleanly() {
        val icons = listOf(
            OpenDroidIcons.VmStack,
            OpenDroidIcons.ResourceLibrary,
            OpenDroidIcons.HostInfo,
            OpenDroidIcons.Plus,
            OpenDroidIcons.CloseX,
            OpenDroidIcons.ArrowBack,
            OpenDroidIcons.ChevronRight,
            OpenDroidIcons.Check,
            OpenDroidIcons.PowerStart,
            OpenDroidIcons.EnterDisplay,
            OpenDroidIcons.PowerStop,
            OpenDroidIcons.TuneSliders,
            OpenDroidIcons.RootHash,
            OpenDroidIcons.GooglePlay,
            OpenDroidIcons.PackageZip,
            OpenDroidIcons.DeviceCertify,
            OpenDroidIcons.ScreenOffKeepAlive,
            OpenDroidIcons.DeviceIdentity,
            OpenDroidIcons.InstallApk,
            OpenDroidIcons.AutoInstallApps,
            OpenDroidIcons.OpenApp,
            OpenDroidIcons.BridgeLocation,
            OpenDroidIcons.BridgeSensors,
            OpenDroidIcons.BridgeCamera,
            OpenDroidIcons.BridgeMic,
            OpenDroidIcons.HardwareBridge,
            OpenDroidIcons.RestartVm,
            OpenDroidIcons.TrashDelete,
            OpenDroidIcons.HealthPulse,
            OpenDroidIcons.DiagnosticDoc,
            OpenDroidIcons.RawLogTerminal,
            OpenDroidIcons.ExportReport,
            OpenDroidIcons.RomDisc,
            OpenDroidIcons.ScanRefresh,
            OpenDroidIcons.AppearanceTheme,
            OpenDroidIcons.NavHome,
            OpenDroidIcons.ExitToHost,
            OpenDroidIcons.ColorOsEmblem,
            OpenDroidIcons.DownloadCloud,
            OpenDroidIcons.LocalFile,
            OpenDroidIcons.DisplaySpec,
            OpenDroidIcons.EditName,
        )
        assertEquals(42, icons.size)
        for (vec in icons) {
            assertEquals(24f, vec.viewportWidth)
            assertEquals(24f, vec.viewportHeight)
            assertTrue("Icon ${vec.name} should contain vector nodes", vec.root.size > 0)
        }
    }
}
