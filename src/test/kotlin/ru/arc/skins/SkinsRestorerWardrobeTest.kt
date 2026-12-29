package ru.arc.skins

import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.util.GameProfile
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.skinsrestorer.api.PropertyUtils
import net.skinsrestorer.api.SkinsRestorer
import net.skinsrestorer.api.connections.MineSkinAPI
import net.skinsrestorer.api.connections.model.MineSkinResponse
import net.skinsrestorer.api.property.MojangSkinDataResult
import net.skinsrestorer.api.property.SkinApplier
import net.skinsrestorer.api.property.SkinIdentifier
import net.skinsrestorer.api.property.SkinProperty
import net.skinsrestorer.api.property.SkinVariant
import net.skinsrestorer.api.storage.PlayerStorage
import net.skinsrestorer.api.storage.SkinStorage
import java.util.Optional
import java.util.UUID

class SkinsRestorerWardrobeTest : FreeSpec({
    "a preset selects the exact SR recommendation and applies its signed property" {
        val game = WardrobeGame()
        val preset = SkinIdentifier.ofCustom("sr-recommendation-boy-viking")
        game.properties[preset] = TEXTURE

        game.change(SkinAction.PRESET, "boy-viking") shouldBe SkinResult.APPLIED
        game.selected shouldBe preset
        game.changes.pending().keys shouldBe setOf(USER)
        verify(exactly = 1) { game.applier.applySkin(game.player, TEXTURE) }
    }

    "portal and wardrobe cannot interleave their final selection writes" {
        val game = WardrobeGame()
        SkinSelection.commit(USER, SkinResult.UNAVAILABLE) { game.change(SkinAction.CLEAR) } shouldBe SkinResult.CONFLICT
        game.selected shouldBe CABINET
        game.change(SkinAction.CLEAR) shouldBe SkinResult.CLEARED
    }

    "a missing recommendation cannot fall through to a custom skin with the same name" {
        val game = WardrobeGame()
        game.properties[SkinIdentifier.ofCustom("knight")] = TEXTURE

        game.change(SkinAction.PRESET, "knight") shouldBe SkinResult.NOT_FOUND
        game.selected shouldBe CABINET
        verify { game.applier wasNot Called }
    }

    "nicknames resolve a Mojang UUID even when a custom skin shadows the name" {
        val game = WardrobeGame()
        val premium = UUID.randomUUID()
        game.properties[SkinIdentifier.ofCustom("alex")] = SkinProperty.of("custom", "signature")
        every { game.skins.getPlayerSkin("Alex", false) } returns Optional.of(MojangSkinDataResult.of(premium, TEXTURE))

        game.change(SkinAction.NICKNAME, "Alex") shouldBe SkinResult.APPLIED
        game.selected shouldBe SkinIdentifier.ofPlayer(premium)
        verify(exactly = 1) { game.applier.applySkin(game.player, TEXTURE) }
    }

    "a missing Mojang profile leaves the selection untouched" {
        val game = WardrobeGame()
        every { game.skins.getPlayerSkin("Missing", false) } returns Optional.empty()

        game.change(SkinAction.NICKNAME, "Missing") shouldBe SkinResult.NOT_FOUND
        game.selected shouldBe CABINET
        verify { game.applier wasNot Called }
    }

    "MineSkin receives only checked bytes from the relay" {
        val game = WardrobeGame()
        game.change(SkinAction.UPLOAD, PNG) shouldBe SkinResult.APPLIED
        verify(exactly = 1) { game.mineSkin.genSkin(game.download, null) }
        game.selected shouldBe UPLOAD_KEY
        game.properties[UPLOAD_KEY] shouldBe TEXTURE
        verify(exactly = 1) { game.applier.applySkin(game.player, TEXTURE) }
    }

    "invalid image content stops before signing or changing the player" {
        val game = WardrobeGame()
        val header = game.download
        for (invalid in listOf(ByteArray(0), ByteArray(33), header.copyOf(65537), header.clone().apply { this[19] = 63 })) {
            game.download = invalid
            game.change(SkinAction.UPLOAD, PNG) shouldBe SkinResult.INVALID_URL
        }
        verify { game.mineSkin wasNot Called }
        game.selected shouldBe CABINET
        game.properties shouldBe emptyMap()
    }

    "repeated uploads retain at most two slots without overwriting the active one" {
        val game = WardrobeGame()
        repeat(3) { game.change(SkinAction.UPLOAD, PNG) shouldBe SkinResult.APPLIED }
        game.selected shouldBe UPLOAD_KEY
        game.properties.size shouldBe 2
    }

    "a newer portal selection while MineSkin signs prevents any wardrobe write" {
        val game = WardrobeGame()
        game.onSign = { game.selected = OTHER }

        game.change(SkinAction.UPLOAD, PNG) shouldBe SkinResult.CONFLICT
        game.properties shouldBe emptyMap()
        game.selected shouldBe OTHER
        verify { game.applier wasNot Called }
    }

    "expired permissions or a closed session during signing prevent storage changes" {
        val game = WardrobeGame()
        game.onSign = { game.active = false }

        game.change(SkinAction.UPLOAD, PNG) shouldBe SkinResult.DENIED
        game.properties shouldBe emptyMap()
        game.selected shouldBe CABINET
    }

    "a failed property readback never selects the unverified upload" {
        val game = WardrobeGame()
        every { game.skins.setCustomSkinData(any(), any()) } returns Unit

        game.change(SkinAction.UPLOAD, PNG) shouldBe SkinResult.UNAVAILABLE
        game.selected shouldBe CABINET
        verify { game.applier wasNot Called }
    }

    "a concurrent change after storing the signed texture still wins" {
        val game = WardrobeGame()
        game.afterStore = { game.selected = OTHER }

        game.change(SkinAction.UPLOAD, PNG) shouldBe SkinResult.CONFLICT
        game.selected shouldBe OTHER
        verify { game.applier wasNot Called }
    }

    "a dropped selection write cannot look like success" {
        val game = WardrobeGame()
        every { game.players.setSkinIdOfPlayer(USER, any()) } returns Unit

        game.change(SkinAction.UPLOAD, PNG) shouldBe SkinResult.UNAVAILABLE
        game.selected shouldBe CABINET
        verify { game.applier wasNot Called }
    }

    "a replaced session after a verified save does not receive a stale refresh" {
        val game = WardrobeGame()
        game.afterSelect = { game.active = false }

        game.change(SkinAction.UPLOAD, PNG) shouldBe SkinResult.SAVED
        game.selected shouldBe UPLOAD_KEY
        game.changes.pending().keys shouldBe setOf(USER)
        verify { game.applier wasNot Called }
    }

    "a failed online refresh reports the verified save" {
        val game = WardrobeGame()
        every { game.applier.applySkin(game.player, TEXTURE) } throws IllegalStateException()

        game.change(SkinAction.UPLOAD, PNG) shouldBe SkinResult.SAVED
        game.selected shouldBe UPLOAD_KEY
    }

    "a cancelled SR apply event cannot produce a false live success" {
        val game = WardrobeGame()
        every { game.applier.applySkin(game.player, TEXTURE) } returns Unit

        game.change(SkinAction.UPLOAD, PNG) shouldBe SkinResult.SAVED
        game.selected shouldBe UPLOAD_KEY
    }

    "clear removes the selection and applies the configured default" {
        val game = WardrobeGame()
        every { game.players.getSkinForPlayer(USER, "Current") } returns Optional.of(TEXTURE)
        game.change(SkinAction.CLEAR) shouldBe SkinResult.CLEARED
        game.selected shouldBe null
        game.changes.pending().keys shouldBe setOf(USER)
        verify(exactly = 1) { game.applier.applySkin(game.player, TEXTURE) }
    }

    "clear uses SR's empty skin when no default is available" {
        val game = WardrobeGame()
        game.change(SkinAction.CLEAR) shouldBe SkinResult.CLEARED
        verify(exactly = 1) { game.applier.applySkin(game.player, PropertyUtils.EMPTY_SKIN) }
    }

    "a portal selection during the slow default lookup prevents a late reset" {
        val game = WardrobeGame()
        every { game.players.getSkinForPlayer(USER, "Current") } answers {
            game.selected = OTHER
            Optional.of(TEXTURE)
        }

        game.change(SkinAction.CLEAR) shouldBe SkinResult.CONFLICT
        game.selected shouldBe OTHER
        verify { game.applier wasNot Called }
    }

    "a failed removal leaves the stored skin visible" {
        val game = WardrobeGame()
        every { game.players.removeSkinIdOfPlayer(USER) } returns Unit

        game.change(SkinAction.CLEAR) shouldBe SkinResult.UNAVAILABLE
        game.changes.pending().size shouldBe 0
        game.selected shouldBe CABINET
        verify { game.applier wasNot Called }
    }
})

