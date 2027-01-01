package io.opendroid.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GuestMediaStatusTest {
    @Test
    fun missingObservationsStayUnknown() {
        val status = parseMediaStatus("vm", "boot", "dumpsys failed\nGLES: ", null)
        assertNull(status.systemHeap)
        assertNull(status.gpuDataBuffer)
        assertNotNull(status.graphicsError)
    }

    @Test
    fun rendererAndHostBufferSupportAreIndependent() {
        val status = parseMediaStatus("vm", "boot", "system_heap=1\n GLES: ANGLE (Vulkan, SwiftShader)\r\n", true)
        assertEquals(true, status.systemHeap)
        assertEquals(true, status.gpuDataBuffer)
        assertNotNull(status.graphicsError)
        val other = parseMediaStatus("vm", "boot", "system_heap=0\nGLES: Unlisted vendor", false)
        assertEquals(false, other.systemHeap)
        assertEquals(false, other.gpuDataBuffer)
        assertEquals("Unlisted vendor", other.renderer)
        assertNotNull(other.graphicsError)
    }

    @Test
    fun requiresTheGpuBridgeEvenWhenSoftwareVulkanWorks() {
        for (renderer in listOf("SwiftShader", "llvmpipe", "lavapipe")) {
            val result = parseMediaStatus("vm", "boot", "GLES: ANGLE (Vulkan, GFXStream ($renderer))", true)
            assertNotNull(result.graphicsError)
        }
        val result = parseMediaStatus("vm", "boot", "GLES: ANGLE (Vulkan, Virtio-GPU GFXStream (GPU))", false)
        assertNull(result.graphicsError)
    }

    @Test
    fun acceptsDirectGfxstreamGlesPassthroughWhenBridgeLoaded() {
        val ok = parseMediaStatus(
            "vm",
            "boot",
            "system_heap=1\negl=emulation\nvulkan=gfxstream\nsf_bridge=1\nGLES: Qualcomm, Adreno (TM) 650, OpenGL ES 3.1\n",
            true,
        )
        assertNull(ok.graphicsError)
        assertEquals("emulation", ok.eglDriver)
        assertEquals("gfxstream", ok.vulkanDriver)
        assertEquals(true, ok.sfBridgeLoaded)

        val unverified = parseMediaStatus(
            "vm",
            "boot",
            "system_heap=1\negl=emulation\nvulkan=gfxstream\nsf_bridge=0\nGLES: Qualcomm, Adreno (TM) 650, OpenGL ES 3.1\n",
            true,
        )
        assertNotNull(unverified.graphicsError)

        val software = parseMediaStatus(
            "vm",
            "boot",
            "system_heap=1\negl=emulation\nvulkan=gfxstream\nsf_bridge=1\nGLES: Google Inc., SwiftShader, OpenGL ES 3.1\n",
            true,
        )
        assertNotNull(software.graphicsError)
    }
}
