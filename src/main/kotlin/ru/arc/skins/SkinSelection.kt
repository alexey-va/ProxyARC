package ru.arc.skins

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** SR file storage has no compare-and-set. Only one of the portal and wardrobe
 * may check, replace and refresh a given selection. Never wait on another player. */
internal object SkinSelection {
    private val writing = ConcurrentHashMap.newKeySet<UUID>()

    fun <T> commit(uuid: UUID, conflict: T, apply: () -> T): T {
        if (!writing.add(uuid)) return conflict
        return try { apply() } finally { writing.remove(uuid) }
    }
}
