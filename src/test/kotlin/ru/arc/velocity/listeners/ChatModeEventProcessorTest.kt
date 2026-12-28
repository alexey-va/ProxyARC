package ru.arc.velocity.listeners

import com.velocitypowered.api.event.PostOrder
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.player.PlayerChatEvent
import com.velocitypowered.api.event.player.ServerPreConnectEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.server.RegisteredServer
import com.velocitypowered.api.util.GameProfile
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import ru.arc.FirstJoinData
import ru.arc.ai.routing.ingress.ChatIngress
import ru.arc.chat.ChatMode
import ru.arc.chat.ChatModeService
import ru.arc.chat.ProxyGlobalChat
import ru.arc.chat.ProxyGlobalChatService
import ru.arc.config.EmptyConfig
import ru.arc.config.ProxyConfigs
import java.net.InetSocketAddress
import java.util.UUID

class ChatModeEventProcessorTest : FreeSpec({
    "proxy chat mode handler runs before other Velocity chat interceptors" {
        val subscription =
            ChatListener::class.java
                .getDeclaredMethod("onChatMessage", PlayerChatEvent::class.java)
                .getAnnotation(Subscribe::class.java)

        subscription.order shouldBe PostOrder.CUSTOM
        subscription.priority shouldBe Short.MAX_VALUE
    }

    "global mode exposes a logical prefix without replacing the Velocity message" {
        val playerId = UUID.randomUUID()
        val event = PlayerChatEvent(player(playerId), "Привет")
        val processor = ChatModeEventProcessor { ChatMode.GLOBAL }

        val outcome = processor.apply(event)

        outcome.effectiveMessage shouldBe "!Привет"
        outcome.logicalPrefixAdded shouldBe true
        outcome.globalBridgeMessage shouldBe "Привет"
        event.result.message.isEmpty shouldBe true
    }

    "global mode preserves a manually supplied prefix" {
        val playerId = UUID.randomUUID()
        val event = PlayerChatEvent(player(playerId), "!Привет")
        val processor = ChatModeEventProcessor { ChatMode.GLOBAL }

        val outcome = processor.apply(event)

        outcome.effectiveMessage shouldBe "!Привет"
        outcome.logicalPrefixAdded shouldBe false
        outcome.globalBridgeMessage shouldBe "Привет"
        event.result.message.isEmpty shouldBe true
    }

    "local mode leaves an unprefixed message local" {
        val playerId = UUID.randomUUID()
        val event = PlayerChatEvent(player(playerId), "Привет")
        val processor = ChatModeEventProcessor { ChatMode.LOCAL }

        val outcome = processor.apply(event)

        outcome.effectiveMessage shouldBe "Привет"
        outcome.logicalPrefixAdded shouldBe false
        outcome.globalBridgeMessage shouldBe null
        event.result.message.isEmpty shouldBe true
    }

    "effective message follows an earlier Velocity replacement" {
        val event = PlayerChatEvent(player(UUID.randomUUID()), "Привет")
        event.setResult(PlayerChatEvent.ChatResult.message("!Привет"))

        ChatModeEventProcessor.effectiveMessage(event) shouldBe "!Привет"
    }

    "each allowed connection forwards the original deadline and discards stale or injected deadlines" {
        val joinedAt = 1_798_000_000_000L
        var now = joinedAt
        val data = mockk<FirstJoinData> { every { joinedAt("ChatTester") } returns joinedAt }
        val listener = ChatListener(data) { now }
        val skin = GameProfile.Property("textures", "texture", "signed")
        val stale = GameProfile.Property("arc_chat_until", "12", "")
        val other = GameProfile.Property("another", "value", "")
        var properties = listOf(stale, skin, stale, other)
        val player = player(UUID.randomUUID())
        every { player.username } returns "ChatTester"
        every { player.gameProfileProperties } answers { properties }
        every { player.setGameProfileProperties(any()) } answers { properties = firstArg() }
        val spawn = mockk<RegisteredServer>()
        val survival = mockk<RegisteredServer>()

        listener.onServerPreConnect(ServerPreConnectEvent(player, spawn, null))
        properties.map { it.name } shouldBe listOf("textures", "another", "arc_chat_until")
        properties.last().value shouldBe (joinedAt + 180_000L).toString()
        properties.last().signature shouldBe ""
        now = joinedAt + 179_999L
        listener.onServerPreConnect(ServerPreConnectEvent(player, survival, spawn))
        properties.single { it.name == "arc_chat_until" }.value shouldBe (joinedAt + 180_000L).toString()
        now++
        listener.onServerPreConnect(ServerPreConnectEvent(player, spawn, survival))
        properties shouldBe listOf(skin, other)
    }

    "local and global chat stay out of ingress and history until precisely three minutes after first login" {
        val player = player(UUID.randomUUID())
        every { player.username } returns "ChatTester"
        every { player.remoteAddress } returns InetSocketAddress("127.0.0.1", 25565)
        val joinedAt = 1_798_000_000_000L
        var now = joinedAt + 179_999L
        val data = mockk<FirstJoinData> { every { joinedAt("ChatTester") } returns joinedAt }
        val listener = ChatListener(data) { now }
        val history = ProxyGlobalChatService()
        mockkObject(ChatIngress, ProxyGlobalChat, ProxyConfigs, ChatModeService)
        try {
            every { ChatIngress.onPlayerChat(any(), any()) } returns Unit
            every { ProxyGlobalChat.service } returns history
            every { ProxyConfigs.main() } returns EmptyConfig
            every { ChatModeService.getModeNow(player.uniqueId) } returns ChatMode.LOCAL
            for (text in listOf("Привет", "!Привет")) {
                val event = PlayerChatEvent(player, text)
                val signedResult = event.result
                listener.onChatMessage(event)
                (event.result === signedResult) shouldBe true
            }
            verify(exactly = 0) { ChatIngress.onPlayerChat(any(), any()) }
            history.read().messages.size shouldBe 0

            now++
            val allowed = PlayerChatEvent(player, "!Привет")
            listener.onChatMessage(allowed)
            verify(exactly = 1) { ChatIngress.onPlayerChat(allowed, "!Привет") }
            history.read().messages.single().content shouldBe "Привет"
        } finally {
            unmockkObject(ChatIngress, ProxyGlobalChat, ProxyConfigs, ChatModeService)
        }
    }

    "listener records global chat without changing the signed message or exposing denied chat" {
        val playerId = UUID.randomUUID()
        val player = player(playerId)
        every { player.username } returns "ChatTester"
        every { player.remoteAddress } returns InetSocketAddress("127.0.0.1", 25565)
        val history = ProxyGlobalChatService()

        mockkObject(ChatModeService, ProxyGlobalChat, ProxyConfigs)
        try {
            every { ChatModeService.getModeNow(playerId) } returns ChatMode.GLOBAL
            every { ProxyGlobalChat.service } returns history
            every { ProxyConfigs.main() } returns EmptyConfig
            val listener = ChatListener(mockk { every { joinedAt("ChatTester") } returns null })
            val allowed = PlayerChatEvent(player, "Привет")
            val denied = PlayerChatEvent(player, "!Не отправлять").apply {
                result = PlayerChatEvent.ChatResult.denied()
            }

            listener.onChatMessage(allowed)
            listener.onChatMessage(denied)

            allowed.result.isAllowed shouldBe true
            allowed.result.message.isEmpty shouldBe true
            denied.result.isAllowed shouldBe false
            val entry = history.read().messages.single()
            entry.content shouldBe "Привет"
            entry.playerUuid shouldBe playerId.toString()
        } finally {
            unmockkObject(ChatModeService, ProxyGlobalChat, ProxyConfigs)
        }
    }
})

private fun player(playerId: UUID): Player =
    mockk(relaxed = true) {
        every { uniqueId } returns playerId
    }
