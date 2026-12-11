package ru.arc.portal

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.velocitypowered.api.proxy.Player
import java.io.IOException
import java.util.Base64

internal val MINECRAFT_TEXTURE_HASH = Regex("[0-9a-f]{64}")
private val MOJANG_TEXTURE_URL = Regex("https?://textures\\.minecraft\\.net/texture/(${MINECRAFT_TEXTURE_HASH.pattern})")
private val textureReader = ObjectMapper().reader().with(
    DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
)

internal fun Player.chatAuthorSkinHash(): String? {
    return try {
        val encoded = gameProfile.properties.singleOrNull { it.name == "textures" }?.value ?: return null
        if (encoded.length !in 1..8192) return null
        val profile = textureReader.readTree(Base64.getDecoder().decode(encoded))
        val url = profile.path("textures").path("SKIN").path("url").textValue() ?: return null
        MOJANG_TEXTURE_URL.matchEntire(url)?.groupValues?.get(1)
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    }
}
