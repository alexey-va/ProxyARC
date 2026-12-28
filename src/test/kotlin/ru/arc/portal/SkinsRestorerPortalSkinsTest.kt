package ru.arc.portal

import com.velocitypowered.api.proxy.Player
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.skinsrestorer.api.SkinsRestorer
import net.skinsrestorer.api.connections.MineSkinAPI
import net.skinsrestorer.api.connections.model.MineSkinResponse
import net.skinsrestorer.api.property.SkinApplier
import net.skinsrestorer.api.property.SkinIdentifier
import net.skinsrestorer.api.property.SkinProperty
import net.skinsrestorer.api.property.SkinVariant
import net.skinsrestorer.api.storage.PlayerStorage
import net.skinsrestorer.api.storage.SkinStorage
import org.slf4j.Logger
import ru.arc.skins.SkinSelection
import java.util.Base64
import java.util.Optional
import java.util.UUID

class SkinsRestorerPortalSkinsTest : FreeSpec({
    "a signed upload verifies storage and applies the property to the current online session" {
        val game = GameSkins()
        val current = game.player()
        game.online = { current }
        val result = game.deliver()
        result shouldBe PortalSkinAck(PortalSkinStatus.APPLIED, PortalSkinTexture(HASH, PortalSkinModel.CLASSIC))
        game.selected shouldBe TARGET
        game.persisted[TARGET] shouldBe CLASSIC
        game.signCalls shouldBe 1
        verify(exactly = 1) { game.applier.applySkin(current, CLASSIC) }

        game.deliver().status shouldBe PortalSkinStatus.APPLIED
        game.signCalls shouldBe 1
        verify(exactly = 1) { game.applier.applySkin(current, CLASSIC) }
    }

    "an overlapping wardrobe commit cannot be overwritten by the cabinet" {
        val game = GameSkins()
        SkinSelection.commit(UPLOAD.uuid, PortalSkinStatus.FAILED) { game.deliver().status } shouldBe PortalSkinStatus.CONFLICT
        game.selected shouldBe null
        verify(exactly = 0) { game.players.setSkinIdOfPlayer(any(), any()) }
    }

    "a player can change the game skin while MineSkin is signing and the newer selection wins" {
        val game = GameSkins()
        game.onSign = { game.selected = UNRELATED }
        game.deliver().status shouldBe PortalSkinStatus.CONFLICT
        game.selected shouldBe UNRELATED
        game.persisted shouldBe emptyMap()
        verify(exactly = 0) { game.players.setSkinIdOfPlayer(any(), any()) }
    }

    "a new cabinet revision during signing prevents any write" {
        val game = GameSkins()
        var pending = true
        game.onSign = { pending = false }
        game.adapter.deliver(UPLOAD, PortalSkinAttempt()) { pending } shouldBe null
        game.selected shouldBe null
        game.persisted shouldBe emptyMap()
    }

    "a failed player record write stays pending and reuses the already signed value on a safe retry" {
        val game = GameSkins()
        val attempt = PortalSkinAttempt()
        game.writeSelection = false
        game.adapter.deliver(UPLOAD, attempt) { true } shouldBe null
        game.persisted[TARGET] shouldBe CLASSIC

        game.writeSelection = true
        game.adapter.deliver(UPLOAD, attempt) { true }?.status shouldBe PortalSkinStatus.APPLIED
        game.signCalls shouldBe 1
    }

    "recovering a prepared skin after a lost acknowledgement never overwrites a different current selection" {
        val game = GameSkins()
        game.persisted[TARGET] = CLASSIC
        game.selected = UNRELATED
        game.deliver().status shouldBe PortalSkinStatus.CONFLICT
        game.signCalls shouldBe 0
        game.selected shouldBe UNRELATED
    }

    "denial is terminal while an unavailable permission provider leaves the job pending" {
        val game = GameSkins()
        game.authorized = false
        game.deliver().status shouldBe PortalSkinStatus.FORBIDDEN
        game.authorized = null
        game.adapter.deliver(UPLOAD, PortalSkinAttempt()) { true } shouldBe null
        game.signCalls shouldBe 0
    }

    "a new player connection is not refreshed using the old player object" {
        val game = GameSkins()
        val old = game.player()
        val replacement = game.player()
        var lookups = 0
        game.online = { if (++lookups == 1) old else replacement }
        game.deliver().status shouldBe PortalSkinStatus.APPLIED
        verify(exactly = 0) { game.applier.applySkin(any(), any<SkinProperty>()) }
    }

    "reset only clears a cabinet selection for the same game UUID" {
        val game = GameSkins()
        val reset = UPLOAD.copy(change = PortalSkinChange.Reset)
        game.authorized = false
        game.adapter.deliver(reset, PortalSkinAttempt()) { true }?.status shouldBe PortalSkinStatus.APPLIED
        game.selected = UNRELATED
        game.adapter.deliver(reset, PortalSkinAttempt()) { true }?.status shouldBe PortalSkinStatus.CONFLICT
        game.selected shouldBe UNRELATED
        game.permissionChecks shouldBe emptyList()
        verify(exactly = 0) { game.players.removeSkinIdOfPlayer(any()) }

        game.selected = TARGET
        game.authorized = true
        val current = game.player()
        game.online = { current }
        game.adapter.deliver(reset, PortalSkinAttempt()) { true }?.payload() shouldBe mapOf("status" to "applied")
        game.selected shouldBe null
        verify(exactly = 1) { game.applier.applySkin(current) }
    }

    "reset of the current cabinet skin requires the exact in-game clear permissions" {
        val game = GameSkins()
        val reset = UPLOAD.copy(change = PortalSkinChange.Reset)
        game.selected = TARGET
        game.authorized = false

        game.adapter.deliver(reset, PortalSkinAttempt()) { error("denied reset reached the write gate") }?.status shouldBe
            PortalSkinStatus.FORBIDDEN
        game.permissionChecks shouldBe listOf(setOf("skinsrestorer.command", "skinsrestorer.command.clear"))
        game.selected shouldBe TARGET
        verify(exactly = 0) { game.players.removeSkinIdOfPlayer(any()) }
    }

    "the bridge accepts only an exact Mojang texture hash and the signed requested model" {
        resolveTexture(CLASSIC, PortalSkinModel.CLASSIC) shouldBe PortalSkinTexture(HASH, PortalSkinModel.CLASSIC)
        resolveTexture(signed("https://textures.minecraft.net/texture/$HASH", "slim"), PortalSkinModel.SLIM) shouldBe
            PortalSkinTexture(HASH, PortalSkinModel.SLIM)
        resolveTexture(CLASSIC, PortalSkinModel.SLIM) shouldBe null
        resolveTexture(signed("https://textures.minecraft.net.evil.test/texture/$HASH"), PortalSkinModel.CLASSIC) shouldBe null
        resolveTexture(signed("https://textures.minecraft.net/texture/${HASH.drop(1)}"), PortalSkinModel.CLASSIC) shouldBe null
        resolveTexture(signed("https://textures.minecraft.net/texture/$HASH?x=1"), PortalSkinModel.CLASSIC) shouldBe null
    }
})

