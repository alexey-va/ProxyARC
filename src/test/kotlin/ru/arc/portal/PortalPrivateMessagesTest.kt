package ru.arc.portal

import com.google.gson.JsonParser
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.server.ServerInfo
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.slf4j.Logger
import ru.arc.core.TestTaskScheduler
import ru.arc.ignore.ProxyIgnores
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PortalPrivateMessagesTest : FreeSpec({
    "the exact claim and acknowledgement carry only the private contract" {
        var moderated: Pair<UUID, String?>? = null
        Fixture(restricted = { uuid, ip ->
            moderated = uuid to ip
            false
        }).use { f ->
            f.delivery.poll()
            val bytes = f.sent.get(5, TimeUnit.SECONDS)
            moderated shouldBe (SENDER_UUID to null)
            DataInputStream(bytes.inputStream()).use { input ->
                input.readUnsignedByte() shouldBe 1
                input.readUnsignedByte() shouldBe 1
                input.readLong() shouldBe MESSAGE_ID
                input.readLong() shouldBe NOW + 45_000
                UUID(input.readLong(), input.readLong()) shouldBe SENDER_UUID
                input.readUTF() shouldBe "Author"
                UUID(input.readLong(), input.readLong()) shouldBe RECIPIENT_UUID
                input.readUTF() shouldBe MESSAGE
                input.read() shouldBe -1
            }

            val receipt = decodePortalPrivateReceipt(receiptBytes())!!
            f.delivery.poll()
            f.claims.get() shouldBe 1
            f.delivery.acceptReceipt(mockk<ServerConnection>(), f.recipient, receipt)
            f.delivery.acceptReceipt(f.connection, f.recipient, receipt.copy(recipientUuid = SENDER_UUID))
            f.delivery.acceptReceipt(f.connection, f.recipient, receipt.copy(id = MESSAGE_ID + 1))
            f.acknowledged.isDone shouldBe false

            f.delivery.acceptReceipt(f.connection, f.recipient, receipt)
            f.delivery.acceptReceipt(f.connection, f.recipient, receipt)
            f.acknowledged.get(5, TimeUnit.SECONDS) shouldBe "delivered"
            f.acknowledgements.get() shouldBe 1
            f.sends.get() shouldBe 1
        }
    }

    "permission, moderation, exact online identity and backend isolation fail closed" {
        listOf<() -> Fixture>(
            { Fixture(permitted = { CompletableFuture.completedFuture(false) }) },
            { Fixture(permitted = { CompletableFuture.failedFuture(IllegalStateException()) }) },
            { Fixture(restricted = { _, _ -> true }) },
            { Fixture(restricted = { _, _ -> throw IllegalStateException() }) },
            { Fixture(backend = "unlisted-backend") },
            { Fixture(recipientName = "Recipient2") },
            { Fixture(recipientIsCurrent = false) },
            { Fixture(isolateRecipient = true) },
            { Fixture(isolateSender = true, onlineSender = true) },
        ).forEach { makeFixture ->
            makeFixture().use {
                it.delivery.poll()
                it.acknowledged.get(5, TimeUnit.SECONDS) shouldBe "unavailable"
                it.sends.get() shouldBe 0
            }
        }
        var moderated: Pair<UUID, String?>? = null
        Fixture(onlineSender = true, restricted = { uuid, ip ->
            moderated = uuid to ip
            true
        }).use { f ->
            f.delivery.poll()
            f.acknowledged.get(5, TimeUnit.SECONDS) shouldBe "unavailable"
            f.sends.get() shouldBe 0
            moderated shouldBe (SENDER_UUID to "192.0.2.13")
        }
    }

    "an ignore added during authorization blocks the launcher PM before dispatch to Paper" {
        val requested = CompletableFuture<Unit>()
        val permitted = CompletableFuture<Boolean>()
        Fixture(permitted = {
            requested.complete(Unit)
            permitted
        }).use { f ->
            ProxyIgnores.start(f.proxy, TestTaskScheduler())
            try {
                f.delivery.poll()
                requested.get(5, TimeUnit.SECONDS)
                val payload = ByteBuffer.allocate(18).put(1)
                    .putLong(SENDER_UUID.mostSignificantBits).putLong(SENDER_UUID.leastSignificantBits).put(1).array()
                ProxyIgnores.onPluginMessage(PluginMessageEvent(f.connection, f.recipient, ProxyIgnores.channel, payload))
                permitted.complete(true)
                f.acknowledged.get(5, TimeUnit.SECONDS) shouldBe "unavailable"
                f.sends.get() shouldBe 0
            } finally {
                ProxyIgnores.close()
            }
        }
    }

    "missing receipts expire and a retired generation cannot acknowledge on reload" {
        Fixture(body = batch(expiresAt = NOW + 100)).use { f ->
            f.delivery.poll()
            f.sent.get(5, TimeUnit.SECONDS)
            f.acknowledged.get(5, TimeUnit.SECONDS) shouldBe "unavailable"
            f.delivery.acceptReceipt(f.connection, f.recipient, decodePortalPrivateReceipt(receiptBytes())!!)
            f.sends.get() shouldBe 1
            f.acknowledgements.get() shouldBe 1
        }
        Fixture().use { f ->
            f.delivery.poll()
            f.sent.get(5, TimeUnit.SECONDS)
            f.delivery.close()
            f.delivery.acceptReceipt(f.connection, f.recipient, decodePortalPrivateReceipt(receiptBytes())!!)
            f.acknowledged.isDone shouldBe false
        }
    }

    "strict wire validation rejects ambiguous batch rows and malformed receipts" {
        val valid = batch()
        decodePortalPrivateBatch(valid).single().isLive(NOW) shouldBe true
        decodePortalPrivateBatch(batch(expiresAt = NOW)).single().isLive(NOW) shouldBe false
        decodePortalPrivateBatch(batch(expiresAt = NOW + 55_001)).single().isLive(NOW) shouldBe false
        listOf(
            valid + "{}",
            valid.replace(""""id":81""", """"id":"81""""),
            valid.replace(""""id":81""", """"id":81,"id":82"""),
            valid.replace(""""id":81""", """"id":81,"unknown":true"""),
            valid.replace(""""id":81""", """"id":81.5"""),
            valid.replace("Recipient", "_x"),
            valid.replace(MESSAGE, "x".repeat(301)),
            valid.replace(MESSAGE, "line\\nline"),
            valid.replace(MESSAGE, "\\ud800"),
            valid.replace("]}", ",${valid.substringAfter('[').substringBeforeLast(']')}]}")
        ).forEach { invalid -> shouldThrowAny { decodePortalPrivateBatch(invalid) } }

        val receipt = receiptBytes()
        decodePortalPrivateReceipt(receipt + 0) shouldBe null
        decodePortalPrivateReceipt(receipt.copyOf(26)) shouldBe null
        decodePortalPrivateReceipt(receiptBytes(2)) shouldBe null
    }

    "the owned channel is consumed even with a disabled bridge and a client source" {
        val source = mockk<Player>()
        val target = mockk<ServerConnection>()
        val event = PluginMessageEvent(source, target, PORTAL_PRIVATE_CHANNEL, byteArrayOf())
        PortalBridgeModule.onPluginMessage(event)
        event.result.isAllowed shouldBe false
    }
})

private const val NOW = 1_800_000_000_000L
private const val MESSAGE_ID = 81L
private const val MESSAGE = "<gold>Привет, 🐈"
private val SENDER_UUID = UUID.fromString("01234567-89ab-4cde-8f01-23456789abcd")
private val RECIPIENT_UUID = UUID.fromString("fedcba98-7654-4321-9012-3456789abcde")

private fun batch(expiresAt: Long = NOW + 45_000) =
    """{"messages":[{"id":81,"senderUuid":"$SENDER_UUID","senderName":"Author","recipient":"Recipient","content":"$MESSAGE","expiresAt":$expiresAt}]}"""

private fun receiptBytes(state: Byte = 1): ByteArray =
    ByteBuffer.allocate(27).put(1).put(2).putLong(MESSAGE_ID)
        .putLong(RECIPIENT_UUID.mostSignificantBits).putLong(RECIPIENT_UUID.leastSignificantBits).put(state).array()

private class Fixture(
    body: String = batch(),
    backend: String = "survival",
    recipientName: String = "Recipient",
    recipientIsCurrent: Boolean = true,
    onlineSender: Boolean = false,
    isolateRecipient: Boolean = false,
    isolateSender: Boolean = false,
    permitted: (UUID) -> CompletableFuture<Boolean> = { CompletableFuture.completedFuture(true) },
    restricted: (UUID, String?) -> Boolean = { _, _ -> false },
) : AutoCloseable {
    val sent = CompletableFuture<ByteArray>()
    val acknowledged = CompletableFuture<String>()
    val claims = AtomicInteger()
    val sends = AtomicInteger()
    val acknowledgements = AtomicInteger()
    val recipient = mockk<Player>()
    val connection = mockk<ServerConnection>()
    private val sender = mockk<Player>()
    val proxy = mockk<ProxyServer>()
    private val logger = mockk<Logger>(relaxed = true)
    private val config = TestPortalBridgeConfig()
    private val bridge = PortalBridgeService(
        config = config,
        logger = logger,
        transport = PortalHttpTransport { _, _, _, _ -> error("Private traffic entered the public publisher") },
        responseTransport = PortalHttpResponseTransport { endpoint, token, timeout, maxBytes, json ->
            token shouldBe config.bridgeToken
            timeout shouldBe config.requestTimeoutMillis
            val request = JsonParser.parseString(json).asJsonObject
            when (endpoint.path) {
                "/api/v1/integrations/chat/private/claim" -> {
                    request.keySet() shouldBe setOf("limit")
                    request["limit"].asInt shouldBe PORTAL_PRIVATE_CLAIM_LIMIT
                    maxBytes shouldBe MAX_PORTAL_PRIVATE_BODY_BYTES
                    claims.incrementAndGet()
                    CompletableFuture.completedFuture(PortalHttpResponse(200, body))
                }
                "/api/v1/integrations/chat/private/$MESSAGE_ID/ack" -> {
                    request.keySet() shouldBe setOf("state")
                    acknowledgements.incrementAndGet()
                    acknowledged.complete(request["state"].asString)
                    CompletableFuture.completedFuture(PortalHttpResponse(204, ""))
                }
                else -> error("Unexpected Portal endpoint")
            }
        },
    )
    val delivery = PortalPrivateMessages(
        bridge, proxy, logger, clock = { NOW },
        isIsolated = { it === recipient && isolateRecipient || it === sender && isolateSender },
        hasPermission = { uuid ->
            uuid shouldBe SENDER_UUID
            permitted(uuid)
        },
        isRestricted = restricted,
    )

    init {
        every { recipient.uniqueId } returns RECIPIENT_UUID
        every { recipient.username } returns recipientName
        every { recipient.isActive } returns true
        every { recipient.currentServer } returns Optional.of(connection)
        every { connection.player } returns recipient
        every { connection.serverInfo } returns ServerInfo(backend, InetSocketAddress("127.0.0.1", 25_565))
        every { connection.sendPluginMessage(PORTAL_PRIVATE_CHANNEL, any<ByteArray>()) } answers {
            sends.incrementAndGet()
            sent.complete(secondArg())
            true
        }
        every { sender.uniqueId } returns SENDER_UUID
        every { sender.isActive } returns true
        every { sender.remoteAddress } returns InetSocketAddress("192.0.2.13", 25_565)
        every { proxy.getPlayer("Recipient") } returns Optional.of(recipient)
        every { proxy.getPlayer(RECIPIENT_UUID) } returns Optional.ofNullable(recipient.takeIf { recipientIsCurrent })
        every { proxy.getPlayer(SENDER_UUID) } returns Optional.ofNullable(sender.takeIf { onlineSender })
    }

    override fun close() {
        delivery.close()
        bridge.close()
    }
}