private val USER = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef")
private val REQUEST_ID = UUID.fromString("f0ab6167-8c0d-4fcb-b48f-0123456789ab")
private val CABINET = SkinIdentifier.ofCustom("rc-cabinet-previous")
private val OTHER = SkinIdentifier.ofCustom("rc-cabinet-newer")
private val UPLOAD_KEY = SkinIdentifier.ofCustom("rc-wardrobe-0123456789abcdef0123456789abcdef-0")
private val TEXTURE = SkinProperty.of("texture", "signature")
private const val PNG = "https://example.org/skin.png"

private class WardrobeGame {
    val player = mockk<Player> {
        every { uniqueId } returns USER
        every { username } returns "Current"
    }
    val players = mockk<PlayerStorage>()
    val skins = mockk<SkinStorage>()
    val mineSkin = mockk<MineSkinAPI>()
    val applier = mockk<SkinApplier<Player>>()
    val properties = mutableMapOf<SkinIdentifier, SkinProperty>()
    var selected: SkinIdentifier? = CABINET
    var active = true
    var onSign: () -> Unit = {}
    var afterStore: () -> Unit = {}
    var afterSelect: () -> Unit = {}
    private val api = mockk<SkinsRestorer>()
    var download = java.nio.ByteBuffer.allocate(33).putLong(0x89504e470d0a1a0auL.toLong())
        .putInt(13).putInt(0x49484452).putInt(64).putInt(64).array()
    val changes = WardrobeChanges()
    private val wardrobe = SkinsRestorerWardrobe({ url, limit ->
        check(url == PNG && limit == 65536)
        download
    }, changes) { api }
    private var profile = emptyList<GameProfile.Property>()

