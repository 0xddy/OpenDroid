package io.opendroid.runtime

import android.os.FileObserver
import java.io.File
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay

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
    val watches = mutableListOf<FileObserver>()
    val changes = Channel<Unit>(Channel.CONFLATED)
    val topology = java.util.concurrent.atomic.AtomicBoolean(true)
    fun watch(dir: File, names: Set<String>?) {
        if (!dir.isDirectory) return
        val self = FileObserver.MOVE_SELF or FileObserver.DELETE_SELF
        val mask = self or if (names == null) {
            FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO
        } else {
            FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.MOVED_FROM or FileObserver.DELETE
        }
        val observer = object : FileObserver(dir, mask) {
            override fun onEvent(event: Int, path: String?) {
                if (names != null && path != null && path !in names) return
                if (names != null || event and self != 0) topology.set(true)
                changes.trySend(Unit)
            }
        }
        observer.startWatching()
        watches.add(observer)
    }
    try {
        changes.trySend(Unit)
        for (signal in changes) {
            if (topology.getAndSet(false)) {
                watches.forEach { it.stopWatching() }
                watches.clear()
                children.entries.sortedBy { it.key.path.length }.forEach { watch(it.key, it.value) }
                paths.forEach { watch(it, null) }
            }
            scan()
            // Coalesce bursts of close/rename notifications. No periodic rescans.
            delay(120L)
        }
    } finally {
        watches.forEach { it.stopWatching() }
        changes.close()
    }
}
