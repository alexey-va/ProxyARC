package ru.arc.ambient

import me.neznamy.tab.api.TabAPI
import me.neznamy.tab.api.event.EventHandler
import me.neznamy.tab.api.event.plugin.TabLoadEvent
import me.neznamy.tab.api.placeholder.PlaceholderManager
import me.neznamy.tab.api.placeholder.PlayerPlaceholder

/** TAB-Bridge exposes the same value to ARC's personal footer as %tab_placeholder_rc_display_online%. */
internal class AmbientTabOnline(private val tab: TabAPI, private val online: () -> Int) : AutoCloseable {
    private val reload = EventHandler<TabLoadEvent> { register() }
    private var manager: PlaceholderManager? = null
    private var owned: PlayerPlaceholder? = null

    init {
        register()
        tab.eventBus?.register(TabLoadEvent::class.java, reload)
    }

    private fun register() {
        val current = tab.placeholderManager
        if (manager === current && current.getPlaceholder(KEY) === owned) return
        owned = current.registerPlayerPlaceholder(KEY, 1000) { online().toString() }
        manager = current
    }

    override fun close() {
        tab.eventBus?.unregister(reload)
        val current = manager ?: return
        if (current.getPlaceholder(KEY) === owned) current.unregisterPlaceholder(KEY)
        manager = null
        owned = null
    }

    companion object {
        const val KEY = "%rc_display_online%"
    }
}
