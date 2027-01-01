package io.opendroid.engine.wayondroid

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DisplayWatchDirectoryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun watchesTheDisplayDirectoryEvenBeforeTheFirstFrame() {
        val instance = temp.newFolder("instance")
        val frame = File(instance, "shared/vinefb")
        assertEquals(frame.parentFile, displayWatchDirectory(frame))
        assertFalse(frame.exists())
        frame.writeText("frame")
        assertEquals(frame.parentFile, displayWatchDirectory(frame))
        assertEquals("frame", frame.readText())
    }

    @Test
    fun doesNotRecreateRemovedInstancesOrTouchOtherPaths() {
        val instance = File(temp.root, "removed")
        assertNull(displayWatchDirectory(File(instance, "shared/vinefb")))
        assertFalse(instance.exists())
        assertNull(displayWatchDirectory(File(temp.root, "unrelated/vinefb")))
        assertFalse(File(temp.root, "unrelated").exists())
    }
}
