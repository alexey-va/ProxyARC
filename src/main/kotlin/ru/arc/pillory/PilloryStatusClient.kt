package ru.arc.pillory

import com.google.gson.Gson
import com.google.gson.JsonElement
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.redis.RedisOperations
import ru.arc.redis.network.ArcTaskRedisRequestTimeoutScheduler
import ru.arc.redis.network.RedisRequestReplyChannel
import ru.arc.redis.network.RedisRequestResult
import ru.arc.redis.network.RedisRequestTimeoutScheduler
import ru.arc.redis.safety.BoundedJsonCodec
import ru.arc.redis.safety.JsonArrayContract
import ru.arc.redis.safety.JsonObjectContract
import ru.arc.redis.safety.JsonResourceBounds
import ru.arc.redis.safety.JsonRootContract
import java.util.UUID
import java.util.concurrent.CompletableFuture

private const val DEADLINE_MS = 1_000L

/** Only the read-only ACTIVE exchange of ARC's arc:pillory:v1 protocol. */
private data class Active(
    val playerId: String,
    val createdAt: Long,
    val id: String = UUID.randomUUID().toString(),
    val origin: String = "proxy",
    val destination: String = "spawn",
    val action: String = "ACTIVE",
    val actor: String = "CONSOLE",
    val language: String = "ru",
    val args: List<String> = emptyList(),
    val replyTo: String? = null,
    val available: Boolean = true,
    val transfer: Boolean = false,
    val message: String = "",
)

private object ActiveShape : JsonRootContract {
    private val fields = setOf("origin", "destination", "action", "playerId", "actor", "language", "args",
        "id", "createdAt", "replyTo", "available", "transfer", "message")
    private val shape = JsonObjectContract(fields, fields - "replyTo", mapOf("args" to JsonArrayContract(maxEntries = 0)))

    override fun validate(value: JsonElement) {
        shape.validate(value)
        val packet = value.asJsonObject
        require(packet["available"].asJsonPrimitive.isBoolean && packet["transfer"].asJsonPrimitive.isBoolean)
        require(packet["createdAt"].asJsonPrimitive.isNumber)
    }
}

private val activeCodec = BoundedJsonCodec(
    Gson(), Active::class.java, ActiveShape,
    JsonResourceBounds(1024, maxDepth = 2, maxContainerEntries = 13, maxTotalNodes = 16, maxStringCharacters = 64),
) { packet ->
    with(packet) {
        require(action == "ACTIVE" && actor == "CONSOLE" && language == "ru" && args.isEmpty() && message.isEmpty())
        require(createdAt > 0 && UUID.fromString(id).toString() == id && UUID.fromString(playerId).toString() == playerId)
        if (replyTo == null) {
            require(origin == "proxy" && destination == "spawn" && available && !transfer)
        } else {
            require(origin == "spawn" && destination == "proxy" && (available || !transfer))
            require(replyTo != id && UUID.fromString(replyTo).toString() == replyTo)
        }
    }
}

internal class PilloryStatusClient(
    redis: RedisOperations,
    private val timeouts: RedisRequestTimeoutScheduler = ArcTaskRedisRequestTimeoutScheduler,
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val channel = RedisRequestReplyChannel(
        redis = redis, channel = "arc:pillory:v1", codec = activeCodec,
        originAllowed = { it == "spawn" }, embeddedOrigin = Active::origin,
        requestId = Active::id, replyTo = Active::replyTo,
        replyAllowed = { request, reply, source ->
            source == request.destination && reply.replyTo == request.id && reply.playerId == request.playerId &&
                reply.createdAt == request.createdAt && clock() - request.createdAt in 0..DEADLINE_MS
        },
        timeoutMillis = DEADLINE_MS, timeoutScheduler = timeouts, maxPending = 128,
        onMessage = { _, _ -> },
    )
    private val workers = BoundedAsyncExecutor("proxyarc-pillory", threads = 2, capacity = 128)
    private val closed = CompletableFuture<Boolean?>()

    /** A null result leaves Velocity's existing route alone. Publication itself can block before request() returns. */
    fun active(player: UUID): CompletableFuture<Boolean?> {
        if (closed.isDone) return CompletableFuture.completedFuture(null)
        val answer = CompletableFuture<Boolean?>()
        val result = answer.applyToEither(closed) { it }
        val deadline = try {
            timeouts.schedule(DEADLINE_MS) { answer.complete(null) }
        } catch (_: RuntimeException) {
            answer.complete(null)
            return result
        }
        fun query() {
            workers.submit {
                if (result.isDone) return@submit
                channel.request(Active(player.toString(), clock())).whenComplete { reply, _ ->
                    answer.complete(if (reply is RedisRequestResult.Reply && reply.message.available) reply.message.transfer else null)
                }
                Unit
            }.exceptionally {
                answer.complete(null)
                Unit
            }
        }
        // Pub/Sub may lose a packet. Repeat only an unanswered read inside the original one-second budget.
        val retry = runCatching { timeouts.schedule(400L) { if (!result.isDone) query() } }.getOrNull()
        result.whenComplete { _, _ ->
            retry?.cancel()
            deadline.cancel()
        }
        query()
        return result
    }

    override fun close() {
        closed.complete(null)
        workers.close()
        channel.close()
    }
}
