package ru.arc.pillory

import com.velocitypowered.api.event.EventTask
import com.velocitypowered.api.event.PostOrder
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.player.ServerConnectedEvent
import com.velocitypowered.api.event.player.ServerPreConnectEvent
import com.velocitypowered.api.event.player.ServerPreConnectEvent.ServerResult
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

internal class PilloryTransferGuard(
    private val proxy: ProxyServer,
    private val active: (UUID) -> CompletableFuture<Boolean?>,
) {
    // A failed login redirect can trigger another pre-connect before any successful connection.
    private val redirecting = ConcurrentHashMap.newKeySet<Player>()

    // ArcEventsChatIsolation inspects the final result at LAST. A denied transfer must retain its lease.
    @Subscribe(order = PostOrder.LATE, async = false)
    fun onPreConnect(event: ServerPreConnectEvent): EventTask? {
        val destination = event.result.server.orElse(null) ?: return null
        if (destination.serverInfo.name.equals("spawn", ignoreCase = true)) return null
        val player = event.player
        return EventTask.resumeWhenComplete(active(player.uniqueId).handle { locked, _ ->
            if (locked != true || !player.isActive || !event.result.isAllowed) return@handle
            val previous = event.previousServer ?: player.currentServer.orElse(null)?.server
            if (previous?.serverInfo?.name.equals("spawn", ignoreCase = true)) {
                event.result = ServerResult.denied()
                player.sendMessage(Component.text("Сначала отбудь наказание на спавне.", NamedTextColor.GOLD))
            } else {
                val spawn = proxy.getServer("spawn").orElse(null)
                event.result = if (spawn != null && (previous != null || redirecting.add(player))) {
                    ServerResult.allowed(spawn)
                } else {
                    ServerResult.denied()
                }
            }
        })
    }

    @Subscribe
    fun onConnected(event: ServerConnectedEvent) {
        redirecting.remove(event.player)
    }

    @Subscribe
    fun onDisconnect(event: DisconnectEvent) {
        redirecting.remove(event.player)
    }
}
