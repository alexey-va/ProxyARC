package ru.arc.portal

import com.google.gson.JsonObject
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier
import ru.arc.Common
import ru.arc.network.NetworkPlayerName
import ru.arc.network.NetworkPlayerNamePolicy
import ru.arc.redis.safety.BoundedJsonCodec
import ru.arc.redis.safety.JsonArrayContract
import ru.arc.redis.safety.JsonObjectContract
import ru.arc.redis.safety.JsonResourceBounds
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.UUID

internal const val PRIVATE_CHAT_PATH = "/api/v1/integrations/chat/private"
internal const val PORTAL_PRIVATE_CLAIM_LIMIT = 4
internal const val MAX_PORTAL_PRIVATE_BODY_BYTES = 16 * 1024
internal val PORTAL_PRIVATE_CHANNEL: MinecraftChannelIdentifier = MinecraftChannelIdentifier.from("arc:launcher_pm")

internal enum class PortalPrivateMessageState(val wireValue: String) {
    DELIVERED("delivered"),
    UNAVAILABLE("unavailable"),
}

internal class PortalPrivateMessage(
    val id: Long,
    val senderUuid: UUID,
    val senderName: NetworkPlayerName,
    val recipient: NetworkPlayerName,
    val content: String,
    val expiresAt: Long,
) {
    fun isLive(now: Long): Boolean = expiresAt - now in 1..55_000

    fun encode(recipientUuid: UUID): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(PROTOCOL_VERSION)
            out.writeByte(REQUEST_FRAME)
            out.writeLong(id)
            out.writeLong(expiresAt)
            out.writeLong(senderUuid.mostSignificantBits)
            out.writeLong(senderUuid.leastSignificantBits)
            out.writeUTF(senderName.value)
            out.writeLong(recipientUuid.mostSignificantBits)
            out.writeLong(recipientUuid.leastSignificantBits)
            out.writeUTF(content)
        }
        return bytes.toByteArray()
    }
}

internal data class PortalPrivateReceipt(val id: Long, val recipientUuid: UUID, val state: PortalPrivateMessageState)

internal fun decodePortalPrivateReceipt(bytes: ByteArray): PortalPrivateReceipt? {
    if (bytes.size != RECEIPT_BYTES) return null
    val buffer = ByteBuffer.wrap(bytes)
    if (buffer.get().toInt() != PROTOCOL_VERSION || buffer.get().toInt() != RECEIPT_FRAME) return null
    val id = buffer.long
    if (id !in 1..MAX_SAFE_WIRE_INTEGER) return null
    val recipientUuid = UUID(buffer.long, buffer.long)
    val state = when (buffer.get().toInt()) {
        0 -> PortalPrivateMessageState.UNAVAILABLE
        1 -> PortalPrivateMessageState.DELIVERED
        else -> return null
    }
    return PortalPrivateReceipt(id, recipientUuid, state)
}

internal fun decodePortalPrivateBatch(body: String): List<PortalPrivateMessage> {
    require(body.toByteArray(Charsets.UTF_8).size <= MAX_PORTAL_PRIVATE_BODY_BYTES)
    val ids = mutableSetOf<Long>()
    return batchCodec.decode(body).getAsJsonArray("messages").map { entry ->
        val row = entry.asJsonObject
        val id = row.positiveInteger("id")
        require(ids.add(id))
        val uuid = row.portalString("senderUuid")
        val senderUuid = UUID.fromString(uuid)
        require(senderUuid.toString().equals(uuid, ignoreCase = true))
        val content = row.portalString("content")
        require(content.isNotBlank() && content.none { it.isISOControl() || it == '\u2028' || it == '\u2029' })
        require(content.codePoints().noneMatch { it in 0xD800..0xDFFF })
        PortalPrivateMessage(
            id = id,
            senderUuid = senderUuid,
            senderName = portalPlayerName(row.portalString("senderName")),
            recipient = portalPlayerName(row.portalString("recipient")),
            content = content,
            expiresAt = row.positiveInteger("expiresAt"),
        )
    }
}

internal fun JsonObject.portalString(field: String): String =
    getAsJsonPrimitive(field).also { require(it.isString) }.asString

internal fun JsonObject.positiveInteger(field: String): Long =
    getAsJsonPrimitive(field).also { require(it.isNumber) }.asBigDecimal.longValueExact()
        .also { require(it in 1..MAX_SAFE_WIRE_INTEGER) }

internal fun portalPlayerName(value: String): NetworkPlayerName {
    require(value.length >= 3)
    return NetworkPlayerName.of(value, javaNamePolicy)
}

private const val PROTOCOL_VERSION = 1
private const val REQUEST_FRAME = 1
private const val RECEIPT_FRAME = 2
private const val RECEIPT_BYTES = 27
internal const val MAX_SAFE_WIRE_INTEGER = 9_007_199_254_740_991L
private val javaNamePolicy = NetworkPlayerNamePolicy(bedrockPrefixes = emptySet())
private val batchCodec = BoundedJsonCodec(
    Common.gson,
    JsonObject::class.java,
    JsonObjectContract(
        setOf("messages"),
        fieldContracts = mapOf(
            "messages" to JsonArrayContract(
                maxEntries = PORTAL_PRIVATE_CLAIM_LIMIT,
                elementContract = JsonObjectContract(setOf("id", "senderUuid", "senderName", "recipient", "content", "expiresAt")),
            ),
        ),
    ),
    JsonResourceBounds(
        maxCharacters = MAX_PORTAL_PRIVATE_BODY_BYTES,
        maxDepth = 4,
        maxContainerEntries = 6,
        maxTotalNodes = 2 + PORTAL_PRIVATE_CLAIM_LIMIT * 7,
        maxStringCharacters = 300,
    ),
) {}
