package ru.arc.velocity.listeners

import com.velocitypowered.api.event.PostOrder
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent
import com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent.Status
import com.velocitypowered.api.event.player.ServerPostConnectEvent
import com.velocitypowered.api.network.ProtocolVersion
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.player.ResourcePackInfo
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import org.slf4j.Logger
import ru.arc.config.ConfigFileSnapshot
import ru.arc.core.ScheduledTask
import ru.arc.core.TaskScheduler
import java.nio.file.Path
import java.util.IdentityHashMap
import java.util.UUID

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
    private data class Variant(val protocol: Int, val id: UUID, val url: String) {
        fun matches(event: PlayerResourcePackStatusEvent): Boolean {
            // Velocity also fires events for unsolicited responses, with no associated offer.
            val info = event.packInfo ?: return false
            return info.originalOrigin == ResourcePackInfo.Origin.PLUGIN_ON_PROXY &&
                info.id == id && (event.packId == null || event.packId == id) &&
                info.url.substringBefore('#') == url
        }
    }

    private enum class Phase { OFFERED, LOADING, APPLIED }
    private class Visit(val pack: Variant, val phase: Phase, val deadline: Long, val applied: ResourcePackInfo? = null) {
        var timer: ScheduledTask? = null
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
        if (closed || !player.isActive || player.currentServer.isEmpty || player in visits) return
        val protocol = player.protocolVersion.protocol
        val pack = variants.firstOrNull { protocol >= it.protocol }
        if (pack == null) {
            player.disconnect(UNAVAILABLE)
            return
        }
        track(player, pack, Phase.OFFERED)
    }

    @Subscribe(order = PostOrder.FIRST, async = false)
    @Synchronized
    fun onStatus(event: PlayerResourcePackStatusEvent) {
        val player = event.player
        val visit = visits[player] ?: return
        if (!visit.pack.matches(event)) return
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
                visit.timer?.cancel()
                visits[player] = Visit(visit.pack, Phase.APPLIED, 0L, event.packInfo)
            }
            Status.DECLINED -> reject(player, DECLINED, event.status.name)
            else -> reject(player, FAILED, event.status.name)
        }
    }

    private fun track(player: Player, pack: Variant, phase: Phase) {
        val seconds = if (phase == Phase.LOADING) 180L else 60L
        val visit = Visit(pack, phase, elapsedMillis() + seconds * 1_000L)
        visits.put(player, visit)?.timer?.cancel()
        visit.timer = scheduler.runLater(seconds * 20L) {
            synchronized(this) {
                if (visits[player] === visit) reject(player, TIMED_OUT, "timeout")
            }
        }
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
