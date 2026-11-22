package ru.arc.playerseat

import com.velocitypowered.api.event.PostOrder
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.event.player.ServerPostConnectEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier
import me.neznamy.tab.api.TabAPI
import me.neznamy.tab.api.nametag.NameTagManager
import org.slf4j.LoggerFactory
import ru.arc.core.ScheduledTask
import ru.arc.core.TaskScheduler
import java.nio.ByteBuffer
import java.util.UUID

internal val SEAT_NAME_TAG_CHANNEL: MinecraftChannelIdentifier = MinecraftChannelIdentifier.from("arc:seat_nametag")

/** A rider's current Paper connection sends an empty dismount or the 16-byte UUID of the player underneath. */
internal class SeatNameTagListener(
    private val proxy: ProxyServer,
    private val scheduler: TaskScheduler,
    private val tab: () -> TabAPI = TabAPI::getInstance,
) : AutoCloseable {
    private class Ride(val rider: ServerConnection, val carrier: ServerConnection) {
        var hiddenBy: NameTagManager? = null

        fun isCurrent(): Boolean =
            rider.player.currentServer.orElse(null) === rider && carrier.player.currentServer.orElse(null) === carrier

        fun involves(player: Player): Boolean = rider.player === player || carrier.player === player
    }

    private val rides = mutableMapOf<UUID, Ride>()
    private var refresh: ScheduledTask? = null
    private var reportedTabFailure = false
    private var closed = false

    @Subscribe(order = PostOrder.FIRST, async = false)
    @Synchronized
    fun onPluginMessage(event: PluginMessageEvent) {
        if (event.identifier != SEAT_NAME_TAG_CHANNEL) return
        event.result = PluginMessageEvent.ForwardResult.handled()
        if (closed) return
        val source = event.source as? ServerConnection ?: return
        val rider = event.target as? Player ?: return
        if (source.player !== rider || rider.currentServer.orElse(null) !== source ||
            proxy.getPlayer(rider.uniqueId).orElse(null) !== rider
        ) return

        val payload = event.data
        if (payload.isEmpty()) {
            removeRide(rider.uniqueId)
            return
        }
        if (payload.size != 16) return
        val carrierId = ByteBuffer.wrap(payload).let { UUID(it.long, it.long) }
        if (rider.uniqueId == carrierId) return
        val carrier = proxy.getPlayer(carrierId).orElse(null)?.currentServer?.orElse(null) ?: return
        if (source.server !== carrier.server) return

        val previous = rides[rider.uniqueId]
        if (previous != null && previous.rider === source && previous.carrier === carrier) return
        previous?.let { updateTag(it, hide = false) }
        val ride = Ride(source, carrier)
        rides[rider.uniqueId] = ride
        if (refresh == null) refresh = scheduler.runTimer(20L, 20L, Runnable(::refreshRides))
        updateTag(ride, hide = true)
    }

    @Subscribe
    @Synchronized
    fun onServerPostConnect(event: ServerPostConnectEvent) {
        removeMatching { it.involves(event.player) && !it.isCurrent() }
    }

    @Subscribe
    @Synchronized
    fun onDisconnect(event: DisconnectEvent) {
        removeMatching { it.involves(event.player) }
    }

    // Only mounted pairs need reconciliation. TAB can load a player late or replace all its managers on reload.
    @Synchronized
    private fun refreshRides() {
        removeMatching { !it.isCurrent() }
        rides.values.forEach { updateTag(it, hide = true) }
    }

    private fun updateTag(ride: Ride, hide: Boolean) {
        if (!hide && ride.hiddenBy == null) return
        try {
            val api = tab()
            val tags = api.nameTagManager ?: return
            val ownedInThisGeneration = ride.hiddenBy === tags
            if (ownedInThisGeneration == hide) return
            val target = api.getPlayer(ride.carrier.player.uniqueId) ?: return
            val viewer = api.getPlayer(ride.rider.player.uniqueId) ?: return
            if (!target.isLoaded || !viewer.isLoaded || target.player !== ride.carrier.player || viewer.player !== ride.rider.player) return

            if (hide) {
                // Leave an existing per-viewer API hide with its owner when the rider dismounts.
                if (!tags.hasHiddenNameTag(target, viewer)) {
                    tags.hideNameTag(target, viewer)
                    ride.hiddenBy = tags
                }
            } else {
                tags.showNameTag(target, viewer)
            }
            reportedTabFailure = false
        } catch (unavailable: IllegalStateException) {
            // TAB retires its previous manager during reload. The next pass obtains the current one.
            if (!reportedTabFailure) log.warn("TAB player seat nametag update unavailable", unavailable)
            reportedTabFailure = true
        }
    }

    private fun removeMatching(predicate: (Ride) -> Boolean) {
        rides.filterValues(predicate).keys.forEach(::removeRide)
    }

    private fun removeRide(rider: UUID) {
        rides.remove(rider)?.let { updateTag(it, hide = false) }
        if (rides.isEmpty()) {
            refresh?.cancel()
            refresh = null
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        removeMatching { true }
    }

    private companion object {
        val log = LoggerFactory.getLogger(SeatNameTagListener::class.java)
    }
}
