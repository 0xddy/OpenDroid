package io.opendroid.runtime

import android.os.FileObserver
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.channels.Channel

internal enum class ArtifactEventAction {
    IGNORE,
    SCAN_ONLY,
    REBUILD_AND_SCAN,
}

internal fun classifyArtifactEvent(
    event: Int,
    path: String?,
    names: Set<String>?,
    stopped: Boolean,
): ArtifactEventAction {
    if (stopped) return ArtifactEventAction.IGNORE
    // Mask out kernel control flags such as IN_IGNORED (0x8000), IN_Q_OVERFLOW (0x4000),
    // IN_UNMOUNT (0x2000), and IN_ISDIR (0x40000000). Without this mask, stopWatching()
    // triggers IN_IGNORED with path == null and causes an infinite rebuild/scan loop.
    val kind = event and FileObserver.ALL_EVENTS
    if (kind == 0) return ArtifactEventAction.IGNORE
    val self = FileObserver.MOVE_SELF or FileObserver.DELETE_SELF
    if (names != null) {
        return if ((kind and self) != 0 || (path != null && path in names)) {
            ArtifactEventAction.REBUILD_AND_SCAN
        } else {
            ArtifactEventAction.IGNORE
        }
    }
    if ((kind and self) != 0) return ArtifactEventAction.REBUILD_AND_SCAN
    return if ((kind and (FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO)) != 0) {
        ArtifactEventAction.SCAN_ONLY
    } else {
        ArtifactEventAction.IGNORE
    }
}

// Watch parents before checking children. A first boot can create or
// replace the whole data subtree while the monitor is being registered.
internal suspend fun observeArtifacts(instance: File, scan: () -> Unit) {
    val data = File(instance, "rootless/data")
    val paths = listOf("anr", "tombstones", "system/dropbox").map { File(data, it) }
    val children = linkedMapOf<File, MutableSet<String>>()
    for (leaf in paths) {
        var item = leaf
        while (item != instance) {
            val parent = item.parentFile ?: break
            children.getOrPut(parent) { mutableSetOf() }.add(item.name)
            item = parent
        }
    }
    val watches = mutableListOf<Pair<FileObserver, AtomicBoolean>>()
    val changes = Channel<Unit>(Channel.CONFLATED)
    val topology = AtomicBoolean(true)
    fun stopAllWatches() {
        watches.forEach { (observer, stopped) ->
            stopped.set(true)
            observer.stopWatching()
        }
        watches.clear()
    }
    fun watch(dir: File, names: Set<String>?) {
        if (!dir.isDirectory) return
        val self = FileObserver.MOVE_SELF or FileObserver.DELETE_SELF
        val mask = self or if (names == null) {
            FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO
        } else {
            FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.MOVED_FROM or FileObserver.DELETE
        }
        val stopped = AtomicBoolean(false)
        val observer = object : FileObserver(dir, mask) {
            override fun onEvent(event: Int, path: String?) {
                when (classifyArtifactEvent(event, path, names, stopped.get())) {
                    ArtifactEventAction.IGNORE -> return
                    ArtifactEventAction.SCAN_ONLY -> changes.trySend(Unit)
                    ArtifactEventAction.REBUILD_AND_SCAN -> {
                        topology.set(true)
                        changes.trySend(Unit)
                    }
                }
            }
        }
        observer.startWatching()
        watches.add(observer to stopped)
    }
    try {
        changes.trySend(Unit)
        for (signal in changes) {
            if (topology.getAndSet(false)) {
                stopAllWatches()
                children.entries.sortedBy { it.key.path.length }.forEach { watch(it.key, it.value) }
                paths.forEach { watch(it, null) }
            }
            scan()
        }
    } finally {
        stopAllWatches()
        changes.close()
    }
}
