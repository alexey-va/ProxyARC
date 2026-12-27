package ru.arc.metrics

import com.velocitypowered.api.event.PostOrder
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.command.CommandExecuteEvent
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PostLoginEvent
import com.velocitypowered.api.event.player.KickedFromServerEvent
import com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent
import com.velocitypowered.api.event.player.ServerConnectedEvent
import com.velocitypowered.api.event.player.ServerPreConnectEvent
import com.velocitypowered.api.event.player.ServerResourcePackSendEvent
import com.velocitypowered.api.proxy.Player
import ru.arc.product.ProductCommandClassifier
import ru.arc.telemetry.PlayerTelemetryEvent
import ru.arc.telemetry.PlayerTelemetryStore
import ru.arc.velocity.Velocity
import java.util.IdentityHashMap
import java.util.UUID

private val ENTRY_ROUTES = listOf(
    "mc", "mc1", "play", "mcr", "mm", "gm", "hmc", "hotmc", "inside", "first", "launcher-mc", "launcher-gtnh",
).associateBy { "$it.rus-crafting.ru" } + ("rus-crafting.ru" to "root")

private fun entryAttributes(player: Player): Map<String, String> {
    val host = player.virtualHost.orElse(null)?.hostString
    val route = if (host.isNullOrBlank()) "unknown" else ENTRY_ROUTES[host.removeSuffix(".").lowercase()] ?: "other"
    return mapOf("entryRoute" to route, "clientProtocol" to player.protocolVersion.protocol.toString())
}

/** Velocity callbacks snapshot only identifiers and timings; the store owns all blocking work. */
internal class ProxyPlayerTelemetryListener(private val store: PlayerTelemetryStore, private val qaNames: Set<String>) {
    private data class Visit(val id: UUID, val name: String, val started: Long, val entry: Map<String, String>)

    // Velocity may disconnect a different Player with the same UUID. Keep visit and pack changes under one lock.
    private val visits = IdentityHashMap<Player, Visit>()
    private val packs = ResourcePackJourneyClock()
    private var closed = false

    @Synchronized fun attach(player: Player, resumed: Boolean) {
        if (closed || !player.isActive || player in visits) return
        val visit = Visit(UUID.randomUUID(), player.username, System.currentTimeMillis(), entryAttributes(player))
        visits[player] = visit
        if (resumed) record(player, "connection.resume", attributes = mapOf("censoredStart" to "true"))
        else record(player, "connection.login", attributes = visit.entry + ("censoredStart" to "false"))
    }

    @Subscribe(async = true)
    fun onLogin(event: PostLoginEvent) = attach(event.player, false)

    @Subscribe(async = true)
    fun onConnected(event: ServerConnectedEvent) {
        record(event.player, "server.connected", event.server.serverInfo.name,
            mapOf("fromServer" to event.previousServer.map { it.serverInfo.name }.orElse("none")))
    }

    @Subscribe(order = PostOrder.CUSTOM, priority = Short.MIN_VALUE, async = true)
    fun onPreConnect(event: ServerPreConnectEvent) {
        if (!event.result.isAllowed) record(event.player, "server.denied", event.originalServer.serverInfo.name)
    }

    @Subscribe(async = true)
    fun onKick(event: KickedFromServerEvent) = record(event.player, "server.kick", event.server.serverInfo.name,
        mapOf("duringConnect" to event.kickedDuringServerConnect().toString()))

    @Subscribe(order = PostOrder.CUSTOM, priority = Short.MIN_VALUE, async = true)
    fun onCommand(event: CommandExecuteEvent) {
        val player = event.commandSource as? Player ?: return
        val root = ProductCommandClassifier.root(event.command) ?: return
        if (Velocity.requireProxyServer().commandManager.hasCommand(root)) record(player, "command", root)
    }

    @Subscribe(order = PostOrder.CUSTOM, priority = Short.MIN_VALUE, async = true)
    @Synchronized fun onPackSent(event: ServerResourcePackSendEvent) {
        if (closed) return
        val player = event.serverConnection.player
        val pack = event.providedResourcePack
        if (event.result.isAllowed) visits[player]?.let { packs.sent(it.id, pack.id, System.currentTimeMillis()) }
        record(player, "resource_pack.sent", pack.id.toString(), mapOf("allowed" to event.result.isAllowed.toString(),
            "origin" to "backend", "packHash" to pack.hash.hex()))
    }

