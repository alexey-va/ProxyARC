package ru.arc.portal

import com.google.gson.Gson
import org.slf4j.Logger
import ru.arc.Common
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class PortalChatSource {
    MINECRAFT,
    DISCORD,
    TELEGRAM,
}

enum class PortalChatChannel {
    GAME,
    COMMUNITY,
}

data class PortalChatMessage(
    val sourceEventId: String,
    val source: PortalChatSource,
    val channel: PortalChatChannel,
    val authorUuid: UUID?,
    val authorName: String,
    val content: String,
    val createdAt: Long,
    val authorSkinHash: String? = null,
)

data class PortalPresencePlayer(
    val minecraftUuid: UUID,
    val minecraftName: String,
    val server: String?,
)

enum class PortalIdentityProvider {
    DISCORD,
    TELEGRAM,
}

data class PortalExternalIdentity(
    val providerUserId: String,
    val minecraftUuid: UUID,
    val minecraftName: String,
    val linkedAt: Long,
    val updatedAt: Long,
)

data class PortalOutboundChatMessage(
    val id: Long,
    val sourceEventId: String,
    val channel: PortalChatChannel,
    val authorUuid: UUID,
    val authorName: String,
    val content: String,
    val createdAt: Long,
)

enum class PortalOutboundPollStart {
    STARTED,
    ALREADY_RUNNING,
    CLOSED,
    FAILED_TO_START,
}

private const val MAX_OUTBOUND_RESPONSE_BYTES = 64 * 1024

internal fun interface PortalHttpTransport {
    fun post(
        endpoint: URI,
        bearerToken: String,
        jsonBody: String,
        timeoutMillis: Long,
    ): CompletionStage<Int>
}

internal class JdkPortalHttpTransport(
    connectTimeoutMillis: Long,
) : PortalHttpTransport {
    private val client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(connectTimeoutMillis))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    override fun post(
        endpoint: URI,
        bearerToken: String,
        jsonBody: String,
        timeoutMillis: Long,
    ): CompletionStage<Int> {
        val request =
            HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofMillis(timeoutMillis))
                .header("Authorization", "Bearer $bearerToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build()
        return client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
            .thenApply(HttpResponse<Void>::statusCode)
    }
}

internal data class PortalHttpResponse(
    val statusCode: Int,
    val body: String,
)

internal fun interface PortalHttpResponseTransport {
    fun request(
        endpoint: URI,
        bearerToken: String,
        timeoutMillis: Long,
        maxResponseBytes: Int,
        jsonBody: String?,
    ): CompletionStage<PortalHttpResponse>
}

internal class JdkPortalHttpResponseTransport(
    connectTimeoutMillis: Long,
) : PortalHttpResponseTransport {
    private val client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(connectTimeoutMillis))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    override fun request(
        endpoint: URI,
        bearerToken: String,
        timeoutMillis: Long,
        maxResponseBytes: Int,
        jsonBody: String?,
    ): CompletionStage<PortalHttpResponse> {
        val builder =
            HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofMillis(timeoutMillis))
                .header("Authorization", "Bearer $bearerToken")
                .header("Accept", "application/json")
        if (jsonBody == null) {
            val body = HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofString(), maxResponseBytes.toLong())
            return client.sendAsync(builder.GET().build(), body)
                .thenApply { response -> PortalHttpResponse(response.statusCode(), response.body()) }
        }

        val request = builder.header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
            .build()
        val body = HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), maxResponseBytes.toLong())
        val response = client.sendAsync(request, body)
        return response.thenApply {
            val decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(it.body())).toString()
            PortalHttpResponse(it.statusCode(), decoded)
        }.orTimeout(timeoutMillis, TimeUnit.MILLISECONDS).whenComplete { _, error ->
            if (error is TimeoutException) response.cancel(true)
        }
    }
}

/**
 * Bounded publisher into the portal plus a non-overlapping durable-outbox
 * drainer from the portal. Existing chat gameplay never waits for HTTP.
 */
