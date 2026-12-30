package ru.arc.portal

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import ru.arc.config.Config
import ru.arc.config.EmptyConfig
import java.nio.file.Files
import java.util.UUID

class PortalOutboundChatTest : FreeSpec({
    "global history records game delivery once across sink retries and skips undelivered or community messages" {
        val recorded = mutableListOf<PortalOutboundChatMessage>()
        var minecraftAvailable = false
        val delivery = PortalOutboundChatDelivery(
            formatter = PortalOutboundChatFormatter("%player_name% » %message%", "%player_name% » %message%"),
            minecraft = PortalMinecraftChatSink { _, _ -> minecraftAvailable },
            discord = RecordingCommunitySink(accept = false),
            telegram = RecordingCommunitySink(),
            recordGame = { recorded += it },
        )
        val game = message()
        delivery.deliver(game) shouldBe false
        recorded shouldBe emptyList()
        minecraftAvailable = true
        delivery.deliver(game) shouldBe false
        delivery.deliver(game) shouldBe false
        delivery.deliver(message(channel = PortalChatChannel.COMMUNITY)) shouldBe false
        recorded shouldBe listOf(game)
    }

    "game delivery treats portal content as literal text and fans out after Minecraft accepts it" {
        val root = Files.createTempDirectory("portal-chat-format")
        val config = PortalBridgeConfig(Config(root, "modules/portal-bridge.yml"))
        config.outboundMinecraftFormat shouldBe PortalBridgeConfig(EmptyConfig).outboundMinecraftFormat
        val minecraft = mutableListOf<Component>()
        val senderIds = mutableListOf<UUID>()
        val discord = RecordingCommunitySink()
        val telegram = RecordingCommunitySink()
        val delivery =
            PortalOutboundChatDelivery(
                formatter = PortalOutboundChatFormatter(config.outboundMinecraftFormat, config.outboundExternalFormat),
                minecraft = PortalMinecraftChatSink { message, senderId ->
                    minecraft += message
                    senderIds += senderId
                    true
                },
                discord = discord,
                telegram = telegram,
            )

        val game = message(content = "<red>@everyone</red>")
        delivery.deliver(game) shouldBe true

        senderIds shouldBe listOf(game.authorUuid)
        PlainTextComponentSerializer.plainText().serialize(minecraft.single()) shouldBe
            "Сайт Explorer » <red>@everyone</red>"
        discord.game.single() shouldBe "Explorer » <red>@everyone</red>"
        telegram.game.single() shouldBe "Explorer » <red>@everyone</red>"
    }

    "custom Minecraft templates and message text keep their own pipes" {
        val formatter = PortalOutboundChatFormatter("Web | %player_name% » %message%", "%player_name% » %message%")
        PlainTextComponentSerializer.plainText().serialize(formatter.minecraft("Explorer", "left | right")) shouldBe
            "Web | Explorer » left | right"
    }

    "game delivery remains pending when the Minecraft sink is unavailable" {
        val discord = RecordingCommunitySink()
        val telegram = RecordingCommunitySink()
        val delivery =
            PortalOutboundChatDelivery(
                formatter = PortalOutboundChatFormatter("%player_name% » %message%", "%player_name% » %message%"),
                minecraft = PortalMinecraftChatSink { _, _ -> false },
                discord = discord,
                telegram = telegram,
            )

        delivery.deliver(message()) shouldBe false
        discord.game shouldBe emptyList()
        telegram.game shouldBe emptyList()
    }

    "community delivery targets Discord and Telegram without entering Minecraft" {
        var minecraftCalls = 0
        val discord = RecordingCommunitySink()
        val telegram = RecordingCommunitySink()
        val delivery =
            PortalOutboundChatDelivery(
                formatter = PortalOutboundChatFormatter("%player_name% » %message%", "%player_name% » %message%"),
                minecraft = PortalMinecraftChatSink { _, _ ->
                    minecraftCalls += 1
                    true
                },
                discord = discord,
                telegram = telegram,
            )

        delivery.deliver(message(channel = PortalChatChannel.COMMUNITY)) shouldBe true
        minecraftCalls shouldBe 0
        discord.community.single() shouldBe "Explorer » сообщение"
        telegram.community.single() shouldBe "Explorer » сообщение"
    }

    "delivery remains pending until both external bridges accept it" {
        val discord = RecordingCommunitySink(accept = false)
        val telegram = RecordingCommunitySink()
        val delivery =
            PortalOutboundChatDelivery(
                formatter = PortalOutboundChatFormatter("%player_name% » %message%", "%player_name% » %message%"),
                minecraft = PortalMinecraftChatSink { _, _ -> true },
                discord = discord,
                telegram = telegram,
            )

        delivery.deliver(message()) shouldBe false
        delivery.deliver(message(channel = PortalChatChannel.COMMUNITY)) shouldBe false
        discord.game.single() shouldBe "Explorer » сообщение"
        telegram.game.single() shouldBe "Explorer » сообщение"
        discord.community.single() shouldBe "Explorer » сообщение"
        telegram.community.single() shouldBe "Explorer » сообщение"
    }
})

private class RecordingCommunitySink(
    private val accept: Boolean = true,
) : PortalCommunityChatSink {
    val game = mutableListOf<String>()
    val community = mutableListOf<String>()

    override fun sendGame(message: String): Boolean {
        game += message
        return accept
    }

    override fun sendCommunity(message: String): Boolean {
        community += message
        return accept
    }
}

private fun message(
    channel: PortalChatChannel = PortalChatChannel.GAME,
    content: String = "сообщение",
) = PortalOutboundChatMessage(
    id = 7,
    sourceEventId = "website:event-7",
    channel = channel,
    authorUuid = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef"),
    authorName = "Explorer",
    content = content,
    createdAt = 1_800_000_000_000,
)
