package io.opendroid.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostCompatibilityReportTest {
    @Test
    fun supportsBothPageSizesOnlyOnArm64WithCompleteEngine() {
        val host = HostCompatibilityReport("test", "16", "test", 36, listOf("arm64-v8a"), 16384, 0, emptyList(), true, "")
        assertTrue(host.isCompatible)
        assertTrue(host.copy(pageSizeBytes = 4096).isCompatible)
        assertFalse(host.copy(pageSizeBytes = 8192).isCompatible)
        assertFalse(host.copy(supportedAbis = listOf("x86_64")).isCompatible)
        assertFalse(host.copy(nativeLoaded = false).isCompatible)
        assertFalse(host.copy(missingBinaries = listOf("libtawcroot.so")).isCompatible)
    }
}
