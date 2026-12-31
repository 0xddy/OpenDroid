package io.opendroid.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuestMediaStatusTest {
    @Test
    fun missingObservationsStayUnknown() {
        val status = parseMediaStatus("vm", "boot", "dumpsys failed\nGLES: ", null)
        assertNull(status.systemHeap)
        assertNull(status.gpuDataBuffer)
        assertNull(status.softwareRendering)
    }

    @Test
    fun rendererAndHostBufferSupportAreIndependent() {
        val status = parseMediaStatus("vm", "boot", "system_heap=1\n GLES: ANGLE (Vulkan, SwiftShader)\r\n", true)
        assertEquals(true, status.systemHeap)
        assertEquals(true, status.gpuDataBuffer)
        assertEquals(true, status.softwareRendering)
        val other = parseMediaStatus("vm", "boot", "system_heap=0\nGLES: Unlisted vendor", false)
        assertEquals(false, other.systemHeap)
        assertEquals(false, other.gpuDataBuffer)
        assertEquals("Unlisted vendor", other.renderer)
    }
}
