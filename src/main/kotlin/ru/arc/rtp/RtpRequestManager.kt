package ru.arc.rtp

import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.event.player.ServerPostConnectEvent
import com.velocitypowered.api.proxy.ConnectionRequestBuilder
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier
import org.slf4j.LoggerFactory
import ru.arc.Utils
import ru.arc.core.Tasks
import ru.arc.velocity.Velocity
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RtpRequestManager(
    private val server: ProxyServer,
    private val config: ProxyRtpConfig,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val requestIds: () -> UUID = UUID::randomUUID,
    private val scheduleLater: (Long, Runnable) -> Unit = { ticks, task ->
        Tasks.scheduler.runLater(ticks, task)
    },
) {
    private val pending = ConcurrentHashMap<UUID, PendingRtp>()

    fun request(
        player: Player,
        rawWorld: String?,
        mode: NetworkRtpMode = NetworkRtpMode.REGULAR,
    ) {
        if (!config.enabled) {
            Velocity.sendMessageTo(player, Utils.mm("<white></white> <red>RTP временно отключён."))
            return
        }
        val explicitWorld = rawWorld?.let(RtpWorldNames::selector)
        if (explicitWorld != null) {
            val allowed = config.allowedWorlds
            if (explicitWorld !in allowed) {
                val reason =
                    if (explicitWorld == RtpWorldNames.SURVIVAL_SELECTOR) {
                        "Мир биомов временно недоступен."
                    } else {
                        "Неизвестный мир."
                    }
                Velocity.sendMessageTo(player, RtpWorldNames.choices(reason, allowed))
                return
            }
        }
        val target =
            server.getServer(config.targetServer).orElse(null)
                ?: run {
                    Velocity.sendMessageTo(player, Utils.mm("<white></white> <red>Сервер RTP временно недоступен."))
                    log.error("RTP target server '{}' is not registered in Velocity", config.targetServer)
                    return
                }

        val now = clockMillis()
        pending[player.uniqueId]?.takeIf { it.expiresAt > now }?.let {
            Velocity.sendMessageTo(player, Utils.mm("<white></white> <yellow>Предыдущий запрос RTP ещё выполняется."))
            return
        }
        pending.remove(player.uniqueId)

        val alreadyOnTarget = isOnTarget(player, config.targetServer)
        val world =
            explicitWorld
                ?: if (alreadyOnTarget) {
                    NetworkRtpRequest.CURRENT_WORLD
                } else {
                    config.defaultWorld
                }
        val request =
            NetworkRtpRequest(
                requestId = requestIds(),
                playerId = player.uniqueId,
                worldName = world,
                targetServer = config.targetServer,
                mode = mode.withServerTransfer(!alreadyOnTarget),
            )
        val item = PendingRtp(request, now + config.requestTimeoutMillis)
        pending[player.uniqueId] = item

        if (alreadyOnTarget) {
            deliver(player)
            return
        }

        config.transferMessage
            .takeIf(String::isNotBlank)
            ?.let { Velocity.sendMessageTo(player, Utils.mm(it)) }
        player
            .createConnectionRequest(target)
            .connect()
            .whenComplete { result, failure ->
                if (failure != null) {
                    fail(player, item, "нет связи с сервером", failure)
                    return@whenComplete
                }
                if (
                    result == null ||
                    (
                        !result.isSuccessful &&
                            result.status != ConnectionRequestBuilder.Status.ALREADY_CONNECTED
                    )
                ) {
                    fail(
                        player,
                        item,
                        "переход отклонён",
                        status = result?.status,
                    )
                    return@whenComplete
                }
                if (isOnTarget(player, request.targetServer)) {
                    scheduleAfterTransfer(player)
                }
            }
    }

    @Subscribe
    fun onServerPostConnect(event: ServerPostConnectEvent) {
        val item = pending[event.player.uniqueId] ?: return
        if (isOnTarget(event.player, item.request.targetServer)) {
            scheduleAfterTransfer(event.player)
        }
    }

    @Subscribe
    fun onDisconnect(event: DisconnectEvent) {
        pending.remove(event.player.uniqueId)
    }

    /**
     * Consume this channel at the proxy boundary. Client-originated messages
     * must never be forwarded to ARC as trusted proxy requests.
     */
    @Subscribe
    fun onPluginMessage(event: PluginMessageEvent) {
        if (event.identifier != CHANNEL) return
        event.result = PluginMessageEvent.ForwardResult.handled()
    }

    fun shutdown() {
        pending.clear()
    }

    internal fun pendingCount(): Int = pending.size

    internal fun pendingRequest(playerId: UUID): NetworkRtpRequest? = pending[playerId]?.request

    internal fun backendReady(connection: ServerConnection) {
        val player = connection.player
        val item = pending[player.uniqueId] ?: return
        if (!connection.serverInfo.name.equals(item.request.targetServer, ignoreCase = true)) return
        log.info(
            "Target backend {} reported {} ready for network RTP request {}",
            connection.serverInfo.name,
            player.username,
            item.request.requestId,
        )
        deliver(player, connection)
    }

    /**
     * Velocity can report a successful backend connection before Bukkit has
     * completed the player join. ARC normally reports backend readiness from
     * PlayerJoinEvent and triggers immediate delivery. This one-second task is
     * retained only as a compatibility fallback when that signal is missing.
     */
    private fun scheduleAfterTransfer(player: Player) {
        val item = pending[player.uniqueId] ?: return
        if (!item.deliveryScheduled.compareAndSet(false, true)) return
        scheduleLater(
            POST_CONNECT_DELIVERY_DELAY_TICKS,
            Runnable {
                item.deliveryScheduled.set(false)
                if (pending[player.uniqueId] === item) {
                    log.warn(
                        "Backend-ready signal missing for network RTP request {}; using one-second fallback",
                        item.request.requestId,
                    )
                }
                deliver(player)
            },
        )
    }

    private fun deliver(
        player: Player,
        readyConnection: ServerConnection? = null,
    ) {
        val item = pending[player.uniqueId] ?: return
        if (clockMillis() > item.expiresAt) {
            fail(player, item, "запрос RTP устарел")
            return
        }
        val connection = readyConnection ?: player.currentServer.orElse(null) ?: return
        if (!connection.serverInfo.name.equals(item.request.targetServer, ignoreCase = true)) return
        if (!item.delivering.compareAndSet(false, true)) return

        val sent = connection.sendPluginMessage(CHANNEL, item.request.encode())
        if (sent) {
            pending.remove(player.uniqueId, item)
            log.info(
                "Delivered network RTP request {} for {} to {} world {}",
                item.request.requestId,
                player.username,
                item.request.targetServer,
                item.request.worldName,
            )
            return
        }

        item.delivering.set(false)
        if (item.attempts.incrementAndGet() < MAX_DELIVERY_ATTEMPTS) {
            scheduleLater(RETRY_DELAY_TICKS, Runnable { deliver(player) })
        } else {
            fail(player, item, "ARC не принял сетевой запрос RTP")
        }
    }

    private fun fail(
        player: Player,
        item: PendingRtp,
        reason: String,
        failure: Throwable? = null,
        status: ConnectionRequestBuilder.Status? = null,
    ) {
        if (!pending.remove(player.uniqueId, item)) return
        Velocity.sendMessageTo(player, Utils.mm("<white></white> <red>Не удалось запустить RTP: <white>$reason"))
        if (failure == null) {
            val detail = if (status == null) reason else "$reason ($status)"
            log.warn("Network RTP request {} failed for {}: {}", item.request.requestId, player.username, detail)
        } else {
            log.warn("Network RTP request {} failed for {}: {}", item.request.requestId, player.username, reason, failure)
        }
    }

    private fun isOnTarget(
        player: Player,
        targetServer: String,
    ): Boolean =
        player.currentServer
            .map { it.serverInfo.name.equals(targetServer, ignoreCase = true) }
            .orElse(false)

    private data class PendingRtp(
        val request: NetworkRtpRequest,
        val expiresAt: Long,
        val attempts: AtomicInteger = AtomicInteger(),
        val delivering: AtomicBoolean = AtomicBoolean(),
        val deliveryScheduled: AtomicBoolean = AtomicBoolean(),
    )

    companion object {
        val CHANNEL: MinecraftChannelIdentifier = MinecraftChannelIdentifier.from(NetworkRtpRequest.CHANNEL)
        private const val MAX_DELIVERY_ATTEMPTS = 3
        private const val RETRY_DELAY_TICKS = 10L
        private const val POST_CONNECT_DELIVERY_DELAY_TICKS = 20L
        private val log = LoggerFactory.getLogger(RtpRequestManager::class.java)
    }
}
