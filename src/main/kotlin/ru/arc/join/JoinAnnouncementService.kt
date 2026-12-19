package ru.arc.join

import ru.arc.FirstJoinData
import ru.arc.core.TaskScheduler
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class JoinAnnouncementKind {
    FIRST_TIME,
    JOIN,
    LEAVE,
}

data class AnnouncementPermissions(
    val external: Boolean,
    val repeat: Boolean,
)

data class PublishedAnnouncement(
    val playerName: String,
    val kind: JoinAnnouncementKind,
    val customMessage: String?,
    val publishExternally: Boolean,
)

interface AnnouncementPlayer {
    val playerId: UUID
    val playerName: String
    val connectionIdentity: Any
    val active: Boolean

    fun hasPermission(permission: String): Boolean
}

interface JoinMessageSource {
    /** Permission nodes must be resolved against the catalog before querying the user connection. */
    fun requiredPermissions(kind: JoinAnnouncementKind): Set<String>

    fun load(
        playerName: String,
        kind: JoinAnnouncementKind,
        effectivePermissions: Set<String>,
    ): CompletableFuture<String?>
}

interface JoinAnnouncementSink {
    fun publish(playerId: UUID, announcement: PublishedAnnouncement)
}

interface ProxyLifecycle {
    val shuttingDown: Boolean
}

interface JoinSessionAnnouncements {
    fun onPostLogin(player: AnnouncementPlayer, permissions: AnnouncementPermissions)

    fun onDisconnect(player: AnnouncementPlayer)
}

class JoinAnnouncementService(
    private val firstJoinData: FirstJoinData,
    private val messageSource: JoinMessageSource,
    private val sink: JoinAnnouncementSink,
    private val scheduler: TaskScheduler,
    private val lifecycle: ProxyLifecycle,
) : JoinSessionAnnouncements {
    private val sessions = ConcurrentHashMap<UUID, ActiveSession>()
    private val latestGeneration = ConcurrentHashMap<UUID, Long>()
    private val generationSequence = AtomicLong()

    override fun onPostLogin(player: AnnouncementPlayer, permissions: AnnouncementPermissions) {
        val generation = generationSequence.incrementAndGet()
        val session = ActiveSession(player, permissions, generation)
        latestGeneration[player.playerId] = generation
        sessions[player.playerId] = session
        val playerName = player.playerName
        val firstJoin = firstJoinData.claimFirstJoin(playerName)
        firstJoin.persisted.whenComplete { _, error ->
            if (error != null) {
                log.error("Could not persist first-join claim for {}", playerName, error)
            }
        }
        val kind =
            if (firstJoin.firstTime) {
                JoinAnnouncementKind.FIRST_TIME
            } else {
                JoinAnnouncementKind.JOIN
            }
        if (kind == JoinAnnouncementKind.JOIN && !permissions.repeat) return
        val effectivePermissions = snapshotPermissions(player, kind)

        scheduler.runLater(20) {
            if (!isCurrent(session)) return@runLater
            if (kind == JoinAnnouncementKind.FIRST_TIME) {
                sink.publish(player.playerId, PublishedAnnouncement(player.playerName, kind, null, permissions.external))
            } else {
                messageSource.load(player.playerName, kind, effectivePermissions).whenComplete { customMessage, error ->
                    if (!isCurrent(session)) return@whenComplete
                    if (error != null) {
                        log.warn("Could not load {} message for {}", kind, player.playerName, error)
                    }
                    sink.publish(player.playerId, PublishedAnnouncement(player.playerName, kind, customMessage, permissions.external))
                }
            }
        }
    }

    override fun onDisconnect(player: AnnouncementPlayer) {
        val current = sessions[player.playerId] ?: return
        if (current.player.connectionIdentity === player.connectionIdentity) {
            if (!sessions.remove(player.playerId, current)) return
            if (!current.permissions.repeat) {
                latestGeneration.remove(player.playerId, current.generation)
                return
            }
            val effectivePermissions = snapshotPermissions(player, JoinAnnouncementKind.LEAVE)
            scheduler.runLater(20) {
                if (!isLatestDisconnected(current)) return@runLater
                messageSource.load(player.playerName, JoinAnnouncementKind.LEAVE, effectivePermissions).whenComplete { customMessage, error ->
                    if (!isLatestDisconnected(current)) return@whenComplete
                    if (error != null) {
                        log.warn("Could not load leave message for {}", player.playerName, error)
                    }
                    sink.publish(
                        player.playerId,
                        PublishedAnnouncement(
                            player.playerName,
                            JoinAnnouncementKind.LEAVE,
                            customMessage,
                            current.permissions.external,
                        ),
                    )
                    latestGeneration.remove(player.playerId, current.generation)
                }
            }
        }
    }

    private fun isCurrent(session: ActiveSession): Boolean =
        !lifecycle.shuttingDown &&
            session.player.active &&
            sessions[session.player.playerId] === session

    private fun isLatestDisconnected(session: ActiveSession): Boolean =
        !lifecycle.shuttingDown &&
            sessions[session.player.playerId] == null &&
            latestGeneration[session.player.playerId] == session.generation

    private fun snapshotPermissions(
        player: AnnouncementPlayer,
        kind: JoinAnnouncementKind,
    ): Set<String> =
        messageSource.requiredPermissions(kind)
            .filterTo(mutableSetOf(), player::hasPermission)

    private data class ActiveSession(
        val player: AnnouncementPlayer,
        val permissions: AnnouncementPermissions,
        val generation: Long,
    )

    companion object {
        private val log = LoggerFactory.getLogger(JoinAnnouncementService::class.java)
    }
}
