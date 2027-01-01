package io.opendroid.runtime

import android.os.FileObserver
import org.junit.Assert.assertEquals
import org.junit.Test

class ArtifactObserverTest {
    @Test
    fun inotifyIgnoredAndControlFlagsDoNotTriggerRebuildLoop() {
        val inIgnored = 0x00008000
        val inQOverflow = 0x00004000
        val inUnmount = 0x00002000
        val inIsDir = 0x40000000
        val parentNames = setOf("anr", "tombstones", "system")

        assertEquals(
            ArtifactEventAction.IGNORE,
            classifyArtifactEvent(inIgnored, null, parentNames, stopped = false),
        )
        assertEquals(
            ArtifactEventAction.IGNORE,
            classifyArtifactEvent(inIgnored, null, null, stopped = false),
        )
        assertEquals(
            ArtifactEventAction.IGNORE,
            classifyArtifactEvent(inQOverflow or inUnmount or inIsDir, null, parentNames, stopped = false),
        )
        assertEquals(
            ArtifactEventAction.IGNORE,
            classifyArtifactEvent(FileObserver.CREATE, "anr", parentNames, stopped = true),
        )
    }

    @Test
    fun parentWatchRequiresMatchingChildOrSelfEvent() {
        val parentNames = setOf("anr", "tombstones", "system")

        assertEquals(
            ArtifactEventAction.IGNORE,
            classifyArtifactEvent(FileObserver.CREATE, null, parentNames, stopped = false),
        )
        assertEquals(
            ArtifactEventAction.IGNORE,
            classifyArtifactEvent(FileObserver.CREATE, "unrelated", parentNames, stopped = false),
        )
        assertEquals(
            ArtifactEventAction.REBUILD_AND_SCAN,
            classifyArtifactEvent(FileObserver.CREATE, "tombstones", parentNames, stopped = false),
        )
        assertEquals(
            ArtifactEventAction.REBUILD_AND_SCAN,
            classifyArtifactEvent(FileObserver.DELETE_SELF, null, parentNames, stopped = false),
        )
        assertEquals(
            ArtifactEventAction.REBUILD_AND_SCAN,
            classifyArtifactEvent(FileObserver.MOVE_SELF, null, parentNames, stopped = false),
        )
    }

    @Test
    fun leafWatchScansOnWriteAndRebuildsOnSelfMoveOrDelete() {
        assertEquals(
            ArtifactEventAction.SCAN_ONLY,
            classifyArtifactEvent(FileObserver.CLOSE_WRITE, "tombstone_00", null, stopped = false),
        )
        assertEquals(
            ArtifactEventAction.SCAN_ONLY,
            classifyArtifactEvent(FileObserver.MOVED_TO, "anr_2027", null, stopped = false),
        )
        assertEquals(
            ArtifactEventAction.REBUILD_AND_SCAN,
            classifyArtifactEvent(FileObserver.MOVE_SELF, null, null, stopped = false),
        )
        assertEquals(
            ArtifactEventAction.IGNORE,
            classifyArtifactEvent(FileObserver.OPEN, "tombstone_00", null, stopped = false),
        )
    }
}
