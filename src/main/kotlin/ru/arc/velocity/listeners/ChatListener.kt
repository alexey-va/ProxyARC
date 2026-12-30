package ru.arc.velocity.listeners

import com.velocitypowered.api.event.PostOrder
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.player.PlayerChatEvent
import com.velocitypowered.api.event.player.ServerPreConnectEvent
import com.velocitypowered.api.util.GameProfile
import ru.arc.ambient.AmbientBotsModule
import ru.arc.FirstJoinData
import ru.arc.ai.routing.ingress.ChatIngress
import ru.arc.chat.ChatModeService
import ru.arc.chat.ProxyGlobalChat
import ru.arc.chat.ProxyGlobalChatSource
import ru.arc.config.Config
import ru.arc.config.ProxyConfigs
import ru.arc.core.Tasks
import ru.arc.logging.ArcLogging
import ru.arc.portal.PortalChatChannel
import ru.arc.portal.PortalChatMessage
import ru.arc.portal.PortalChatSource
import ru.arc.portal.chatAuthorSkinHash
import ru.arc.velocity.Velocity
import java.util.UUID

class ChatListener(
    private val firstJoinData: FirstJoinData,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mainConfig: Config get() = ProxyConfigs.main()
    private val chatModeProcessor = ChatModeEventProcessor(ChatModeService::getModeNow)

    // Modern forwarding reads the profile after this awaited event on every backend transfer.
    @Subscribe(order = PostOrder.CUSTOM, priority = Short.MIN_VALUE, async = false)
    fun onServerPreConnect(event: ServerPreConnectEvent) {
        if (!event.result.isAllowed) return
        val player = event.player
        val until = blockedUntil(firstJoinData.joinedAt(player.username))
        val properties = player.gameProfileProperties
        if (until == null && properties.none { it.name == CHAT_UNTIL }) return
        player.gameProfileProperties = buildList {
            properties.filterTo(this) { it.name != CHAT_UNTIL }
            if (until != null) add(GameProfile.Property(CHAT_UNTIL, until.toString(), ""))
        }
    }

    private fun blockedUntil(joinedAt: Long?): Long? =
        joinedAt?.plus(FIRST_JOIN_DELAY_MS)?.takeIf { it > now() }

    @Subscribe(order = PostOrder.CUSTOM, priority = Short.MAX_VALUE, async = true)
    fun onChatMessage(event: PlayerChatEvent) {
        val firstJoinTime = firstJoinData.joinedAt(event.player.username)
        // Paper cancels the signed message and tells the sender how long remains.
        if (blockedUntil(firstJoinTime) != null) return
        val outcome = chatModeProcessor.apply(event)
        ArcLogging.debug(
            "[ChatMode] proxy player={} mode={} allowed={} source-prefixed={} logical-prefix-added={} wire-result-replaced={}",
            event.player.username,
            outcome.mode,
            event.result.isAllowed,
            event.message.startsWith("!"),
            outcome.logicalPrefixAdded,
            event.result.message.isPresent,
        )
        if (Velocity.eventsChatIsolation?.isIsolated(event.player) == true) return
        if (event.result.isAllowed) AmbientBotsModule.noteChat()
        ChatIngress.onPlayerChat(event, outcome.effectiveMessage)
        chatProcess(event, outcome.globalBridgeMessage, firstJoinTime)
    }

    private fun chatProcess(
        event: PlayerChatEvent,
        globalBridgeMessage: String?,
        firstJoinTime: Long?,
    ) {
        if (!event.result.isAllowed) return
        val message = globalBridgeMessage ?: return
        val username = event.player.username
        val ip = event.player.remoteAddress.address.hostAddress
        val uuid = event.player.uniqueId

        if (Velocity.liteBansHook?.isMuted(uuid, ip) == true) return

        ProxyGlobalChat.service.record(
            source = ProxyGlobalChatSource.MINECRAFT,
            author = username,
            playerUuid = uuid,
            content = message,
        )
        val player = event.player
        val minPlayerTime = mainConfig.integer("discord.min-play-time-sec", 600) * 1000L
        if (firstJoinTime == null || firstJoinTime + minPlayerTime > now()) return
        ArcLogging.debug("[ChatMode] bridge player={} action=forward-global-chat", username)
        Velocity.portalBridge?.publishChat(
            PortalChatMessage(
                sourceEventId = "minecraft:${UUID.randomUUID()}",
                source = PortalChatSource.MINECRAFT,
                channel = PortalChatChannel.GAME,
                authorUuid = uuid,
                authorName = username,
                content = message,
                createdAt = System.currentTimeMillis(),
                authorSkinHash = player.chatAuthorSkinHash(),
            ),
        )
        Tasks.scheduler.runAsync {
            val pattern = mainConfig.string("discord.chat-pattern", "**%player_name%** » %message%")
            var chatMessage = pattern.replace("%player_name%", username).replace("%message%", message)
            Velocity.discordBot?.sendChatMessage(chatMessage)

            val telegramPattern =
                mainConfig.string("telegram.chat-pattern", "\\*\\*%player_name%\\*\\* » %message%")
            chatMessage = telegramPattern.replace("%player_name%", username).replace("%message%", message)
            Velocity.telegramBot?.sendChatMessage(chatMessage)
        }
    }

    private companion object {
        const val CHAT_UNTIL = "arc_chat_until"
        const val FIRST_JOIN_DELAY_MS = 180_000L
    }
}
