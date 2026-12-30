package ru.arc.ambient

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import me.neznamy.tab.api.TabAPI
import me.neznamy.tab.api.TabPlayer
import me.neznamy.tab.api.event.EventBus
import me.neznamy.tab.api.event.EventHandler
import me.neznamy.tab.api.event.plugin.TabLoadEvent
import me.neznamy.tab.api.placeholder.PlaceholderManager
import me.neznamy.tab.api.placeholder.PlayerPlaceholder
import java.util.function.Function

class AmbientTabOnlineTest : FreeSpec({
    "TAB sees current totals, refreshes the callback on TAB reload and preserves a replacement on close" {
        val api = mockk<TabAPI>()
        val bus = mockk<EventBus>(relaxed = true)
        val reload = slot<EventHandler<TabLoadEvent>>()
        val render = slot<Function<TabPlayer, String>>()
        val key = "%rc_display_online%"
        val own = mockk<PlayerPlaceholder>()
        val original = mockk<PlaceholderManager>()
        val next = mockk<PlaceholderManager>()
        every { api.eventBus } returns bus
        every { bus.register(TabLoadEvent::class.java, capture(reload)) } returns Unit
        every { api.placeholderManager } returnsMany listOf(original, next)
        for (manager in listOf(original, next)) {
            every { manager.registerPlayerPlaceholder(key, 1000, capture(render)) } returns own
        }
        var online = 7
        val display = AmbientTabOnline(api) { online }
        val player = mockk<TabPlayer>()
        render.captured.apply(player) shouldBe "7"
        online = 1
        render.captured.apply(player) shouldBe "1"
        reload.captured.handle(mockk())
        verify(exactly = 1) { next.registerPlayerPlaceholder(key, 1000, any()) }
        every { next.getPlaceholder(key) } returns mockk<PlayerPlaceholder>()
        display.close()
        verify(exactly = 0) { next.unregisterPlaceholder(key) }
    }
})
