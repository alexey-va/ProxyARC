package ru.arc.portal

import com.google.gson.JsonParser
import com.velocitypowered.api.proxy.Player
import net.skinsrestorer.api.SkinsRestorer
import net.skinsrestorer.api.SkinsRestorerProvider
import net.skinsrestorer.api.property.SkinIdentifier
import net.skinsrestorer.api.property.SkinProperty
import net.skinsrestorer.api.property.SkinType
import net.skinsrestorer.api.property.SkinVariant
import org.slf4j.Logger
import ru.arc.skins.SkinSelection
import ru.arc.skins.WardrobeChanges
import java.util.Base64
import java.util.UUID

/** Isolated adapter: its optional API types stay out of the PortalBridge lifecycle and wire contracts. */
internal class SkinsRestorerPortalSkins(
    private val logger: Logger,
    private val authorize: (UUID, Set<String>) -> Boolean?,
    private val onlinePlayer: (UUID) -> Player?,
    private val changes: WardrobeChanges = SkinSelection.wardrobe,
    private val provider: () -> SkinsRestorer = SkinsRestorerProvider::get,
) {
    /** Only explicit SR selections are mirrored. A missing property is not a reset. */
    fun selection(uuid: UUID): PortalSkinSelection? {
        val api = provider()
        val key = api.playerStorage.getSkinIdOfPlayer(uuid).orElse(null)
            ?: return PortalSkinSelection(uuid, "empty")
        val property = api.skinStorage.getSkinDataByIdentifier(key).orElse(null) ?: return null
        val cabinet = key.isCabinetSkin(uuid)
        val texture = resolveTexture(property, expected = null, allowShortHash = !cabinet) ?: return null
        if (api.playerStorage.getSkinIdOfPlayer(uuid).orElse(null) != key) return null
        return PortalSkinSelection(uuid, if (cabinet) "cabinet" else "wardrobe", texture)
    }

    private fun SkinIdentifier.isCabinetSkin(uuid: UUID): Boolean {
        val prefix = cabinetPrefix(uuid)
        return skinType == SkinType.CUSTOM && identifier.startsWith(prefix) &&
            COMPACT_UUID.matches(identifier.removePrefix(prefix))
    }

    // The local change marker does not survive a proxy restart. Never sign over a
    // different selection than the one the portal knew when it enqueued the job.
    private fun PortalSkinJob.matchesPrevious(api: SkinsRestorer, selected: SkinIdentifier?): Boolean {
        if (queuedAt == null) return true // Older portal during a rolling update.
        if (selected == null) return previousHash == null
        val property = api.skinStorage.getSkinDataByIdentifier(selected).orElse(null) ?: return false
        val actual = resolveTexture(property, expected = null, allowShortHash = true) ?: return false
        return actual.hash == previousHash
    }

    fun deliver(job: PortalSkinJob, attempt: PortalSkinAttempt, isPending: () -> Boolean): PortalSkinAck? {
        if (changes.supersedes(job.uuid, job.queuedAt)) return PortalSkinAck(PortalSkinStatus.CONFLICT)
        val api = provider()
        return when (val change = job.change) {
            is PortalSkinChange.Upload -> upload(api, job, change, attempt, isPending)
            PortalSkinChange.Reset -> reset(api, job, attempt, isPending)
            PortalSkinChange.Invalid -> PortalSkinAck(PortalSkinStatus.FAILED)
        }
    }

    private fun upload(
        api: SkinsRestorer,
        job: PortalSkinJob,
        upload: PortalSkinChange.Upload,
        attempt: PortalSkinAttempt,
        isPending: () -> Boolean,
    ): PortalSkinAck? {
        val players = api.playerStorage
        val skins = api.skinStorage
        val target = SkinIdentifier.ofCustom(cabinetPrefix(job.uuid) + job.revision.compact())
        val selected = players.getSkinIdOfPlayer(job.uuid).orElse(null)
        val saved = skins.getSkinDataByIdentifier(target).orElse(null)
        if (selected == target) {
            val property = saved ?: return null
            val texture = resolveTexture(property, upload.model) ?: return PortalSkinAck(PortalSkinStatus.FAILED)
            return PortalSkinAck(PortalSkinStatus.APPLIED, texture)
        }
        if (!job.matchesPrevious(api, selected)) return PortalSkinAck(PortalSkinStatus.CONFLICT)
        // A recovered property with no in-memory selection snapshot may already have been
        // assigned before a lost acknowledgement. Do not replay it over a newer selection.
        if ((saved != null && attempt.expectedSelection == null) || !attempt.matchesSelection(selected)) {
            return PortalSkinAck(PortalSkinStatus.CONFLICT)
        }

        val authorized = authorize(job.uuid, UPLOAD_PERMISSIONS) ?: return null
        if (!authorized) return PortalSkinAck(PortalSkinStatus.FORBIDDEN)
        if (!isPending()) return null
        val property = if (saved != null) {
            saved
        } else {
            val requestedVariant = SkinVariant.valueOf(upload.model.name)
            val generated = api.mineSkinAPI.genSkin(upload.png, requestedVariant)
            if (generated.generatedVariant != requestedVariant) return PortalSkinAck(PortalSkinStatus.FAILED)
            generated.property
        }
        val texture = resolveTexture(property, upload.model) ?: return PortalSkinAck(PortalSkinStatus.FAILED)

        val stillAuthorized = authorize(job.uuid, UPLOAD_PERMISSIONS) ?: return null
        if (!stillAuthorized) return PortalSkinAck(PortalSkinStatus.FORBIDDEN)
        if (!isPending()) return null
        if (players.getSkinIdOfPlayer(job.uuid).orElse(null) != selected) return PortalSkinAck(PortalSkinStatus.CONFLICT)
        if (saved == null) {
            skins.setCustomSkinData(target.identifier, property)
            if (skins.getSkinDataByIdentifier(target).orElse(null) != property) return null
            if (!isPending()) return null
        }

        val conflict = PortalSkinAck(PortalSkinStatus.CONFLICT)
        return SkinSelection.commit(job.uuid, conflict) {
            if (changes.supersedes(job.uuid, job.queuedAt) ||
                players.getSkinIdOfPlayer(job.uuid).orElse(null) != selected) return@commit conflict
            players.setSkinIdOfPlayer(job.uuid, target)
            if (players.getSkinIdOfPlayer(job.uuid).orElse(null) != target) return@commit null
            refreshIfOnline(api, job.uuid, target, property)
            PortalSkinAck(PortalSkinStatus.APPLIED, texture)
        }
    }

    private fun reset(
        api: SkinsRestorer,
        job: PortalSkinJob,
        attempt: PortalSkinAttempt,
        isPending: () -> Boolean,
    ): PortalSkinAck? {
        val uuid = job.uuid
        val players = api.playerStorage
        val selected = players.getSkinIdOfPlayer(uuid).orElse(null) ?: return PortalSkinAck(PortalSkinStatus.APPLIED)
        if (!selected.isCabinetSkin(uuid) || !attempt.matchesSelection(selected) || !job.matchesPrevious(api, selected)) {
            return PortalSkinAck(PortalSkinStatus.CONFLICT)
        }
        val authorized = authorize(uuid, RESET_PERMISSIONS) ?: return null
        if (!authorized) return PortalSkinAck(PortalSkinStatus.FORBIDDEN)
        if (!isPending()) return null

        val conflict = PortalSkinAck(PortalSkinStatus.CONFLICT)
        return SkinSelection.commit(uuid, conflict) {
            if (changes.supersedes(uuid, job.queuedAt) ||
                players.getSkinIdOfPlayer(uuid).orElse(null) != selected) return@commit conflict
            players.removeSkinIdOfPlayer(uuid)
            if (players.getSkinIdOfPlayer(uuid).isPresent) return@commit null
            refreshIfOnline(api, uuid, null, null)
            PortalSkinAck(PortalSkinStatus.APPLIED)
        }
    }

    private fun refreshIfOnline(api: SkinsRestorer, uuid: UUID, target: SkinIdentifier?, property: SkinProperty?) {
        try {
            val player = onlinePlayer(uuid)?.takeIf { it.uniqueId == uuid && it.isActive } ?: return
            val applier = api.getSkinApplier(Player::class.java)
            if (api.playerStorage.getSkinIdOfPlayer(uuid).orElse(null) != target ||
                onlinePlayer(uuid) !== player || !player.isActive
            ) return
            if (property == null) applier.applySkin(player) else applier.applySkin(player, property)
        } catch (error: Exception) {
            logger.warn("Portal skin saved but online refresh failed cause={}", error.javaClass.simpleName)
        }
    }

    private fun PortalSkinAttempt.matchesSelection(selected: SkinIdentifier?): Boolean {
        val key = if (selected == null) "" else "${selected.skinType}:${selected.skinVariant}:${selected.identifier}"
        val expected = expectedSelection
        if (expected == null) expectedSelection = key
        return expected == null || expected == key
    }

    private companion object {
        val COMPACT_UUID = Regex("[0-9a-f]{32}")
        val UPLOAD_PERMISSIONS = setOf(
            "skinsrestorer.command",
            "skinsrestorer.command.set",
            "skinsrestorer.command.set.url",
        )
        val RESET_PERMISSIONS = setOf("skinsrestorer.command", "skinsrestorer.command.clear")

        fun cabinetPrefix(uuid: UUID): String = "rc-cabinet-${uuid.compact()}-"
        fun UUID.compact(): String = toString().replace("-", "")
    }
}

