package ru.arc.velocity.listeners

import com.velocitypowered.api.event.PostOrder
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent
import com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent.Status
import com.velocitypowered.api.event.player.ServerPostConnectEvent
import com.velocitypowered.api.network.ProtocolVersion
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier
import com.velocitypowered.api.proxy.player.ResourcePackInfo
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import org.slf4j.Logger
import ru.arc.config.ConfigFileSnapshot
import ru.arc.core.ScheduledTask
import ru.arc.core.TaskScheduler
import java.nio.ByteBuffer
import java.nio.file.Path
import java.time.Instant
import java.util.HexFormat
import java.util.IdentityHashMap
import java.util.UUID

internal val PACK_GUARD_CHANNEL = MinecraftChannelIdentifier.from("arc:pack_guard")

/**
 * VelocityResourcepacks owns offers. Its global variants are ordered by minimum client protocol.
 * Snapshot only stable identities at startup: generatehashes may change hashes during a session.
 */
internal class RequiredResourcePackListener(
    dataFolder: Path,
    private val scheduler: TaskScheduler,
    private val log: Logger,
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : AutoCloseable {
    private data class MirrorOffer(val url: String, val sha1: String) {
        fun matches(info: ResourcePackInfo) = info.url.substringBefore('#') == url &&
            info.hash?.let { HexFormat.of().formatHex(it) == sha1 } == true
    }

    private data class Variant(val protocol: Int, val id: UUID, val url: String) {
        fun matches(event: PlayerResourcePackStatusEvent, mirror: MirrorOffer?): Boolean {
            // Velocity also fires events for unsolicited responses, with no associated offer.
            val info = event.packInfo ?: return false
            return info.originalOrigin == ResourcePackInfo.Origin.PLUGIN_ON_PROXY &&
                info.id == id && (event.packId == null || event.packId == id) &&
                (info.url.substringBefore('#') == url || mirror?.matches(info) == true)
        }
    }

    private enum class Phase { OFFERED, LOADING, APPLIED }
    private class Subscription(val backend: ServerConnection, val nonce: UUID)
    private class Visit(
        val pack: Variant,
        val phase: Phase,
        val deadline: Long,
        val applied: ResourcePackInfo? = null,
        val appliedAt: Long = 0L,
    ) {
        var timer: ScheduledTask? = null
        var mirror: MirrorOffer? = null
        var retried = false
        var guard: Subscription? = null
        var guarded = false
        var moved = false
    }

    private val variants = try {
        val path = dataFolder.resolveSibling("velocityresourcepacks").resolve("config.yml")
        val config = ConfigFileSnapshot.capture(mapOf(path to 256 * 1024)).config(path)
        val name = requireNotNull(config.stringOrNull("global.pack"))
        config.list<Map<String, Any>>("packs.$name.variants").map { entry ->
            Variant(
                minimumProtocol(entry["version"]?.toString()),
                UUID.fromString(entry.getValue("uuid").toString()),
                entry.getValue("url").toString().substringBefore('#').also { require(it.isNotBlank()) },
            )
        }.also { routes ->
            require(routes.lastOrNull()?.protocol == 0 && routes.zipWithNext().all { (a, b) -> a.protocol > b.protocol })
        }
    } catch (failure: Exception) {
        log.error("Cannot load required pack routes from velocityresourcepacks/config.yml. Joins blocked ({})", failure.javaClass.simpleName)
        emptyList()
    }

    // Two simultaneous connections can share a UUID. A backend switch keeps the same Player.
    private val visits = IdentityHashMap<Player, Visit>()
    private var closed = false

    @Subscribe(order = PostOrder.FIRST, async = false)
    @Synchronized
    fun onConnected(event: ServerPostConnectEvent) {
        val player = event.player
        if (closed || !player.isActive) return
        val server = player.currentServer.orElse(null) ?: return
        visits[player]?.let { visit ->
            if (visit.guard?.backend !== server) visit.guard = null
            return
        }
        val protocol = player.protocolVersion.protocol
        val pack = variants.firstOrNull { protocol >= it.protocol }
        if (pack == null) {
            player.disconnect(UNAVAILABLE)
            return
        }
        track(player, pack, Phase.OFFERED)
    }

    // Both directions use one byte followed by the two big-endian longs of Paper's per-join nonce.
    @Subscribe(order = PostOrder.FIRST, async = false)
    @Synchronized
    fun onPluginMessage(event: PluginMessageEvent) {
        if (event.identifier != PACK_GUARD_CHANNEL) return
        event.result = PluginMessageEvent.ForwardResult.handled()
        val source = event.source as? ServerConnection ?: return
        val player = source.player
        if (event.target !== player || !player.isActive || player.currentServer.orElse(null) !== source) return
        val visit = visits[player] ?: return
        val data = event.data
        if (data.size != FRAME_SIZE) return
        val input = ByteBuffer.wrap(data, 1, 16)
        val nonce = UUID(input.long, input.long)
        val previous = visit.guard
        when (data[0]) {
            QUERY -> {
                if (previous?.backend !== source || previous.nonce != nonce) {
                    visit.guard = Subscription(source, nonce)
                }
                sendGuardStatus(player, visit)
            }
            MOVED -> if (visit.phase == Phase.APPLIED && previous?.backend === source && previous.nonce == nonce) {
                visit.moved = true
            }
        }
    }

    // Called under the same monitor as phase changes, so a query cannot overtake the applied notification.
    private fun sendGuardStatus(player: Player, visit: Visit, now: Long = elapsedMillis()) {
        val guard = visit.guard ?: return
        if (!player.isActive || player.currentServer.orElse(null) !== guard.backend) {
            visit.guard = null
            return
        }
        val remaining = (GRACE_MILLIS - (now - visit.appliedAt)).coerceIn(0L, GRACE_MILLIS)
        val status = when {
            visit.phase != Phase.APPLIED -> PENDING
            // A late first query can come from an older backend that never tracked this offer.
            remaining > 0L || (visit.guarded && !visit.moved) -> APPLIED
            else -> ALREADY_APPLIED
        }
        if (status != ALREADY_APPLIED) visit.guarded = true
        val frame = ByteBuffer.allocate(if (status == APPLIED) FRAME_SIZE + 2 else FRAME_SIZE)
            .put(status).putLong(guard.nonce.mostSignificantBits).putLong(guard.nonce.leastSignificantBits)
        if (status == APPLIED) {
            frame.put(((remaining + 49L) / 50L).toByte()).put(if (visit.moved) 1 else 0)
        }
        try {
            guard.backend.sendPluginMessage(PACK_GUARD_CHANNEL, frame.array())
        } catch (_: IllegalStateException) {
            // A backend can close between the identity check and the write. Paper retries its query.
            visit.guard = null
        }
    }

    // Bind the allowed URL to the actual connection. A later manifest update must not
    // invalidate a download in progress, and a reconnect must not inherit the offer.
    @Synchronized
    fun mirrorOffer(player: Player, id: UUID, url: String, sha1: String, catalog: PackMirrorCatalog): String? {
        val visit = visits[player] ?: return null
        if (closed || visit.retried || visit.pack.id != id || visit.pack.url != url) return null
        val target = catalog.target(player.remoteAddress.address, url, sha1, Instant.now()) ?: return null
        val offer = MirrorOffer(target, sha1)
        if (visit.mirror != offer) log.info("Classic pack route=mirror protocol={}", player.protocolVersion.protocol)
        visit.mirror = offer
        return target
    }

    @Subscribe(order = PostOrder.FIRST, async = false)
    @Synchronized
    fun onStatus(event: PlayerResourcePackStatusEvent) {
        val player = event.player
        val visit = visits[player] ?: return
        if (!visit.pack.matches(event, visit.mirror)) return
        if (visit.phase != Phase.APPLIED && elapsedMillis() >= visit.deadline) {
            reject(player, TIMED_OUT, "timeout")
            return
        }
        when (event.status) {
            Status.ACCEPTED, Status.DOWNLOADED -> {
                // A delayed intermediate event for the completed offer must not rearm the timer.
                if (visit.phase != Phase.LOADING && visit.applied !== event.packInfo) track(player, visit.pack, Phase.LOADING)
            }
            Status.SUCCESSFUL -> {
                if (visit.applied === event.packInfo) return
                visit.timer?.cancel()
                if (visit.mirror?.matches(checkNotNull(event.packInfo)) == true) {
                    log.info("Classic pack applied route=mirror protocol={}", player.protocolVersion.protocol)
                }
                val applied = Visit(visit.pack, Phase.APPLIED, 0L, event.packInfo, elapsedMillis()).also {
                    it.mirror = visit.mirror
                    it.retried = visit.retried
                    it.guard = visit.guard
                    it.guarded = visit.phase != Phase.APPLIED && visit.guarded
                }
                visits[player] = applied
                sendGuardStatus(player, applied, applied.appliedAt)
            }
            Status.FAILED_DOWNLOAD -> {
                val mirror = visit.mirror
                val info = checkNotNull(event.packInfo)
                if (mirror == null || !mirror.matches(info) || visit.retried || visit.phase == Phase.APPLIED) {
                    reject(player, FAILED, event.status.name)
                    return
                }
                // Retry a failed mirror download once, after Velocity finishes handling the first offer.
                visit.mirror = null
                visit.retried = true
                track(player, visit.pack, Phase.OFFERED)
                val pending = visits[player]
                scheduler.runLater(1L) {
                    synchronized(this) {
                        if (visits[player] !== pending || !player.isActive) return@synchronized
                        try {
                            val original = info.asBuilder(visit.pack.url + "#hash=" + mirror.sha1)
                                .setId(visit.pack.id)
                                .setHash(HexFormat.of().parseHex(mirror.sha1))
                                .build()
                            player.sendResourcePackOffer(original)
                            log.info("Classic pack download retry route=origin protocol={}", player.protocolVersion.protocol)
                        } catch (failure: Exception) {
                            log.warn("Cannot resend original resource pack ({})", failure.javaClass.simpleName)
                            reject(player, FAILED, "retry_failed")
                        }
                    }
                }
            }
            Status.DECLINED -> reject(player, DECLINED, event.status.name)
            else -> reject(player, FAILED, event.status.name)
        }
    }

    private fun track(player: Player, pack: Variant, phase: Phase) {
        val seconds = if (phase == Phase.LOADING) 180L else 60L
        val visit = Visit(pack, phase, elapsedMillis() + seconds * 1_000L)
        visits.put(player, visit)?.let { previous ->
            previous.timer?.cancel()
            visit.mirror = previous.mirror
            visit.retried = previous.retried
            visit.guard = previous.guard
            visit.guarded = previous.phase != Phase.APPLIED && previous.guarded
        }
        visit.timer = scheduler.runLater(seconds * 20L) {
            synchronized(this) {
                if (visits[player] === visit) reject(player, TIMED_OUT, "timeout")
            }
        }
        sendGuardStatus(player, visit)
    }

    private fun reject(player: Player, message: Component, reason: String) {
        val visit = visits.remove(player) ?: return
        visit.timer?.cancel()
        if (!player.isActive) return
        log.info("Required resource pack rejected status={} phase={} protocol={}", reason, visit.phase, player.protocolVersion.protocol)
        player.disconnect(message)
    }

    @Subscribe(order = PostOrder.FIRST, async = false)
    @Synchronized
    fun onDisconnect(event: DisconnectEvent) {
        visits.remove(event.player)?.timer?.cancel()
    }

    @Synchronized
    override fun close() {
        closed = true
        visits.values.forEach { it.timer?.cancel() }
        visits.clear()
    }

    private companion object {
        const val FRAME_SIZE = 17
        const val QUERY: Byte = 0
        const val PENDING: Byte = 1
        const val APPLIED: Byte = 2
        const val ALREADY_APPLIED: Byte = 3
        const val MOVED: Byte = 4
        const val GRACE_MILLIS = 3_000L

        // generatehashes rewrites numeric protocols as release names and omits the fallback's version.
        // The build's Velocity API predates the releases supported by the production proxy.
        fun minimumProtocol(version: String?): Int = when (version) {
            null -> 0
            "1.21.11" -> 774
            "26.1" -> 775
            "26.2" -> 776
            "26.3" -> 777
            "26.4" -> 778
            else -> version.toIntOrNull()
                ?: ProtocolVersion.SUPPORTED_VERSIONS.firstOrNull { version in it.versionsSupportedBy }?.protocol
                ?: error("Unknown resource pack version")
        }

        fun message(title: String, advice: String): Component =
            Component.text(title, TextColor.color(0xFFB968))
                .append(Component.newline())
                .append(Component.text(advice, TextColor.color(0xE6FFF3)))

        val DECLINED = message(
            "Для игры нужен ресурс-пак сервера",
            "Сетевая игра → RusCrafting → Настроить\nНаборы ресурсов: Включены → Готово\nЗайдите на сервер снова.",
        )
        val FAILED = message(
            "Не удалось загрузить ресурс-пак сервера",
            "Проверьте подключение к интернету и свободное место на диске.\nПерезапустите Minecraft и зайдите снова.",
        )
        val TIMED_OUT = message(
            "Время ожидания ресурс-пака истекло",
            "Проверьте подключение к интернету.\nЗайдите снова и разрешите загрузку ресурс-пака сервера.",
        )
        val UNAVAILABLE = message("Ресурс-пак сервера временно недоступен", "Попробуйте зайти позже.")
    }
}
