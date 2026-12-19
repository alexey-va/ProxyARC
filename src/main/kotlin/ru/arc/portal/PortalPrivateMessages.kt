package ru.arc.portal

import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.ServerConnection
import org.slf4j.Logger
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.ignore.ProxyIgnores
import ru.arc.velocity.Velocity
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Drains one Portal claim at a time. Permissions are looked up asynchronously
 * and the bounded moderation worker owns LiteBans I/O. Once a packet is sent,
 * only its matching Paper receipt may authorize a delivered acknowledgement.
 * The claim is never retried after a missing receipt or HTTP acknowledgement.
 */
internal class PortalPrivateMessages(
    private val bridge: PortalBridgeService,
    private val proxy: ProxyServer,
    private val logger: Logger,
    private val clock: () -> Long = System::currentTimeMillis,
    private val isIsolated: (Player) -> Boolean = { Velocity.eventsChatIsolation?.isIsolated(it) != false },
    private val hasPermission: (UUID) -> CompletableFuture<Boolean> = {
        checkNotNull(Velocity.luckpermsHook).hasPermissions(it, SEND_PERMISSION)
    },
    private val isRestricted: (UUID, String?) -> Boolean = { uuid, ip ->
        val liteBans = checkNotNull(Velocity.liteBansHook)
        liteBans.isBanned(uuid, ip) || liteBans.isMuted(uuid, ip)
    },
) : AutoCloseable {
    private val busy = AtomicBoolean(false)
    private val lastWarningAt = AtomicLong(0)
    private val moderation = BoundedAsyncExecutor("portal-private-moderation", 2, PORTAL_PRIVATE_CLAIM_LIMIT)
    private val pending = mutableMapOf<Long, Pending>()
    @Volatile private var closed = false

    fun poll() {
        if (closed || !busy.compareAndSet(false, true)) return
        CompletableFuture.completedFuture(Unit)
            .thenCompose { bridge.claimPrivateMessages() }
            .thenCompose { response ->
                if (closed || response.statusCode != 200) {
                    if (!closed) warn("claim", "http-${response.statusCode}")
                    return@thenCompose CompletableFuture.completedFuture(null)
                }
                val jobs = decodePortalPrivateBatch(response.body).map(::deliverAndAcknowledge)
                CompletableFuture.allOf(*jobs.toTypedArray())
            }.whenComplete { _, failure ->
                if (failure != null) warn("claim", reason(failure))
                busy.set(false)
            }
    }

    private fun deliverAndAcknowledge(message: PortalPrivateMessage): CompletableFuture<*> =
        CompletableFuture.completedFuture(message)
            .thenCompose(::authorizeAndSend)
            .exceptionally { failure ->
                warn("delivery", reason(failure))
                PortalPrivateMessageState.UNAVAILABLE
            }.thenCompose { state ->
                if (closed) CompletableFuture.completedFuture(null)
                else bridge.acknowledgePrivateMessage(message.id, state)
            }.handle { response, failure ->
                if (failure != null) warn("ack", reason(failure))
                else if (response != null && response.statusCode !in 200..299) warn("ack", "http-${response.statusCode}")
            }

    private fun authorizeAndSend(message: PortalPrivateMessage): CompletableFuture<PortalPrivateMessageState> {
        if (closed || !message.isLive(clock())) return unavailable()
        val recipient = proxy.getPlayer(message.recipient.value).orElse(null) ?: return unavailable()
        if (!recipient.username.equals(message.recipient.value, ignoreCase = true) || isIsolated(recipient)) return unavailable()
        val connection = currentConnection(recipient) ?: return unavailable()
        return hasPermission(message.senderUuid).copy().orTimeout(PROVIDER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .thenCompose { permitted ->
                if (!permitted || closed || !message.isLive(clock())) return@thenCompose unavailable()
                val sender = onlineSender(message.senderUuid)
                if (sender != null && isIsolated(sender)) return@thenCompose unavailable()
                val ip = sender?.remoteAddress?.address?.hostAddress
                if (sender != null && ip == null) return@thenCompose unavailable()
                moderation.submit {
                    !closed && message.isLive(clock()) && !isRestricted(message.senderUuid, ip)
                }.orTimeout(PROVIDER_TIMEOUT_SECONDS, TimeUnit.SECONDS).thenCompose { allowed ->
                    if (allowed) send(message, sender, recipient, connection) else unavailable()
                }
            }
    }

    @Synchronized
    private fun send(
        message: PortalPrivateMessage,
        sender: Player?,
        recipient: Player,
        connection: ServerConnection,
    ): CompletableFuture<PortalPrivateMessageState> {
        val now = clock()
        if (closed || !message.isLive(now) || onlineSender(message.senderUuid) !== sender ||
            (sender != null && isIsolated(sender)) ||
            currentConnection(recipient) !== connection || isIsolated(recipient) ||
            ProxyIgnores.ignores(recipient, message.senderUuid)
        ) return unavailable()

        val deadline = minOf(message.expiresAt, now + RECEIPT_TIMEOUT_MILLIS)
        val request = Pending(connection, recipient.uniqueId, deadline)
        if (pending.putIfAbsent(message.id, request) != null) return unavailable()
        request.result.completeOnTimeout(PortalPrivateMessageState.UNAVAILABLE, deadline - now, TimeUnit.MILLISECONDS)
            .whenComplete { _, _ -> synchronized(this) { pending.remove(message.id, request) } }
        try {
            if (!connection.sendPluginMessage(PORTAL_PRIVATE_CHANNEL, message.encode(recipient.uniqueId))) {
                request.result.complete(PortalPrivateMessageState.UNAVAILABLE)
            }
        } catch (failure: RuntimeException) {
            request.result.completeExceptionally(failure)
        }
        return request.result
    }

    fun acceptReceipt(source: ServerConnection, target: Player, receipt: PortalPrivateReceipt) {
        val request = synchronized(this) {
            val expected = pending[receipt.id] ?: return
            if (expected.connection !== source || expected.recipientUuid != receipt.recipientUuid ||
                target.uniqueId != receipt.recipientUuid || currentConnection(target) !== source ||
                clock() >= expected.deadline
            ) return
            pending.remove(receipt.id)
            expected
        }
        request.result.complete(receipt.state)
    }

    private fun onlineSender(uuid: UUID): Player? =
        proxy.getPlayer(uuid).orElse(null)?.takeIf { it.uniqueId == uuid && it.isActive }

    private fun currentConnection(player: Player): ServerConnection? {
        if (!player.isActive || proxy.getPlayer(player.uniqueId).orElse(null) !== player) return null
        return player.currentServer.orElse(null)?.takeIf {
            it.player === player && it.serverInfo.name in CLASSIC_BACKENDS
        }
    }

    override fun close() {
        val abandoned = synchronized(this) {
            closed = true
            pending.values.toList().also { pending.clear() }
        }
        abandoned.forEach { it.result.complete(PortalPrivateMessageState.UNAVAILABLE) }
        moderation.close()
    }

    private fun warn(phase: String, reason: String) {
        if (closed) return
        val now = clock()
        val previous = lastWarningAt.get()
        if (now - previous >= 30_000 && lastWarningAt.compareAndSet(previous, now)) {
            logger.warn("Portal private messaging degraded phase={} reason={}", phase, reason)
        }
    }

    private class Pending(val connection: ServerConnection, val recipientUuid: UUID, val deadline: Long) {
        val result = CompletableFuture<PortalPrivateMessageState>()
    }

    private companion object {
        val CLASSIC_BACKENDS = setOf("spawn", "survival", "parkour")
        val SEND_PERMISSION = setOf("cmi.command.msg")
        const val PROVIDER_TIMEOUT_SECONDS = 3L
        const val RECEIPT_TIMEOUT_MILLIS = 3_000L

        fun unavailable() = CompletableFuture.completedFuture(PortalPrivateMessageState.UNAVAILABLE)
        fun reason(error: Throwable): String =
            (if (error is CompletionException) error.cause ?: error else error).javaClass.simpleName
    }
}