/** Read model and texture hash from the signed property itself, not from the requested upload. */
internal fun resolveTexture(
    property: SkinProperty,
    expected: PortalSkinModel?,
    allowShortHash: Boolean = false,
): PortalSkinTexture? = try {
    require(property.value.length in 1..8192 && property.signature.length in 1..4096)
    require(Base64.getDecoder().decode(property.signature).isNotEmpty())
    val json = String(Base64.getDecoder().decode(property.value), Charsets.UTF_8)
    val skin = JsonParser.parseString(json).asJsonObject.getAsJsonObject("textures").getAsJsonObject("SKIN")
    val url = skin.getAsJsonPrimitive("url")
    require(url.isString)
    val hash = requireNotNull(MOJANG_TEXTURE.matchEntire(url.asString)).groupValues[1]
    val model = when (skin.getAsJsonObject("metadata")?.getAsJsonPrimitive("model")?.asString) {
        null, "classic" -> PortalSkinModel.CLASSIC
        "slim" -> PortalSkinModel.SLIM
        else -> throw IllegalArgumentException("Unsupported skin model")
    }
    require(allowShortHash || hash.length == 64)
    require(expected == null || model == expected)
    PortalSkinTexture(hash, model)
} catch (_: RuntimeException) {
    null
}

private val MOJANG_TEXTURE = Regex("https?://textures\\.minecraft\\.net/texture/([0-9a-f]{60,64})")
