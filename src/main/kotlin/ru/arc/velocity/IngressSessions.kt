package ru.arc.velocity

import com.velocitypowered.api.event.EventTask
import com.velocitypowered.api.event.PostOrder
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.player.ServerPreConnectEvent
import com.velocitypowered.api.proxy.Player
import net.kyori.adventure.text.Component
import org.slf4j.LoggerFactory
import ru.arc.core.TaskScheduler
import ru.arc.redis.RedisOperations
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** One confirmed lease per authenticated connection, shared by every Paper destination. */
internal class IngressSessions(
    private val redis: RedisOperations?,
    scheduler: TaskScheduler,
    private val wallMillis: () -> Long = System::currentTimeMillis,
    private val elapsedMillis: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
) : AutoCloseable {
    private enum class Admission { ACCEPTED, DUPLICATE, UNAVAILABLE }

    private class Session(val player: Player, started: Long) {
        val field = player.uniqueId.toString()
        val token = UUID.randomUUID()
        val admission = CompletableFuture<Admission>()
        var owned: String? = null
        var deadline = started + LOGIN_TIMEOUT_MS
        var expiresAt = Long.MAX_VALUE
        var renewAt = Long.MAX_VALUE
        var writing = false
    }

    private val sessions = mutableMapOf<String, Session>()
    private var closed = false
    private val watchdog = scheduler.runTimerAsync(20, 20, Runnable(::heartbeat))

    // Velocity awaits this event after login and before opening the backend connection.
    @Subscribe(order = PostOrder.LAST, async = false)
    fun onPreConnect(event: ServerPreConnectEvent): EventTask? {
        if (!event.result.isAllowed) return null
        val player = event.player
        return EventTask.resumeWhenComplete(admit(player).thenAccept { result ->
            if (result != Admission.ACCEPTED || !confirmed(player)) {
                event.result = ServerPreConnectEvent.ServerResult.denied()
                if (player.isActive) player.disconnect(if (result == Admission.DUPLICATE) DUPLICATE else UNAVAILABLE)
            }
        })
    }

    @Synchronized
    private fun confirmed(player: Player): Boolean {
        val session = sessions[player.uniqueId.toString()] ?: return false
        return session.player === player && session.owned != null && !expired(session) && player.isActive
    }

    @Synchronized
    private fun admit(player: Player): CompletableFuture<Admission> {
        if (closed || redis == null || !player.isActive) return CompletableFuture.completedFuture(Admission.UNAVAILABLE)
        sessions[player.uniqueId.toString()]?.let {
            return if (it.player === player) it.admission else CompletableFuture.completedFuture(Admission.DUPLICATE)
        }
        val session = Session(player, elapsedMillis())
        sessions[session.field] = session
        try {
            redis.loadMapEntries(KEY, session.field).whenComplete { values, failure ->
                synchronized(this) {
                    if (!current(session)) return@synchronized
                    val previous = values?.firstOrNull()
                    val until = previous?.substringBefore(':')?.toLongOrNull()
                    when {
                        failure != null || expired(session) || !player.isActive -> end(session)
                        previous != null && until == null -> end(session)
                        until != null && until > wallMillis() -> end(session, Admission.DUPLICATE)
                        else -> write(session, previous)
                    }
                }
            }
        } catch (_: Exception) {
            end(session)
        }
        return session.admission
    }

    private fun current(session: Session) = sessions[session.field] === session

    private fun expired(session: Session) =
        elapsedMillis() >= session.deadline || wallMillis() >= session.expiresAt - SAFETY_MS

    /** RedisOperations performs IO asynchronously. Never block a Velocity event on a future. */
    private fun write(session: Session, expected: String?) {
        val issued = elapsedMillis()
        val until = wallMillis() + LEASE_MS
        val candidate = "$until:${session.token}"
        session.writing = true
        compare(session, expected, candidate).whenComplete { acquired, failure ->
            synchronized(this) {
                session.writing = false
                val initial = session.owned == null
                when {
                    !current(session) || !session.player.isActive || expired(session) -> {
                        if (current(session)) lose(session)
                        // A pending claim or renewal may commit after timeout, disconnect or shutdown.
                        if (acquired == true || failure != null) compare(session, candidate, null)
                    }
                    failure != null -> {
                        if (initial) {
                            end(session)
                            compare(session, candidate, null)
                        }
                        // Keep the last confirmed deadline. Retry a failed renewal on the next tick.
                    }
                    acquired != true -> if (initial) end(session, Admission.DUPLICATE) else lose(session)
                    else -> {
                        session.owned = candidate
                        session.expiresAt = until
                        session.deadline = issued + LEASE_MS - SAFETY_MS
                        session.renewAt = issued + RENEW_MS
                        session.admission.complete(Admission.ACCEPTED)
                    }
                }
            }
        }
    }

    private fun compare(session: Session, expected: String?, replacement: String?): CompletableFuture<Boolean> =
        try {
            checkNotNull(redis).compareAndSetMapEntry(KEY, session.field, expected, replacement)
        } catch (failure: Exception) {
            CompletableFuture.failedFuture(failure)
        }

    @Synchronized
    private fun heartbeat() {
        for (session in sessions.values.toList()) {
            if (!current(session)) continue
            when {
                !session.player.isActive -> end(session)
                expired(session) -> lose(session)
                !session.writing && elapsedMillis() >= session.renewAt -> write(session, session.owned)
            }
        }
    }

    private fun lose(session: Session) {
        if (session.owned != null && session.player.isActive) session.player.disconnect(UNAVAILABLE)
        end(session)
    }

    @Subscribe(order = PostOrder.FIRST, async = false)
    @Synchronized
    fun onDisconnect(event: DisconnectEvent) {
        val session = sessions[event.player.uniqueId.toString()] ?: return
        if (session.player === event.player) end(session)
    }

    private fun end(session: Session, result: Admission = Admission.UNAVAILABLE): CompletableFuture<Boolean>? {
        if (!sessions.remove(session.field, session)) return null
        session.admission.complete(result)
        return session.owned?.let { compare(session, it, null) }
    }

    override fun close() {
        val releases = synchronized(this) {
            if (closed) return
            closed = true
            watchdog.cancel()
            sessions.values.toList().mapNotNull { end(it) }
        }
        // Shutdown alone waits briefly before the Redis module closes. Unreachable records expire logically.
        try {
            CompletableFuture.allOf(*releases.toTypedArray()).get(1, TimeUnit.SECONDS)
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            log.warn("Incomplete ingress lease cleanup on shutdown, expiry will recover remaining sessions")
        }
    }

    companion object {
        internal const val KEY = "arc.proxy_ingress_sessions.v1"
        internal const val LEASE_MS = 30_000L
        internal const val RENEW_MS = 8_000L
        internal const val LOGIN_TIMEOUT_MS = 2_000L
        // Stop using a lease before a peer with up to 5s clock skew can take it.
        internal const val SAFETY_MS = 8_000L
        private val DUPLICATE = Component.text("Ты уже в игре. Выйди из неё на другом устройстве и попробуй снова.")
        private val UNAVAILABLE = Component.text("Не удалось подтвердить вход. Попробуй подключиться через несколько секунд.")
        private val log = LoggerFactory.getLogger(IngressSessions::class.java)
    }
}