    init {
        every { api.playerStorage } returns players
        every { api.skinStorage } returns skins
        every { api.mineSkinAPI } returns mineSkin
        every { api.getSkinApplier(Player::class.java) } returns applier
        every { player.gameProfileProperties } answers { profile }
        every { applier.applySkin(player, any<SkinProperty>()) } answers {
            val property = secondArg<SkinProperty>()
            profile = listOf(GameProfile.Property(SkinProperty.TEXTURES_NAME, property.value, property.signature))
        }
        every { players.getSkinIdOfPlayer(USER) } answers { Optional.ofNullable(selected) }
        every { players.getSkinForPlayer(USER, "Current") } returns Optional.empty()
        every { players.setSkinIdOfPlayer(USER, any()) } answers {
            selected = secondArg()
            afterSelect()
        }
        every { players.removeSkinIdOfPlayer(USER) } answers { selected = null }
        every { skins.getSkinDataByIdentifier(any()) } answers { Optional.ofNullable(properties[firstArg()]) }
        every { skins.setCustomSkinData(any(), any()) } answers {
            properties[SkinIdentifier.ofCustom(firstArg())] = secondArg()
            afterStore()
        }
        every { mineSkin.genSkin(any<ByteArray>(), null) } answers {
            onSign()
            MineSkinResponse.of(TEXTURE, "generated", SkinVariant.CLASSIC, SkinVariant.CLASSIC)
        }
    }

    fun change(action: SkinAction, value: String = ""): SkinResult =
        wardrobe.change(player, SkinRequest(REQUEST_ID, action, value)) { active }
}
