package ru.arc.ambient

import com.velocitypowered.api.event.PostOrder
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.proxy.ProxyPingEvent
import com.velocitypowered.api.proxy.server.ServerPing.SamplePlayer

internal class AmbientPing(private val cast: () -> List<AmbientBot>) {
    @Subscribe(order = PostOrder.LAST)
    fun onPing(event: ProxyPingEvent) {
        if (!event.result.isAllowed) return
        val ping = event.ping
        val players = ping.players.orElse(null) ?: return
        if (players.online < 0) return

        val limit = if (players.max > 0) players.max else Int.MAX_VALUE
        val slots = limit - players.online
        if (slots <= 0) return

        val additions = cast().distinctBy(AmbientBot::id).filterNot { bot ->
            players.sample.any { it.id == bot.id || bot.name.equals(it.name, ignoreCase = true) }
        }.take(slots)
        if (additions.isEmpty()) return

        val sample = additions.map { SamplePlayer(it.name, it.id) }.toTypedArray()
        event.ping = ping.asBuilder().onlinePlayers(players.online + additions.size).samplePlayers(*sample).build()
    }
}