class PortalBridgeService internal constructor(
    private val config: PortalBridgeConfig,
    private val logger: Logger,
    private val transport: PortalHttpTransport = JdkPortalHttpTransport(config.connectTimeoutMillis),
    private val responseTransport: PortalHttpResponseTransport = JdkPortalHttpResponseTransport(config.connectTimeoutMillis),
    private val gson: Gson = Common.gson,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val inFlight = AtomicInteger(0)
    private val lastWarningAt = AtomicLong(0)
    private val outboundPollInFlight = AtomicBoolean(false)
    private val identityInFlight = ConcurrentHashMap.newKeySet<PortalIdentityProvider>()

    init {
        config.validate()
    }

    fun publishChat(message: PortalChatMessage): Boolean {
        if (message.authorName.isBlank() || message.content.isBlank()) return false
        val payload =
            buildMap {
                put("sourceEventId", message.sourceEventId.take(128))
                put("source", message.source.name.lowercase())
                put("channel", message.channel.name.lowercase())
                put("authorUuid", message.authorUuid?.toString())
                put("authorName", message.authorName.take(64))
                put("content", message.content.take(500))
                put("createdAt", message.createdAt)
                message.authorSkinHash?.takeIf {
                    message.source == PortalChatSource.MINECRAFT && message.authorUuid != null &&
                        MINECRAFT_TEXTURE_HASH.matches(it)
                }?.let { put("authorSkinHash", it) }
            }
        return publish("/api/v1/integrations/chat", payload)
    }

    fun publishPresence(
        capturedAt: Long,
        players: Collection<PortalPresencePlayer>,
    ): Boolean {
        val payload =
            mapOf(
                "capturedAt" to capturedAt,
                "players" to
                    players.take(500).map { player ->
                        mapOf(
                            "minecraftUuid" to player.minecraftUuid.toString(),
                            "minecraftName" to player.minecraftName,
                            "server" to player.server,
                        )
                    },
            )
        return publish("/api/v1/integrations/presence", payload)
    }

    fun publishIdentitySnapshot(
        provider: PortalIdentityProvider,
        capturedAt: Long,
        identities: Collection<PortalExternalIdentity>,
    ): Boolean = publishIdentitySnapshot(provider, capturedAt, PortalIdentitySnapshot(identities), null)

    /** One exchange per provider, including the durable import. The next ordinary snapshot confirms it. */
    internal fun publishIdentitySnapshot(
        provider: PortalIdentityProvider,
        capturedAt: Long,
        snapshot: PortalIdentitySnapshot,
        acceptSignups: ((PortalSignupBatch) -> PortalSignupResult?)?,
    ): Boolean {
        if (snapshot.identities.size > MAX_PORTAL_IDENTITIES) {
            warnDegraded(IDENTITIES_PATH, "snapshot-too-large")
            return false
        }
        val payload = buildMap {
            put("provider", provider.name.lowercase())
            put("capturedAt", capturedAt)
            put("identities", snapshot.identities)
            if (acceptSignups != null) {
                put("acceptSignups", true)
                snapshot.signupRevocations.takeIf { it.isNotEmpty() }?.let { put("signupRevocations", it) }
            }
        }
        if (acceptSignups == null) return publish(IDENTITIES_PATH, payload)
        if (!identityInFlight.add(provider)) return false
        val exchange = startPublish(IDENTITIES_PATH) {
            postWithResponse(IDENTITIES_PATH, payload, MAX_SIGNUP_RESPONSE_BYTES).thenApply { response ->
                if (response.statusCode in 200..299 && !closed.get()) {
                    receiveSignups(provider, response.body, snapshot.receipts, acceptSignups)
                }
                response.statusCode
            }
        }
        if (exchange == null) identityInFlight.remove(provider)
        else exchange.whenComplete { _, _ -> identityInFlight.remove(provider) }
        return exchange != null
    }

    private fun receiveSignups(
        provider: PortalIdentityProvider,
        body: String,
        sent: List<PortalSignupReceipt>,
        accept: (PortalSignupBatch) -> PortalSignupResult?,
    ) {
        val signups = try {
            decodePortalSignups(provider, body) ?: return
        } catch (_: Exception) {
            warnDegraded(IDENTITIES_PATH, "$provider-invalid-response")
            return
        }
        if (signups.isEmpty() && sent.isEmpty()) return
        // Runs on an HTTP completion worker or the async snapshot task. Shutdown drains an accepted write.
        val result = synchronized(this) {
            if (closed.get()) return
            accept(PortalSignupBatch(signups, sent))
        }
        when {
            result == null -> warnDegraded(IDENTITIES_PATH, "$provider-import-unavailable")
            result.deferred > 0 -> warnDegraded(IDENTITIES_PATH, "$provider-signup-capacity")
            result.conflicts > 0 -> warnDegraded(IDENTITIES_PATH, "$provider-signup-conflict")
        }
    }

    /**
     * Starts one bounded outbox pull. Delivery and acknowledgement complete on
     * HTTP completion threads; another poll cannot overlap this lifecycle.
     * A delivered row is acknowledged only after the local sinks accepted it.
     */
    fun pollOutboundChat(deliver: (PortalOutboundChatMessage) -> Boolean): PortalOutboundPollStart {
        if (closed.get()) return PortalOutboundPollStart.CLOSED
        if (!outboundPollInFlight.compareAndSet(false, true)) {
            return PortalOutboundPollStart.ALREADY_RUNNING
        }
        val request =
            try {
                responseTransport.request(
                    endpoint = URI.create(config.baseUrl + OUTBOUND_PATH),
                    bearerToken = config.bridgeToken,
                    timeoutMillis = config.requestTimeoutMillis,
                    maxResponseBytes = MAX_OUTBOUND_RESPONSE_BYTES,
                    jsonBody = null,
                )
        } catch (error: Exception) {
            outboundPollInFlight.set(false)
            warnDegraded(OUTBOUND_PATH, error.javaClass.simpleName)
            return PortalOutboundPollStart.FAILED_TO_START
        }
        request.whenComplete { response, error ->
            when {
                error != null -> {
                    outboundPollInFlight.set(false)
                    warnDegraded(OUTBOUND_PATH, error.javaClass.simpleName)
                }
                closed.get() -> outboundPollInFlight.set(false)
                response.statusCode !in 200..299 -> {
                    outboundPollInFlight.set(false)
                    warnDegraded(OUTBOUND_PATH, "http-${response.statusCode}")
                }
                else -> handleOutboundBatch(response.body, deliver)
            }
        }
        return PortalOutboundPollStart.STARTED
    }

    /** These skin outbox calls run only on the single bounded skin worker. */
    internal fun readSkinOutbox(revision: UUID? = null, recent: Boolean = false): PortalHttpResponse {
        val path = when {
            revision != null -> "$SKIN_OUTBOUND_PATH/$revision"
            recent -> "$SKIN_OUTBOUND_PATH?refresh=recent"
            else -> SKIN_OUTBOUND_PATH
        }
        return responseTransport.request(
            endpoint = URI.create(config.baseUrl + path),
            bearerToken = config.bridgeToken,
            timeoutMillis = config.requestTimeoutMillis,
            maxResponseBytes = if (revision == null) MAX_SKIN_OUTBOX_RESPONSE_BYTES else 1024,
            jsonBody = null,
        ).toCompletableFuture().get(config.requestTimeoutMillis, TimeUnit.MILLISECONDS)
    }

    internal fun acknowledgeSkin(revision: UUID, outcome: PortalSkinAck): Int =
        transport.post(
            endpoint = URI.create(config.baseUrl + "$SKIN_OUTBOUND_PATH/$revision/ack"),
            bearerToken = config.bridgeToken,
            jsonBody = gson.toJson(outcome.payload()),
            timeoutMillis = config.requestTimeoutMillis,
        ).toCompletableFuture().get(config.requestTimeoutMillis, TimeUnit.MILLISECONDS)

    internal fun publishSkinSelections(selections: List<PortalSkinSelection>): Int =
        transport.post(
            endpoint = URI.create(config.baseUrl + "/api/v1/integrations/skins/current"),
            bearerToken = config.bridgeToken,
            jsonBody = gson.toJson(mapOf("selections" to selections.map { it.payload() })),
            timeoutMillis = config.requestTimeoutMillis,
        ).toCompletableFuture().get(config.requestTimeoutMillis, TimeUnit.MILLISECONDS)

    internal fun claimPrivateMessages(): CompletableFuture<PortalHttpResponse> =
        postWithResponse("$PRIVATE_CHAT_PATH/claim", mapOf("limit" to PORTAL_PRIVATE_CLAIM_LIMIT), MAX_PORTAL_PRIVATE_BODY_BYTES)

    internal fun acknowledgePrivateMessage(id: Long, state: PortalPrivateMessageState): CompletableFuture<PortalHttpResponse> =
        postWithResponse("$PRIVATE_CHAT_PATH/$id/ack", mapOf("state" to state.wireValue), 1024)

    private fun postWithResponse(path: String, payload: Any, maxResponseBytes: Int): CompletableFuture<PortalHttpResponse> {
        if (closed.get()) return CompletableFuture.failedFuture(IllegalStateException("Portal bridge is closed"))
        return responseTransport.request(
            endpoint = URI.create(config.baseUrl + path),
            bearerToken = config.bridgeToken,
            timeoutMillis = config.requestTimeoutMillis,
            maxResponseBytes = maxResponseBytes,
            jsonBody = gson.toJson(payload),
        ).toCompletableFuture()
    }

    internal fun inFlightCount(): Int = inFlight.get()

    @Synchronized
    override fun close() {
        closed.set(true)
    }

    private fun handleOutboundBatch(
        body: String,
        deliver: (PortalOutboundChatMessage) -> Boolean,
    ) {
        val messages =
            try {
                require(body.toByteArray(StandardCharsets.UTF_8).size <= MAX_OUTBOUND_RESPONSE_BYTES) {
                    "response-too-large"
                }
                val batch = gson.fromJson(body, PortalOutboundChatBatch::class.java)
                require(batch.messages.size <= MAX_OUTBOUND_MESSAGES) { "too-many-messages" }
                batch.messages.map(PortalOutboundChatWireMessage::validated)
            } catch (error: Exception) {
                outboundPollInFlight.set(false)
                warnDegraded(OUTBOUND_PATH, "invalid-response")
                return
            }
        val acknowledgements = mutableListOf<CompletableFuture<*>>()
        for (message in messages) {
            if (closed.get()) break
            val accepted = runCatching { deliver(message) }.getOrDefault(false)
            if (!accepted) {
                warnDegraded(OUTBOUND_PATH, "delivery-unavailable")
                continue
            }
            val acknowledgement =
                try {
                    transport.post(
                        endpoint = URI.create(config.baseUrl + "$OUTBOUND_PATH/${message.id}/ack"),
                        bearerToken = config.bridgeToken,
                        jsonBody = "{}",
                        timeoutMillis = config.requestTimeoutMillis,
                    ).toCompletableFuture()
                } catch (error: Exception) {
                    warnDegraded(OUTBOUND_PATH, error.javaClass.simpleName)
                    continue
                }
            acknowledgements +=
                acknowledgement.whenComplete { status, error ->
                    when {
                        error != null -> warnDegraded(OUTBOUND_PATH, error.javaClass.simpleName)
                        status !in 200..299 -> warnDegraded(OUTBOUND_PATH, "ack-http-$status")
                    }
                }
        }
        if (acknowledgements.isEmpty()) {
            outboundPollInFlight.set(false)
            return
        }
        CompletableFuture.allOf(*acknowledgements.toTypedArray()).whenComplete { _, _ ->
            outboundPollInFlight.set(false)
        }
    }

    private fun publish(
        path: String,
        payload: Any,
    ): Boolean = startPublish(path) {
        transport.post(
            endpoint = URI.create(config.baseUrl + path),
            bearerToken = config.bridgeToken,
            jsonBody = gson.toJson(payload),
            timeoutMillis = config.requestTimeoutMillis,
        )
    } != null

    private fun startPublish(path: String, send: () -> CompletionStage<Int>): CompletionStage<Int>? {
        if (closed.get()) return null
        val active = inFlight.incrementAndGet()
        if (active > config.maxInFlight) {
            inFlight.decrementAndGet()
            warnDegraded(path, "saturated")
            return null
        }

        val request =
            try {
                send()
            } catch (error: Exception) {
                inFlight.decrementAndGet()
                warnDegraded(path, error.javaClass.simpleName)
                return null
            }

        return request.whenComplete { status, error ->
            inFlight.decrementAndGet()
            when {
                error != null ->
                    warnDegraded(path, error.javaClass.simpleName)
                status !in 200..299 ->
                    warnDegraded(path, "http-$status")
            }
        }
    }

    private fun warnDegraded(
        path: String,
        reason: String,
    ) {
        val now = System.currentTimeMillis()
        val previous = lastWarningAt.get()
        if (now - previous < 30_000 || !lastWarningAt.compareAndSet(previous, now)) return
        logger.warn("Portal bridge degraded endpoint={} reason={}", path, reason)
    }

    private data class PortalOutboundChatBatch(
        val messages: List<PortalOutboundChatWireMessage> = emptyList(),
    )

    private data class PortalOutboundChatWireMessage(
        val id: Long = 0,
        val sourceEventId: String = "",
        val channel: String = "",
        val authorUuid: String = "",
        val authorName: String = "",
        val content: String = "",
        val createdAt: Long = 0,
    ) {
        fun validated(): PortalOutboundChatMessage {
            require(id > 0)
            require(sourceEventId.isNotBlank() && sourceEventId.length <= 128)
            val parsedChannel = PortalChatChannel.valueOf(channel.uppercase())
            val parsedUuid = UUID.fromString(authorUuid)
            require(PLAYER_NAME.matches(authorName))
            require(content.isNotBlank() && content.length <= 300)
            require(content.none { it == '\n' || it == '\r' || it.code < 0x20 || it.code == 0x7f })
            require(createdAt > 0)
            return PortalOutboundChatMessage(
                id = id,
                sourceEventId = sourceEventId,
                channel = parsedChannel,
                authorUuid = parsedUuid,
                authorName = authorName,
                content = content,
                createdAt = createdAt,
            )
        }
    }

    private companion object {
        const val IDENTITIES_PATH = "/api/v1/integrations/identities"
        const val OUTBOUND_PATH = "/api/v1/integrations/chat/outbox"
        const val SKIN_OUTBOUND_PATH = "/api/v1/integrations/skins/outbox"
        const val MAX_OUTBOUND_MESSAGES = 50
        val PLAYER_NAME = Regex("^[A-Za-z0-9_]{3,16}$")
    }
}
