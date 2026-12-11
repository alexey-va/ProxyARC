package ru.arc.portal

import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.util.GameProfile
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.util.Base64
import java.util.UUID

class PortalChatAuthorSkinTest : FreeSpec({
    "loads the SKIN hash from official HTTP and HTTPS textures in the game profile" {
        listOf("http", "https").forEach { scheme ->
            val skinUrl = "$scheme://textures.minecraft.net/texture/$SKIN_HASH"
            val capeUrl = "https://textures.minecraft.net/texture/${"f".repeat(64)}"
            val property = textures(
                """{"profileName":"Player","textures":{"CAPE":{"url":"$capeUrl"},"SKIN":{"url":"$skinUrl"}}}""",
            )
            player(property).chatAuthorSkinHash() shouldBe SKIN_HASH
        }
    }

    "missing, ambiguous and malformed profile textures have no hash" {
        val valid = skin(TEXTURE_URL)
        player().chatAuthorSkinHash() shouldBe null
        player(valid, valid).chatAuthorSkinHash() shouldBe null
        player(GameProfile.Property("other", valid.value, "")).chatAuthorSkinHash() shouldBe null
        player(GameProfile.Property("textures", "bad base64", "")).chatAuthorSkinHash() shouldBe null
        player(GameProfile.Property("textures", "a".repeat(8193), "")).chatAuthorSkinHash() shouldBe null

        listOf(
            """{"textures":{"CAPE":{"url":"$TEXTURE_URL"}}}""",
            """{"textures":{"SKIN":{"url":123}}}""",
            """{textures:{SKIN:{url:"$TEXTURE_URL"}}}""",
            """{"textures":{"SKIN":{"url":"$TEXTURE_URL"}}} {}""",
            """{"textures":{"SKIN":{"url":"$TEXTURE_URL","url":"$TEXTURE_URL"}}}""",
        ).forEach { json -> player(textures(json)).chatAuthorSkinHash() shouldBe null }
    }

    "only exact official URLs with a lowercase 64-digit hash are accepted" {
        listOf(
            "https://textures.minecraft.net.evil.example/texture/$SKIN_HASH",
            "https://textures.minecraft.net@evil.example/texture/$SKIN_HASH",
            "https://textures.minecraft.net/texture/${SKIN_HASH.dropLast(1)}",
            "https://textures.minecraft.net/texture/${SKIN_HASH.uppercase()}",
            "$TEXTURE_URL?x=1",
        ).forEach { url -> player(skin(url)).chatAuthorSkinHash() shouldBe null }
    }
})

private val SKIN_HASH = "0abf".repeat(16)
private val TEXTURE_URL = "https://textures.minecraft.net/texture/$SKIN_HASH"

private fun player(vararg properties: GameProfile.Property): Player = mockk {
    every { gameProfile } returns GameProfile(UUID.randomUUID(), "Player", properties.toList())
}

private fun skin(url: String): GameProfile.Property = textures("""{"textures":{"SKIN":{"url":"$url"}}}""")

private fun textures(json: String): GameProfile.Property =
    GameProfile.Property("textures", Base64.getEncoder().encodeToString(json.toByteArray()), "")
