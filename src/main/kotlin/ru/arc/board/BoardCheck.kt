package ru.arc.board

import com.google.gson.Gson
import ru.arc.redis.RedisOperations
import ru.arc.redis.network.RedisRequestReplyChannel
import ru.arc.redis.safety.BoundedJsonCodec
import ru.arc.redis.safety.JsonObjectContract
import ru.arc.redis.safety.JsonResourceBounds
import java.util.UUID

/** ARC ↔ ProxyARC v1. Replies never echo unpublished text. */
internal data class BoardCheck(val id: String, val text: String? = null, val replyTo: String? = null, val verdict: String? = null) {
    fun validate() {
        require(UUID.fromString(id).toString() == id)
        if (replyTo == null) require(verdict == null && !text.isNullOrBlank() && text.length <= 281)
        else require(text == null && replyTo == id && verdict in setOf("OK", "BAD", "UNAVAILABLE"))
    }

    companion object {
        fun channel(redis: RedisOperations, proxy: Boolean, receive: (BoardCheck) -> Unit) =
            RedisRequestReplyChannel(
                redis = redis, channel = "arc.board.moderation.v1",
                codec = BoundedJsonCodec(
                    Gson(), BoardCheck::class.java,
                    JsonObjectContract(allowedFields = setOf("id", "text", "replyTo", "verdict"), requiredFields = setOf("id")),
                    JsonResourceBounds(maxCharacters = 2048, maxDepth = 3, maxContainerEntries = 4,
                        maxTotalNodes = 10, maxStringCharacters = 281),
                ) { it.validate() },
                originAllowed = { if (proxy) it.lowercase() in setOf("spawn", "survival", "parkour") else it.equals("proxy", true) },
                requestId = BoardCheck::id, replyTo = BoardCheck::replyTo,
                replyAllowed = { request, reply, origin ->
                    !proxy && origin.equals("proxy", true) && request.id == reply.id && reply.replyTo == request.id
                },
                timeoutMillis = 18_000L, maxPending = 16,
                onMessage = { message, _ -> if (proxy) receive(message) },
            )
    }
}
