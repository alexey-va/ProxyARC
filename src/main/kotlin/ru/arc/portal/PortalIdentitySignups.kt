package ru.arc.portal

import com.google.gson.JsonObject
import ru.arc.Common
import ru.arc.discord.DiscordVerificationConfig
import ru.arc.redis.safety.BoundedJsonCodec
import ru.arc.redis.safety.JsonArrayContract
import ru.arc.redis.safety.JsonObjectContract
import ru.arc.redis.safety.JsonResourceBounds
import java.util.UUID

internal const val MAX_SIGNUP_RESPONSE_BYTES = 16 * 1024
internal const val MAX_PORTAL_IDENTITIES = 10_000
private const val MAX_SIGNUPS = 32

internal data class PortalIdentitySnapshot(
    val identities: Collection<PortalExternalIdentity>,
    val receipts: List<PortalSignupReceipt> = emptyList(),
) {
    val signupRevocations get() = receipts.filter { it.unlinkedAt > 0 }
}

/** Until the next applied snapshot the website may replay this exact pair, even after an unlink. */
internal data class PortalSignupReceipt(
    val providerUserId: String,
    val minecraftUuid: String,
    val unlinkedAt: Long = 0,
) {
    fun matches(signup: PortalExternalIdentity): Boolean =
        providerUserId == signup.providerUserId && minecraftUuid == signup.minecraftUuid.toString()
}

internal fun MutableList<PortalSignupReceipt>.recordUnlink(uuid: String, userId: String, now: Long) {
    val index = indexOfFirst { it.minecraftUuid == uuid && it.providerUserId == userId }
    if (index >= 0) this[index] = this[index].copy(unlinkedAt = now)
}

internal fun List<PortalSignupReceipt>.validateReceipts(provider: PortalIdentityProvider) {
    require(size <= MAX_SIGNUPS)
    for (receipt in this) {
        validateProviderId(provider, receipt.providerUserId)
        require(UUID.fromString(receipt.minecraftUuid).toString() == receipt.minecraftUuid && receipt.unlinkedAt >= 0)
    }
}

internal data class PortalSignupResult(
    val added: Int,
    val conflicts: Int,
    val changed: Boolean = added > 0,
    val deferred: Int = 0,
)

/** Apply the validated, unique batch under the bot store's ordinary verification lock. */
internal class PortalSignupBatch(
    val signups: List<PortalExternalIdentity>,
    private val sent: List<PortalSignupReceipt> = emptyList(),
) {
    fun apply(
        links: List<PortalExternalIdentity>,
        receipts: MutableList<PortalSignupReceipt>,
        now: Long,
        revokedAt: (PortalExternalIdentity) -> Long?,
        insert: (PortalExternalIdentity) -> Unit,
    ): PortalSignupResult {
        var changed = receipts.removeIf { it in sent && signups.none(it::matches) }
        var added = 0
        var conflicts = 0
        var deferred = 0
        for (signup in signups) {
            val receipt = receipts.firstOrNull { it.matches(signup) }
            if (receipt != null) {
                if (receipt.unlinkedAt > 0) conflicts++
                continue
            }
            if (receipts.size >= MAX_SIGNUPS) {
                deferred++
                continue
            }
            val owner = links.firstOrNull {
                it.minecraftUuid == signup.minecraftUuid || it.providerUserId == signup.providerUserId
            }
            val samePair = owner?.minecraftUuid == signup.minecraftUuid && owner.providerUserId == signup.providerUserId
            var unlinkedAt = 0L
            if (!samePair) {
                val revoked = revokedAt(signup)
                when {
                    revoked != null || owner != null || links.any { it.minecraftName.equals(signup.minecraftName, true) } -> {
                        // Cancel only the offered pair. No local link is removed or transferred.
                        unlinkedAt = revoked ?: now
                        conflicts++
                    }
                    links.size + added >= MAX_PORTAL_IDENTITIES -> {
                        deferred++
                        continue
                    }
                    else -> {
                        insert(signup)
                        added++
                    }
                }
            }
            // A matching /verify may have raced the snapshot. Its next unlink must also reach the site.
            receipts += PortalSignupReceipt(signup.providerUserId, signup.minecraftUuid.toString(), unlinkedAt)
            changed = true
        }
        return PortalSignupResult(added, conflicts, changed, deferred)
    }
}

private fun validateProviderId(provider: PortalIdentityProvider, userId: String) {
    when (provider) {
        PortalIdentityProvider.DISCORD ->
            require(DiscordVerificationConfig.validSnowflake(userId) && userId.toULongOrNull()?.toString() == userId)
        PortalIdentityProvider.TELEGRAM -> {
            val value = userId.toLong()
            require(value in 1..MAX_SAFE_WIRE_INTEGER && value.toString() == userId)
        }
    }
}

/** A successful response from an older portal has only the applied flag. */
internal fun decodePortalSignups(
    provider: PortalIdentityProvider,
    body: String,
    now: Long = System.currentTimeMillis(),
): List<PortalExternalIdentity>? {
    require(body.toByteArray(Charsets.UTF_8).size <= MAX_SIGNUP_RESPONSE_BYTES)
    val response = signupCodec.decode(body)
    val applied = response.getAsJsonPrimitive("applied")
    require(applied.isBoolean)
    if (!applied.asBoolean || !response.has("signups")) return null
    val users = mutableSetOf<String>()
    val players = mutableSetOf<String>()
    return response.getAsJsonArray("signups").map { entry ->
        val row = entry.asJsonObject
        val userId = row.portalString("providerUserId")
        validateProviderId(provider, userId)
        val name = portalPlayerName(row.portalString("minecraftName")).value
        val uuid = UUID.nameUUIDFromBytes("OfflinePlayer:$name".toByteArray(Charsets.UTF_8))
        require(uuid.toString() == row.portalString("minecraftUuid"))
        require(users.add(userId) && players.add(name.lowercase()))
        val linkedAt = row.positiveInteger("linkedAt")
        val updatedAt = row.positiveInteger("updatedAt")
        require(updatedAt in linkedAt..now)
        PortalExternalIdentity(userId, uuid, name, linkedAt, updatedAt)
    }
}

private val signupCodec = BoundedJsonCodec(
    Common.gson,
    JsonObject::class.java,
    JsonObjectContract(
        allowedFields = setOf("applied", "signups"),
        requiredFields = setOf("applied"),
        fieldContracts = mapOf(
            "signups" to JsonArrayContract(
                maxEntries = MAX_SIGNUPS,
                elementContract = JsonObjectContract(
                    setOf("providerUserId", "minecraftUuid", "minecraftName", "linkedAt", "updatedAt"),
                ),
            ),
        ),
    ),
    JsonResourceBounds(
        maxCharacters = MAX_SIGNUP_RESPONSE_BYTES,
        maxDepth = 4,
        maxContainerEntries = MAX_SIGNUPS,
        maxTotalNodes = 3 + MAX_SIGNUPS * 6,
        maxStringCharacters = 36,
    ),
) {}
