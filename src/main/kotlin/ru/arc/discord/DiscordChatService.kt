package ru.arc.discord

import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.events.message.MessageReceivedEvent
import net.dv8tion.jda.api.events.message.MessageDeleteEvent
import net.dv8tion.jda.api.events.message.MessageUpdateEvent
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import net.dv8tion.jda.api.exceptions.ErrorResponseException
import net.dv8tion.jda.api.exceptions.PermissionException
import org.slf4j.LoggerFactory
import ru.arc.ai.routing.ingress.ChatIngress
import ru.arc.channelsync.ChannelSyncModule
import ru.arc.channelsync.DiscordSyncMessage
import ru.arc.channelsync.telegramHtmlEscape
import ru.arc.chat.ExternalChatRenderer
import ru.arc.chat.ProxyGlobalChat
import ru.arc.chat.ProxyGlobalChatSource
import ru.arc.core.Tasks
import ru.arc.ignore.ProxyIgnores
import ru.arc.ops.TelegramParseMode
import ru.arc.portal.PortalChatChannel
import ru.arc.portal.PortalChatMessage
import ru.arc.portal.PortalChatSource
import ru.arc.telegram.MAX_BRIDGE_PHOTO_BYTES
import ru.arc.velocity.Velocity
import java.util.UUID
import java.util.concurrent.CompletableFuture

