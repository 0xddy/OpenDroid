package io.opendroid.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostLaunchCheckTest {
    @Test
    fun unrestrictedHostStillNeedsCurrentKernelInfoForAndroid16() {
        val limit = ProcessLimit.UNRESTRICTED
        val missing = limit.checkLaunch(36) { false }
        assertTrue(missing.needsKernelInfo)
        assertFalse(missing.ready)
        assertTrue(limit.checkLaunch(36) { true }.ready)
        assertTrue(limit.checkLaunch(33) { error("Android 13 has its own compatibility path") }.ready)
    }

    @Test
    fun aCurrentSnapshotDoesNotClearAProcessWarning() {
        for (limit in listOf(ProcessLimit.MONITORED, ProcessLimit.UNKNOWN, ProcessLimit.DEFAULT)) {
            assertFalse(limit.checkLaunch(36) { true }.ready)
            assertTrue(limit.checkLaunch(36) { false }.needsKernelInfo)
            assertFalse(limit.checkLaunch(33) { false }.ready)
        }
    }
}
