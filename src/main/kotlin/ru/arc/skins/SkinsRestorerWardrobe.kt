package ru.arc.skins

import com.velocitypowered.api.proxy.Player
import net.skinsrestorer.api.PropertyUtils
import net.skinsrestorer.api.SkinsRestorer
import net.skinsrestorer.api.SkinsRestorerProvider
import net.skinsrestorer.api.property.InputDataResult
import net.skinsrestorer.api.property.SkinIdentifier
import net.skinsrestorer.api.property.SkinProperty
import ru.arc.images.PublicImageFetch
import java.util.Optional
import java.util.UUID

/** Runs on the wardrobe worker. Keeps optional SkinsRestorer types out of the transport. */
internal class SkinsRestorerWardrobe(
    private val fetch: (String, Int) -> ByteArray = PublicImageFetch::fetch,
    private val changes: WardrobeChanges = SkinSelection.wardrobe,
    private val provider: () -> SkinsRestorer = SkinsRestorerProvider::get,
) {
    fun change(player: Player, request: SkinRequest, current: () -> Boolean): SkinResult {
        if (!current()) return SkinResult.DENIED
        val api = provider()
        val uuid = player.uniqueId
        val players = api.playerStorage
        val skins = api.skinStorage
        val previous = players.getSkinIdOfPlayer(uuid)

        // The portal can select a different skin while the current request is resolving.
        fun beforeWrite(): SkinResult? = when {
            players.getSkinIdOfPlayer(uuid) != previous -> SkinResult.CONFLICT
            !current() -> SkinResult.DENIED
            else -> null
        }

        if (!current()) return SkinResult.DENIED
        val target = when (request.action) {
            SkinAction.PRESET -> {
                // Look up only the live SR recommendation catalogue, bypassing custom/name fallback.
                val key = SkinIdentifier.ofCustom("sr-recommendation-${request.value}")
                val property = skins.getSkinDataByIdentifier(key).orElse(null) ?: return SkinResult.NOT_FOUND
                InputDataResult.of(key, property)
            }
            SkinAction.NICKNAME -> {
                val profile = skins.getPlayerSkin(request.value, false).orElse(null) ?: return SkinResult.NOT_FOUND
                InputDataResult.of(SkinIdentifier.ofPlayer(profile.uniqueId), profile.skinProperty)
            }
            SkinAction.UPLOAD -> {
                val bytes = fetch(request.value, MAX_SKIN_BYTES)
                if (!validSkinPng(bytes, allowLegacy = true)) return SkinResult.INVALID_URL
                beforeWrite()?.let { return it }
                val property = api.mineSkinAPI.genSkin(bytes, null).property
                beforeWrite()?.let { return it }
                // Alternate two slots, preserving the selected property until the new one is verified.
                val prefix = "rc-wardrobe-${uuid.compact()}-"
                val first = SkinIdentifier.ofCustom(prefix + "0")
                val key = if (previous.orElse(null) == first) SkinIdentifier.ofCustom(prefix + "1") else first
                skins.setCustomSkinData(key.identifier, property)
                if (skins.getSkinDataByIdentifier(key).orElse(null) != property) return SkinResult.UNAVAILABLE
                InputDataResult.of(key, property)
            }
            SkinAction.CLEAR -> null
        }

        return SkinSelection.commit(uuid, SkinResult.CONFLICT) {
            beforeWrite()?.let { return@commit it }
            if (target == null) {
                players.removeSkinIdOfPlayer(uuid)
            } else {
                players.setSkinIdOfPlayer(uuid, target.identifier)
            }
            val saved = players.getSkinIdOfPlayer(uuid)
            if (saved != Optional.ofNullable(target?.identifier)) {
                return@commit if (saved == previous) SkinResult.UNAVAILABLE else SkinResult.CONFLICT
            }

            // A verified save is authoritative even if the player disconnected before refresh.
            changes.saved(uuid)
            try {
                if (!current()) return@commit SkinResult.SAVED
                // SR's default lookup can block on Mojang. Recheck the selection and session after it.
                val property = target?.property ?: players.getSkinForPlayer(uuid, player.username).orElse(PropertyUtils.EMPTY_SKIN)
                val applier = api.getSkinApplier(Player::class.java)
                if (players.getSkinIdOfPlayer(uuid) != saved) return@commit SkinResult.CONFLICT
                if (!current()) return@commit SkinResult.SAVED
                applier.applySkin(player, property)
                // SR's apply event can be cancelled without throwing. Velocity updates synchronously.
                val applied = player.gameProfileProperties.any {
                    it.name == SkinProperty.TEXTURES_NAME && it.value == property.value && it.signature == property.signature
                }
                if (!applied) return@commit SkinResult.SAVED
                return@commit if (target == null) SkinResult.CLEARED else SkinResult.APPLIED
            } catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                return@commit SkinResult.SAVED
            }
        }
    }

    private fun UUID.compact(): String = toString().replace("-", "")
}