    @Subscribe(async = true)
    @Synchronized fun onPackStatus(event: PlayerResourcePackStatusEvent) {
        if (closed) return
        val id = event.packId ?: event.packInfo?.id
        val visit = visits[event.player]
        val detail = when {
            id == null -> emptyMap()
            visit == null -> mapOf("timingBasis" to "unknown")
            else -> packs.status(visit.id, id, event.status.name, System.currentTimeMillis())
        }
        record(event.player, "resource_pack.status", id?.toString(), detail + mapOf("status" to event.status.name,
            "packHash" to event.packInfo?.hash.hex()))
    }

    @Subscribe(async = true)
    @Synchronized fun onDisconnect(event: DisconnectEvent) {
        if (closed) return
        val visit = visits.remove(event.player)
        if (visit != null) packs.remove(visit.id)
        end(event.player, visit, "connection_closed", event.loginStatus)
    }

    @Synchronized fun close(reason: String) {
        if (closed) return
        closed = true
        visits.forEach { (player, visit) -> end(player, visit, reason) }
        visits.clear()
        packs.clear()
    }

    private fun end(player: Player, visit: Visit?, reason: String, status: DisconnectEvent.LoginStatus? = null) {
        offer(player, visit, "connection.end", null, buildMap {
            putAll(visit?.entry ?: entryAttributes(player))
            put("reason", reason)
            if (status != null) put("loginStatus", status.name)
            put("censored", (status == null).toString())
            if (visit != null) put("durationMs", (System.currentTimeMillis() - visit.started).coerceAtLeast(0).toString())
        })
    }

    @Synchronized private fun record(player: Player, event: String, subject: String? = null, attributes: Map<String, String> = emptyMap()) {
        if (!closed) offer(player, visits[player], event, subject, attributes)
    }

    private fun offer(player: Player, visit: Visit?, event: String, subject: String?, attributes: Map<String, String>) {
        runCatching { store.offer(PlayerTelemetryEvent(eventId = UUID.randomUUID().toString(), occurredAt = System.currentTimeMillis(),
            server = Velocity.serverName, playerId = player.uniqueId.toString(), playerName = visit?.name, sessionId = visit?.id?.toString(),
            source = "proxy", event = event, subject = subject, qa = (visit?.name ?: player.username).lowercase() in qaNames, attributes = attributes)) }
            .onFailure { store.noteCaptureLoss() }
    }

    private fun ByteArray?.hex(): String = this?.let { java.util.HexFormat.of().formatHex(it) } ?: "unknown"
}

/** Pack timings distinguish backend send observations from proxy packs first observed at acceptance. */
internal class ResourcePackJourneyClock {
    private data class Pack(val sent: Long? = null, val accepted: Long? = null, val downloaded: Long? = null)
    private val pending = mutableMapOf<Pair<UUID, UUID>, Pack>()

    @Synchronized fun sent(visit: UUID, pack: UUID, now: Long) {
        if (pending.size < 4_096 || visit to pack in pending) pending[visit to pack] = Pack(sent = now)
    }

    @Synchronized fun status(visit: UUID, pack: UUID, status: String, now: Long): Map<String, String> {
        val key = visit to pack
        val previous = pending[key] ?: Pack()
        val current = when (status) {
            "ACCEPTED" -> previous.copy(accepted = previous.accepted ?: now)
            "DOWNLOADED" -> previous.copy(downloaded = now)
            else -> previous
        }
        if (status in setOf("ACCEPTED", "DOWNLOADED")) {
            if (pending.size < 4_096 || key in pending) pending[key] = current
        } else pending.remove(key)
        return buildMap {
            val baseline = current.sent ?: current.accepted
            put("timingBasis", if (current.sent != null) "backend_send" else if (current.accepted != null) "accepted" else "unknown")
            baseline?.let { put("elapsedMs", (now - it).coerceAtLeast(0).toString()) }
            if (status == "DOWNLOADED" && current.accepted != null) put("downloadMs", (now - current.accepted).coerceAtLeast(0).toString())
            if (status == "SUCCESSFUL" || status == "SUCCESSFULLY_LOADED") current.downloaded?.let {
                put("applyMs", (now - it).coerceAtLeast(0).toString())
            }
        }
    }
    @Synchronized fun remove(visit: UUID) { pending.keys.removeIf { it.first == visit } }
    @Synchronized fun clear() = pending.clear()
}