private val UUID_PLAYER = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef")
private val UUID_REVISION = UUID.fromString("f0ab6167-8c0d-4fcb-b48f-0123456789ab")
private val UPLOAD = PortalSkinJob(UUID_REVISION, UUID_PLAYER, PortalSkinChange.Upload(byteArrayOf(1), PortalSkinModel.CLASSIC))
private val TARGET = SkinIdentifier.ofCustom("rc-cabinet-0123456789abcdef0123456789abcdef-f0ab61678c0d4fcbb48f0123456789ab")
private val UNRELATED = SkinIdentifier.ofCustom("an-in-game-skin")
private val HASH = "ab".repeat(32)
private val CLASSIC = signed("http://textures.minecraft.net/texture/$HASH")

private class GameSkins {
    val players = mockk<PlayerStorage>()
    val applier = mockk<SkinApplier<Player>>(relaxed = true)
    val persisted = mutableMapOf<SkinIdentifier, SkinProperty>()
    var selected: SkinIdentifier? = null
    var authorized: Boolean? = true
    val permissionChecks = mutableListOf<Set<String>>()
    var online: () -> Player? = { null }
    var onSign: () -> Unit = {}
    var signCalls = 0
    var writeSelection = true

    private val skins = mockk<SkinStorage>()
    private val mineSkin = mockk<MineSkinAPI>()
    private val api = mockk<SkinsRestorer>()

    val adapter = SkinsRestorerPortalSkins(
        mockk<Logger>(relaxed = true),
        authorize = { uuid, permissions ->
            uuid shouldBe UUID_PLAYER
            permissionChecks += permissions
            authorized
        },
        onlinePlayer = {
            it shouldBe UUID_PLAYER
            online()
        },
        provider = { api },
    )

    init {
        every { api.playerStorage } returns players
        every { api.skinStorage } returns skins
        every { api.mineSkinAPI } returns mineSkin
        every { api.getSkinApplier(Player::class.java) } returns applier
        every { players.getSkinIdOfPlayer(UUID_PLAYER) } answers { Optional.ofNullable(selected) }
        every { players.setSkinIdOfPlayer(UUID_PLAYER, any()) } answers {
            if (writeSelection) selected = secondArg()
        }
        every { players.removeSkinIdOfPlayer(UUID_PLAYER) } answers { selected = null }
        every { skins.getSkinDataByIdentifier(any()) } answers { Optional.ofNullable(persisted[firstArg()]) }
        every { skins.setCustomSkinData(any(), any()) } answers {
            persisted[SkinIdentifier.ofCustom(firstArg())] = secondArg()
        }
        every { mineSkin.genSkin(any<ByteArray>(), SkinVariant.CLASSIC) } answers {
            signCalls++
            onSign()
            MineSkinResponse.of(CLASSIC, "test", SkinVariant.CLASSIC, SkinVariant.CLASSIC)
        }
    }

    fun deliver(): PortalSkinAck = checkNotNull(adapter.deliver(UPLOAD, PortalSkinAttempt()) { true })

    fun player(): Player = mockk {
        every { uniqueId } returns UUID_PLAYER
        every { isActive } returns true
    }
}

private fun signed(url: String, model: String? = null): SkinProperty {
    val metadata = model?.let { ""","metadata":{"model":"$it"}""" }.orEmpty()
    val json = """{"textures":{"SKIN":{"url":"$url"$metadata}}}"""
    val encoder = Base64.getEncoder()
    return SkinProperty.of(encoder.encodeToString(json.toByteArray()), encoder.encodeToString(byteArrayOf(1)))
}
