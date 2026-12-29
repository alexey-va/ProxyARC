package ru.arc.skins

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** SR file storage has no compare-and-set. Only one of the portal and wardrobe
 * may check, replace and refresh a given selection. Never wait on another player. */
internal object SkinSelection {
    val wardrobe = WardrobeChanges()
    private val writing = ConcurrentHashMap.newKeySet<UUID>()

    fun <T> commit(uuid: UUID, conflict: T, apply: () -> T): T {
        if (!writing.add(uuid)) return conflict
        return try { apply() } finally { writing.remove(uuid) }
    }
}

/** Coalesce player writes, never PNGs or URLs. A cabinet read also requests a fresh lookup
 * so evictions, proxy restarts or an unavailable portal cannot permanently lose a selection. */
internal class WardrobeChanges(private val clock: () -> Long = System::currentTimeMillis) {
    class Change(val at: Long, var pending: Boolean = true, var misses: Int = 0)
    private val latest = linkedMapOf<UUID, Change>()

    @Synchronized fun saved(uuid: UUID) {
        latest.remove(uuid)
        latest[uuid] = Change(clock())
        if (latest.size > 512) latest.remove(latest.keys.first())
    }

    @Synchronized fun supersedes(uuid: UUID, queuedAt: Long?): Boolean =
        queuedAt != null && (latest[uuid]?.at ?: 0) >= queuedAt

    @Synchronized fun pending(): Map<UUID, Change> =
        latest.asSequence().filter { it.value.pending }.take(12).associate { it.key to it.value }

    // A broken SR entry must not monopolize the front of the queue. Cabinet reads
    // can still reconcile it later, even after background retries have stopped.
    @Synchronized fun unavailable(uuid: UUID, change: Change) {
        if (latest[uuid] === change && ++change.misses >= 3) change.pending = false
    }

    @Synchronized fun delivered(uuid: UUID, change: Change) {
        if (latest[uuid] === change) change.pending = false
    }
}
