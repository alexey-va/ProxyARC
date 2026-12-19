package ru.arc.xserver

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import ru.arc.redis.RedisOperations
import ru.arc.redis.network.ValidatedRedisTopic
import ru.arc.redis.safety.BoundedJsonCodec
import ru.arc.redis.safety.JsonArrayContract
import ru.arc.redis.safety.JsonObjectContract
import ru.arc.redis.safety.JsonResourceBounds
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Paper consumes a single complete JSON array. Only the primary publishes that contract. */
class PlayerListAnnouncer @JvmOverloads constructor(
    private val redisManager: RedisOperations,
    private val channel: String = NETWORK_CHANNEL,
    private val secondary: Boolean = false,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    private val local = linkedMapOf<UUID, PlayerData>()
    private var remote = emptyList<PlayerData>()
    private var receivedAtNanos = 0L
    private var lastReceivedStamp = 0L
    private var lastSentStamp = 0L
    private var combined: List<PlayerData>? = null
    private var serialized: String? = null
    private var closed = false
    private val subscription =
        if (secondary) null else ValidatedRedisTopic.open(
            redisManager, SECONDARY_CHANNEL, frameCodec,
            originAllowed = { it == "proxy" },
            onMessage = { frame, _ -> receive(frame) },
        )

    @Synchronized
    fun addPlayer(uuid: UUID, username: String, server: String) {
        if (closed) return
        local[uuid] = PlayerData(username, server, uuid, clockMillis())
        invalidate()
    }

    @Synchronized
    fun updatePlayer(uuid: UUID, username: String, server: String) {
        val data = local[uuid]
        if (data == null) {
            addPlayer(uuid, username, server)
        } else if (data.server != server || data.username != username) {
            local[uuid] = data.copy(username = username, server = server)
            invalidate()
        }
    }

    @Synchronized
    fun removePlayer(uuid: UUID) {
        if (local.remove(uuid) != null) invalidate()
    }

    @Synchronized
    fun removeAllPlayers() {
        if (local.isEmpty()) return
        local.clear()
        invalidate()
    }

    private fun invalidate() {
        combined = null
        serialized = null
    }

    @Synchronized
    private fun receive(frame: SecondaryFrame) {
        // Redis publication is asynchronous. A late heartbeat must not undo a newer empty list.
        if (closed || frame.sentAt <= lastReceivedStamp || clockMillis() - frame.sentAt !in -TTL_MS..TTL_MS) return
        lastReceivedStamp = frame.sentAt
        receivedAtNanos = nanoTime()
        if (frame.players != remote) {
            remote = frame.players
            invalidate()
        }
    }

    /** A local session owns its UUID, including its current name and backend. */
    @Synchronized
    fun snapshot(): List<PlayerData> {
        if (remote.isNotEmpty() && nanoTime() - receivedAtNanos >= TTL_NANOS) {
            remote = emptyList()
            invalidate()
        }
        return combined ?: buildList {
            addAll(local.values)
            remote.filterTo(this) { it.uuid !in local }
        }.also { combined = it }
    }

    fun announce() {
        val payload = synchronized(this) {
            if (closed) return
            val players = snapshot() // Expire the remote snapshot even when the JSON is cached.
            val json = serialized ?: gson.toJson(players, playersType).also { serialized = it }
            if (secondary) frame(json) else json
        }
        redisManager.publish(if (secondary) SECONDARY_CHANNEL else channel, payload)
    }

    private fun frame(playersJson: String): String {
        lastSentStamp = maxOf(clockMillis(), lastSentStamp + 1)
        return """{"sentAt":$lastSentStamp,"players":$playersJson}"""
    }

    fun serverForUsername(username: String): String? =
        snapshot().firstOrNull { it.username.equals(username, ignoreCase = true) }?.server

    /** Observe the last frame without expiring, merging or publishing the roster. */
    @Synchronized
    internal fun diagnostics(): String {
        val age = if (lastReceivedStamp == 0L) null else nanoTime() - receivedAtNanos
        val state = when {
            secondary -> "publisher"
            age == null -> "unseen"
            age >= TTL_NANOS -> "expired"
            else -> "fresh"
        }
        return "rosterLocal=${local.size} remoteCached=${remote.size} secondaryFrame=$state " +
            "frameAgeMs=${age?.let(TimeUnit.NANOSECONDS::toMillis) ?: "unknown"}"
    }

    override fun close() {
        val terminal = synchronized(this) {
            if (closed) return
            closed = true
            removeAllPlayers()
            remote = emptyList()
            invalidate()
            if (secondary) frame("[]") else null
        }
        subscription?.close()
        // Best effort on graceful shutdown. A crash or lost final publish is covered by the TTL.
        if (terminal != null) redisManager.publish(SECONDARY_CHANNEL, terminal)
    }

    data class PlayerData(
        val username: String,
        val server: String,
        val uuid: UUID,
        val joinTime: Long,
    )

    private data class SecondaryFrame(val sentAt: Long, val players: List<PlayerData>)

    companion object {
        internal const val NETWORK_CHANNEL = "arc.proxy_player_list"
        internal const val SECONDARY_CHANNEL = "arc.proxy_player_list.secondary.v1"
        internal const val TTL_MS = 5_000L
        private val TTL_NANOS = TimeUnit.MILLISECONDS.toNanos(TTL_MS)
        private const val MAX_PLAYERS = 4096
        private val username = Regex("[A-Za-z0-9_]{1,16}")
        private val backend = Regex("[A-Za-z0-9._-]{0,64}")
        private val gson = Gson()
        private val playersType = TypeToken.getParameterized(Collection::class.java, PlayerData::class.java).type
        private val frameCodec = BoundedJsonCodec(
            gson, SecondaryFrame::class.java,
            JsonObjectContract(
                setOf("sentAt", "players"),
                fieldContracts = mapOf(
                    "players" to JsonArrayContract(
                        maxEntries = MAX_PLAYERS,
                        elementContract = JsonObjectContract(setOf("username", "server", "uuid", "joinTime")),
                    ),
                ),
            ),
            JsonResourceBounds(
                maxCharacters = 1_048_576,
                maxDepth = 4,
                maxContainerEntries = MAX_PLAYERS,
                maxTotalNodes = 3 + MAX_PLAYERS * 5,
                maxStringCharacters = 64,
            ),
        ) { frame ->
            require(frame.sentAt > 0)
            val ids = HashSet<UUID>()
            for (player in frame.players) {
                require(ids.add(requireNotNull(player.uuid)) && player.joinTime > 0)
                require(username.matches(player.username) && backend.matches(player.server))
            }
        }
    }
}