internal class DiscordChatService(
    private val session: DiscordSession,
    private val config: DiscordChatConfig?,
    private val codec: DiscordMessageCodec,
    private val cleaner: DiscordChatCleaner,
    private val identityResolver: DiscordChatIdentityResolver = DiscordChatIdentityResolver(),
    private val playerIdByDiscordUserId: (String) -> UUID? = { null },
    private val minecraftRenderer: ExternalChatRenderer = ExternalChatRenderer(),
) {
    fun onMessage(event: MessageReceivedEvent) {
        if (ru.arc.staff.StaffDiscordListener.consumeMessage(event)) return
        if (event.author.isBot || event.message.isWebhookMessage) return
        val snapshot = session.snapshot() ?: return
        val (genericMessage, technical) = codec.discordToChannelSync(event.message)
        val portalChannel =
            when (event.channel.id) {
                snapshot.channels.chat.id -> PortalChatChannel.GAME
                snapshot.channels.general.id -> PortalChatChannel.COMMUNITY
                else -> null
            }
        val linkedPlayerUuid = playerIdByDiscordUserId(event.author.id)
        val author = inboundAuthor(event)
        if (portalChannel == PortalChatChannel.GAME && genericMessage.isNotBlank()) {
            ProxyGlobalChat.service.record(
                source = ProxyGlobalChatSource.DISCORD,
                author = author,
                playerUuid = linkedPlayerUuid,
                content = codec.discordToMinecraft(event.message),
                timestampMillis = event.message.timeCreated.toInstant().toEpochMilli(),
            )
        }
        if (portalChannel != null && genericMessage.isNotBlank()) {
            Velocity.portalBridge?.publishChat(
                PortalChatMessage(
                    sourceEventId = "discord:${event.channel.id}:${event.messageId}",
                    source = PortalChatSource.DISCORD,
                    channel = portalChannel,
                    authorUuid = linkedPlayerUuid,
                    authorName = author,
                    content = genericMessage,
                    createdAt = event.message.timeCreated.toInstant().toEpochMilli(),
                ),
            )
        }
        if (genericMessage.isNotBlank() &&
            Velocity.channelSync?.relayDiscord(
                DiscordSyncMessage(
                    channelId = event.channel.id,
                    messageId = event.messageId,
                    sender = inboundAuthor(event),
                    text = genericMessage,
                    replyToMessageId = event.message.messageReference?.messageId,
                    technical = technical,
                ),
            ) == true
        ) {
            return
        }
        when (event.channel.id) {
            snapshot.channels.chat.id -> relayChatInbound(event, linkedPlayerUuid)
            snapshot.channels.general.id -> relayGeneralInbound(event)
        }
    }

    fun onMessageUpdate(event: MessageUpdateEvent) {
        if (ru.arc.staff.StaffBridgeModule.protectedDiscordChannel(event.channel.id) ||
            ru.arc.staff.StaffDiscordListener.isCommandMessage(event.message.contentRaw)) return
        if (event.author.isBot || event.message.isWebhookMessage) return
        val (text, technical) = codec.discordToChannelSync(event.message)
        if (text.isBlank()) return
        Velocity.channelSync?.editDiscord(
            DiscordSyncMessage(
                channelId = event.channel.id,
                messageId = event.messageId,
                sender = identityResolver.resolve(
                    discordUserId = event.author.id,
                    discordDisplayName = event.member?.effectiveName ?: event.author.effectiveName,
                ),
                text = text,
                replyToMessageId = event.message.messageReference?.messageId,
                technical = technical,
            ),
        )
    }

    fun onMessageDelete(event: MessageDeleteEvent) {
        Velocity.channelSync?.deleteDiscord(event.channel.id, event.messageId)
    }

    fun sendChatMessage(
        message: String,
        allowedUserMentionIds: Set<String> = emptySet(),
        photo: DiscordBridgePhoto? = null,
    ) {
        val snapshot = session.snapshot() ?: return
        sendBounded(
            snapshot.channels.chat,
            codec.minecraftToDiscord(message, snapshot.channels.chat.guild),
            allowedUserMentionIds,
            photo,
        )
    }

    /** Sends fixed-authorship text literally, without running player/role mention rewriting. */
    fun sendCodexChatMessage(message: String): Boolean {
        val snapshot = session.snapshot() ?: return false
        return try {
            sendBounded(snapshot.channels.chat, message, emptySet())
            true
        } catch (error: Exception) {
            log.warn("Failed to queue Codex global chat message: {}", error.javaClass.simpleName)
            false
        }
    }

    fun sendGeneralMessage(
        message: String,
        allowedUserMentionIds: Set<String> = emptySet(),
        photo: DiscordBridgePhoto? = null,
    ) {
        val snapshot = session.snapshot() ?: return
        sendBounded(
            snapshot.channels.general,
            codec.minecraftToDiscord(message, snapshot.channels.general.guild),
            allowedUserMentionIds,
            photo,
        )
    }

    fun clearChat(channelId: String) {
        if (session.isReady()) cleaner.start(channelId)
    }

    fun stopClearTask(channelId: String) {
        cleaner.stop(channelId)
    }

    private fun relayChatInbound(event: MessageReceivedEvent, linkedPlayerUuid: UUID?) {
        val configured = config ?: return
        val activeSession = session.snapshot() ?: return
        val author = inboundAuthor(event)
        val messageText = codec.discordToMinecraft(event.message)
        if (messageText.isBlank()) return
        log.info("Discord chat relay from user={} chars={}", event.author.id, messageText.length)

        val referenced = event.message.referencedMessage
        val quotedPlayerUuid = referenced?.let { playerIdByDiscordUserId(it.author.id) }
        minecraftRenderer.render(
            linkedPlayerUuid,
            author,
            codec.minecraftBody(messageText),
            ::Pair,
        ).thenAccept { (sender, body) ->
            if (session.snapshot() !== activeSession) return@thenAccept
            val plain = configured.minecraftMessage(author, body, sender)
            val reply = referenced?.let { original ->
                val replyAuthor =
                    identityResolver.resolve(
                        discordUserId = original.author.id,
                        discordDisplayName = original.member?.effectiveName ?: original.author.effectiveName,
                    )
                val preview =
                    DiscordTextSafety.plain(codec.discordToMinecraft(original), REPLY_PREVIEW_LENGTH)
                        .ifBlank { "вложение" }
                configured.minecraftReplyMessage(author, replyAuthor, preview, body, sender)
            }
            Velocity.plugin?.sendChatToAll(linkedPlayerUuid) { viewer ->
                if (reply == null || (quotedPlayerUuid != null && ProxyIgnores.ignores(viewer, quotedPlayerUuid))) plain else reply
            }
        }.exceptionally { error ->
            log.warn("Could not render Discord chat for user={}", event.author.id, error)
            null
        }

        relayTelegram(event, configured, author, general = false)

        val proxy = Velocity.proxyServer ?: return
        val botId = event.jda.selfUser.id
        ChatIngress.onDiscordInbound(
            proxyServer = proxy,
            playerName = author,
            messageText = messageText,
            replyToBot = referenced?.author?.id == botId,
            replyToPlayer =
                referenced?.author?.takeIf { it.id != botId }?.let { referencedAuthor ->
                    identityResolver.resolve(
                        discordUserId = referencedAuthor.id,
                        discordDisplayName = referencedAuthor.name,
                    )
                },
        )
    }

    private fun relayGeneralInbound(event: MessageReceivedEvent) {
        val configured = config ?: return
        if (codec.discordToMinecraft(event.message).isBlank()) return
        relayTelegram(event, configured, inboundAuthor(event), general = true)
    }

    private fun relayTelegram(
        event: MessageReceivedEvent,
        configured: DiscordChatConfig,
        author: String,
        general: Boolean,
    ) {
        val telegram = Velocity.telegramBot ?: return
        val escapedAuthor = telegramHtmlEscape(author)
        fun format(sender: String, body: String) = if (body.isBlank()) sender else configured.telegramMessage(sender, body)
        fun sendText(text: String) {
            if (general) telegram.sendGeneralMessage(text, TelegramParseMode.HTML)
            else telegram.sendChatMessage(text, TelegramParseMode.HTML)
        }

        val photos = buildMap {
            event.message.attachments.forEach { attachment ->
                telegramPhotoName(attachment)?.let { put(attachment, it) }
            }
        }
        val translated = translateForTelegram(event, author, photos.keys)
        val formatted = format(escapedAuthor, translated.text)
        if (photos.isEmpty()) {
            sendText(formatted)
            return
        }

        val plainCaption = format(author, translated.plainText)
        val caption = formatted.takeIf { plainCaption.codePointCount(0, plainCaption.length) <= TELEGRAM_CAPTION_LIMIT }
        if (caption == null) sendText(formatted)

        Tasks.scheduler.runAsync {
            var pendingCaption = caption
            val failed = mutableListOf<Message.Attachment>()
            // Wait for each upload before downloading the next photo or consuming the caption.
            photos.entries.fold(CompletableFuture.completedFuture(Unit)) { previous, (attachment, fileName) ->
                previous.thenCompose {
                    attachment.proxy.withClient(event.jda.httpClient).download()
                }.thenCompose { stream ->
                    val bytes = stream.use { it.readNBytes(MAX_BRIDGE_PHOTO_BYTES + 1) }
                    require(bytes.size in 1..MAX_BRIDGE_PHOTO_BYTES) { "Discord photo size outside Telegram limits" }
                    telegram.sendBridgePhoto(general, bytes, pendingCaption, attachment.isSpoiler, fileName)
                }.handle { _, failure ->
                    if (failure == null) {
                        pendingCaption = null
                    } else {
                        failed += attachment
                        log.warn(
                            "Discord photo relay failed message={} cause={}",
                            event.messageId,
                            (failure.cause ?: failure).javaClass.simpleName,
                        )
                    }
                }
            }.thenRun {
                if (pendingCaption != null) {
                    sendText(format(escapedAuthor, translateForTelegram(event, author).text))
                } else if (failed.isNotEmpty()) {
                    val links = failed.joinToString("\n") { "📎 ${telegramHtmlEscape(it.fileName)}: ${telegramHtmlEscape(it.url)}" }
                    sendText(format(escapedAuthor, links))
                }
            }
        }
    }

    private fun telegramPhotoName(attachment: Message.Attachment): String? {
        if (!attachment.isImage || attachment.isEphemeral || attachment.size !in 1..MAX_BRIDGE_PHOTO_BYTES) return null
        val width = attachment.width
        val height = attachment.height
        if (minOf(width, height) <= 0 || width.toLong() + height > 10_000 || maxOf(width, height) > 20L * minOf(width, height)) {
            return null
        }
        return when (attachment.contentType?.substringBefore(';')?.lowercase() ?: attachment.fileExtension?.lowercase()) {
            "image/jpeg", "jpg", "jpeg" -> "photo.jpg"
            "image/png", "png" -> "photo.png"
            "image/webp", "webp" -> "photo.webp"
            else -> null
        }
    }

    private fun translateForTelegram(
        event: MessageReceivedEvent,
        author: String,
        excludedAttachments: Set<Message.Attachment> = emptySet(),
    ) =
        codec.discordToChannelSync(event.message, excludedAttachments).let { (text, technical) ->
            ChannelSyncModule.textCodec().discordToTelegram(
                DiscordSyncMessage(
                    channelId = event.channel.id,
                    messageId = event.messageId,
                    sender = author,
                    text = text,
                    technical = technical,
                ),
            )
        }

    private fun inboundAuthor(event: MessageReceivedEvent): String =
        identityResolver.resolve(
            discordUserId = event.author.id,
            discordDisplayName = event.member?.effectiveName ?: event.author.effectiveName,
        )

    private fun sendBounded(
        channel: TextChannel,
        message: String,
        allowedUserMentionIds: Set<String>,
        photo: DiscordBridgePhoto? = null,
    ) {
        splitMessage(message).forEachIndexed { index, part ->
            val attachment = photo?.takeIf { index == 0 }
            fun failed(error: Throwable) {
                log.warn("Failed to send Discord bridge message photo={} cause={}", attachment != null, error.javaClass.simpleName)
                // Retry as text only on a definite rejection, never after an ambiguous transport failure.
                if (attachment != null && (error is PermissionException || error is IllegalArgumentException ||
                        (error is ErrorResponseException && !error.isServerError))) {
                    val fallback = attachment.sourceLink?.let { "$part\n$it" } ?: part
                    sendBounded(channel, fallback, allowedUserMentionIds)
                }
            }
            try {
                channel.sendMessage(codec.messageData(part, allowedUserMentionIds, attachment?.upload)).queue(
                    { sent -> if (attachment != null) log.info("Discord bridge photo sent message={}", sent.id) },
                    ::failed,
                )
            } catch (error: RuntimeException) {
                if (attachment == null) throw error
                failed(error)
            }
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(DiscordChatService::class.java)
        private const val DISCORD_MESSAGE_LIMIT = 2_000
        private const val REPLY_PREVIEW_LENGTH = 80
        private const val TELEGRAM_CAPTION_LIMIT = 1_024

        internal fun splitMessage(message: String): List<String> {
            val remaining = ArrayDeque(message.trim().lines())
            val chunks = mutableListOf<String>()
            var current = StringBuilder()
            while (remaining.isNotEmpty()) {
                var line = remaining.removeFirst()
                while (line.length > DISCORD_MESSAGE_LIMIT) {
                    if (current.isNotEmpty()) {
                        chunks += current.toString()
                        current = StringBuilder()
                    }
                    var splitAt = DISCORD_MESSAGE_LIMIT
                    if (line[splitAt - 1].isHighSurrogate() && line[splitAt].isLowSurrogate()) {
                        splitAt--
                    }
                    chunks += line.take(splitAt)
                    line = line.drop(splitAt)
                }
                val separator = if (current.isEmpty()) "" else "\n"
                if (current.length + separator.length + line.length > DISCORD_MESSAGE_LIMIT) {
                    chunks += current.toString()
                    current = StringBuilder(line)
                } else {
                    current.append(separator).append(line)
                }
            }
            if (current.isNotEmpty()) chunks += current.toString()
            return chunks.filter(String::isNotBlank)
        }
    }
}
