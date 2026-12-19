package ru.arc.discord

import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.entities.Mentions
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion
import net.dv8tion.jda.api.events.message.MessageReceivedEvent
import net.dv8tion.jda.api.utils.NamedAttachmentProxy
import net.kyori.adventure.text.Component
import okhttp3.OkHttpClient
import org.telegram.telegrambots.meta.api.objects.Message as TelegramMessage
import ru.arc.chat.ExternalChatMeta
import ru.arc.chat.ExternalChatRenderer
import ru.arc.chat.ProxyGlobalChat
import ru.arc.chat.ProxyGlobalChatService
import ru.arc.chat.ProxyGlobalChatSource
import ru.arc.config.Config
import ru.arc.config.EmptyConfig
import ru.arc.core.Tasks
import ru.arc.core.TestTaskScheduler
import ru.arc.ignore.ProxyIgnores
import ru.arc.ops.TelegramParseMode
import ru.arc.portal.PortalBridgeService
import ru.arc.telegram.MAX_BRIDGE_PHOTO_BYTES
import ru.arc.telegram.TelegramBot
import ru.arc.util.TextUtils
import ru.arc.velocity.Velocity
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture

class DiscordTelegramPhotoRelayTest : FreeSpec({
    "a Discord reply hides the author or only the quoted text for the corresponding Minecraft viewer" {
        val senderId = UUID.randomUUID()
        val quotedId = UUID.randomUUID()
        val ignoresSender = mockk<Player>(relaxed = true)
        val ignoresQuote = mockk<Player>(relaxed = true)
        val observer = mockk<Player>(relaxed = true)
        val proxy = mockk<ProxyServer> {
            every { allPlayers } returns listOf(ignoresSender, ignoresQuote, observer)
        }
        val event = messageEvent("chat", "answer", emptyList())
        val quoted = messageEvent("chat", "earlier", emptyList()).message
        val quotedAuthor = mockk<User> {
            every { id } returns "789"
            every { effectiveName } returns "Other"
        }
        every { quoted.author } returns quotedAuthor
        every { quoted.member } returns null
        val answer = event.message
        every { answer.referencedMessage } returns quoted
        val telegram = photoBot()
        val previousPlugin = Velocity.plugin
        mockkObject(ProxyIgnores)
        try {
            every { ProxyIgnores.ignores(any(), any()) } answers {
                (firstArg<Player>() === ignoresSender && secondArg<UUID>() == senderId) ||
                    (firstArg<Player>() === ignoresQuote && secondArg<UUID>() == quotedId)
            }
            Velocity.plugin = Velocity(proxy, mockk(), Path.of("."))
            withTelegramBot(telegram, mapOf("123" to senderId, "789" to quotedId)) { service, _ ->
                service.onMessage(event)
            }
        } finally {
            Velocity.plugin = previousPlugin
            unmockkObject(ProxyIgnores)
        }

        verify(exactly = 0) { ignoresSender.sendMessage(any<Component>()) }
        verify(exactly = 1) { ignoresQuote.sendMessage(match<Component> { TextUtils.plain(it) == "Alex & Co » answer" }) }
        verify(exactly = 1) { observer.sendMessage(match<Component> { TextUtils.plain(it) == "Alex & Co ← Other [earlier] answer" }) }
        verify(exactly = 1) { telegram.sendChatMessage("Alex &amp; Co » answer", TelegramParseMode.HTML) }
    }

    "downloads a Discord general photo and preserves an HTML caption at Telegram's character limit" {
        val bytes = byteArrayOf(1, 2, 3)
        val stream = TrackingStream(bytes)
        val pendingDownload = CompletableFuture<InputStream>()
        val downloadProxy = proxyFor(pendingDownload)
        val photo = attachment("photo.png", downloadProxy)
        val emoji = "📸".repeat(1_024 - "Alex & Co » Caption <3 ".length)
        val event = messageEvent("general", "Caption <3 $emoji", listOf(photo))
        val client = event.jda.httpClient
        val telegram = photoBot()

        withTelegramBot(telegram) { service, scheduler ->
            service.onMessage(event)
            verify(exactly = 0) { downloadProxy.download() }
            scheduler.executeImmediate()
            verify(exactly = 1) { downloadProxy.withClient(client) }
            verify(exactly = 1) { downloadProxy.download() }
            verify(exactly = 0) { telegram.sendBridgePhoto(any(), any(), any(), any(), any()) }
            pendingDownload.complete(stream)
        }

        stream.closed shouldBe true
        val caption = "Alex &amp; Co » Caption &lt;3 $emoji"
        verify(exactly = 1) { telegram.sendBridgePhoto(true, bytes, caption, false, "photo.png") }
        verify(exactly = 0) { telegram.sendGeneralMessage(any(), any()) }
    }

    "two general JPEGs without text carry the author once and wait for each upload" {
        val first = byteArrayOf(1)
        val second = byteArrayOf(2)
        val firstUpload = CompletableFuture<TelegramMessage>()
        val secondProxy = proxyFor(CompletableFuture.completedFuture(TrackingStream(second)))
        val photos = listOf(
            attachment("first.jpeg", proxyFor(CompletableFuture.completedFuture(TrackingStream(first)))),
            attachment("second.jpg", secondProxy, spoiler = true),
        )
        val telegram = photoBot()
        every { telegram.sendBridgePhoto(true, first, "Alex &amp; Co", false, "photo.jpg") } returns firstUpload

        withTelegramBot(telegram) { service, scheduler ->
            service.onMessage(messageEvent("general", "", photos))
            scheduler.executeImmediate()
            verify(exactly = 1) { telegram.sendBridgePhoto(true, first, "Alex &amp; Co", false, "photo.jpg") }
            verify(exactly = 0) { secondProxy.download() }
            firstUpload.complete(TelegramMessage())
        }

        verify(exactly = 1) { secondProxy.download() }
        verify(exactly = 1) { telegram.sendBridgePhoto(true, second, null, true, "photo.jpg") }
        verify(exactly = 0) { telegram.sendGeneralMessage(any(), any()) }
    }

    "game chat sends a long caption separately and keeps the existing game and portal text" {
        val bytes = byteArrayOf(1)
        val longText = "line ".repeat(220).trimEnd()
        val docProxy = mockk<NamedAttachmentProxy>()
        val photo = attachment("photo.png", proxyFor(CompletableFuture.completedFuture(TrackingStream(bytes))))
        val doc = attachment("guide.pdf", docProxy, image = false)
        val portal = mockk<PortalBridgeService>(relaxed = true)
        val history = mockk<ProxyGlobalChatService>(relaxed = true)
        val previousPortal = Velocity.portalBridge
        val telegram = photoBot()

        mockkObject(ProxyGlobalChat)
        try {
            every { ProxyGlobalChat.service } returns history
            Velocity.portalBridge = portal
            withTelegramBot(telegram) { service, scheduler ->
                service.onMessage(messageEvent("chat", longText, listOf(photo, doc)))
                scheduler.executeImmediate()
            }
        } finally {
            Velocity.portalBridge = previousPortal
            unmockkObject(ProxyGlobalChat)
        }

        val original = "$longText\n📎 photo.png: ${photo.url}\n📎 guide.pdf: ${doc.url}"
        verify(exactly = 1) { history.record(ProxyGlobalChatSource.DISCORD, "Alex & Co", null, original, any()) }
        verify(exactly = 1) { portal.publishChat(match { it.content == original }) }
        verify(exactly = 0) { docProxy.download() }
        verify(exactly = 1) { telegram.sendBridgePhoto(false, bytes, null, false, "photo.png") }
        val text = "Alex &amp; Co » $longText\n📎 guide.pdf: ${doc.url}"
        verify(exactly = 1) { telegram.sendChatMessage(text, TelegramParseMode.HTML) }
        verify(exactly = 0) { telegram.sendGeneralMessage(any(), any()) }
    }

    "continues after download and upload failures and relays only the failed photo links" {
        val rejected = byteArrayOf(1)
        val accepted = byteArrayOf(2)
        val missing = attachment("missing.jpg", proxyFor(CompletableFuture.failedFuture(IOException("download failed"))))
        val webp = attachment("rejected.webp", proxyFor(CompletableFuture.completedFuture(TrackingStream(rejected))))
        val png = attachment("accepted.png", proxyFor(CompletableFuture.completedFuture(TrackingStream(accepted))))
        val telegram = photoBot()
        every { telegram.sendBridgePhoto(true, rejected, any(), false, "photo.webp") } returns
            CompletableFuture.failedFuture(IOException("upload rejected"))

        withTelegramBot(telegram) { service, scheduler ->
            service.onMessage(messageEvent("general", "hello", listOf(missing, webp, png)))
            scheduler.executeImmediate()
        }

        verify(exactly = 1) { telegram.sendBridgePhoto(true, rejected, "Alex &amp; Co » hello", false, "photo.webp") }
        verify(exactly = 1) { telegram.sendBridgePhoto(true, accepted, "Alex &amp; Co » hello", false, "photo.png") }
        val links = "Alex &amp; Co » 📎 missing.jpg: ${missing.url}\n📎 rejected.webp: ${webp.url}"
        verify(exactly = 1) { telegram.sendGeneralMessage(links, TelegramParseMode.HTML) }
        verify(exactly = 1) { telegram.sendGeneralMessage(any(), any()) }
    }

    "rejects an oversized stream and preserves the message and both original links" {
        val oversized = TrackingStream(ByteArray(MAX_BRIDGE_PHOTO_BYTES + 1))
        val largeProxy = mockk<NamedAttachmentProxy>()
        val streamPhoto = attachment("stream.png", proxyFor(CompletableFuture.completedFuture(oversized)))
        val largePhoto = attachment("large.png", largeProxy, declaredSize = MAX_BRIDGE_PHOTO_BYTES + 1)
        val telegram = photoBot()

        withTelegramBot(telegram) { service, scheduler ->
            service.onMessage(messageEvent("general", "hello", listOf(streamPhoto, largePhoto)))
            scheduler.executeImmediate()
        }

        oversized.closed shouldBe true
        verify(exactly = 0) { largeProxy.download() }
        verify(exactly = 0) { telegram.sendBridgePhoto(any(), any(), any(), any(), any()) }
        val original = "Alex &amp; Co » hello\n📎 stream.png: ${streamPhoto.url}\n📎 large.png: ${largePhoto.url}"
        verify(exactly = 1) { telegram.sendGeneralMessage(original, TelegramParseMode.HTML) }
        verify(exactly = 1) { telegram.sendGeneralMessage(any(), any()) }
    }
})

private fun photoBot(): TelegramBot = mockk(relaxed = true) {
    every { sendBridgePhoto(any(), any(), any(), any(), any()) } returns CompletableFuture.completedFuture(TelegramMessage())
}

private fun proxyFor(downloadResult: CompletableFuture<InputStream>): NamedAttachmentProxy = mockk {
    every { withClient(any()) } returns this
    every { download() } returns downloadResult
}

private fun attachment(
    name: String,
    photoProxy: NamedAttachmentProxy,
    image: Boolean = true,
    spoiler: Boolean = false,
    declaredSize: Int = 64,
): Message.Attachment = mockk {
    every { fileName } returns name
    every { url } returns "https://cdn.discordapp.com/attachments/1/2/$name"
    every { isImage } returns image
    every { isEphemeral } returns false
    every { isSpoiler } returns spoiler
    every { contentType } returns when (name.substringAfterLast('.')) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> "application/octet-stream"
    }
    every { size } returns declaredSize
    every { width } returns 16
    every { height } returns 16
    every { proxy } returns photoProxy
}

private fun messageEvent(channelId: String, text: String, attachments: List<Message.Attachment>): MessageReceivedEvent {
    val mentions = mockk<Mentions>(relaxed = true)
    val message = mockk<Message>(relaxed = true) {
        every { contentRaw } returns text
        every { timeCreated } returns OffsetDateTime.parse("2026-07-14T01:02:03Z")
        every { referencedMessage } returns null
        every { this@mockk.attachments } returns attachments
        every { this@mockk.mentions } returns mentions
    }
    val actor = mockk<User> {
        every { id } returns "123"
        every { isBot } returns false
        every { effectiveName } returns "Alex & Co"
    }
    val source = mockk<MessageChannelUnion> { every { id } returns channelId }
    val client = mockk<OkHttpClient>()
    val eventJda = mockk<JDA> { every { httpClient } returns client }
    return mockk {
        every { this@mockk.message } returns message
        every { jda } returns eventJda
        every { messageId } returns "456"
        every { author } returns actor
        every { member } returns null
        every { channel } returns source
    }
}

private fun withTelegramBot(
    telegram: TelegramBot,
    links: Map<String, UUID> = emptyMap(),
    block: (DiscordChatService, TestTaskScheduler) -> Unit,
) {
    val previousTelegram = Velocity.telegramBot
    val game = mockk<TextChannel> { every { id } returns "chat" }
    val general = mockk<TextChannel> { every { id } returns "general" }
    val session = DiscordSession().also { it.activate(mockk(), DiscordChannels(null, null, null, game, general, null)) }
    val config = mockk<Config> {
        every { string("formats.telegram", "") } returns "%player_name% » %message%"
        every { string("formats.minecraft", "") } returns "%player_name% » %message%"
        every { string("formats.minecraft-reply", any()) } returns "%player_name% ← %reply_name% [%reply_preview%] %message%"
    }
    val renderer = ExternalChatRenderer(
        metaProvider = { CompletableFuture.completedFuture(ExternalChatMeta()) },
        configProvider = { EmptyConfig },
    )
    val service = DiscordChatService(
        session, DiscordChatConfig(config), DiscordMessageCodec(), mockk(),
        playerIdByDiscordUserId = links::get,
        minecraftRenderer = renderer,
    )
    val scheduler = TestTaskScheduler()
    try {
        Velocity.telegramBot = telegram
        Tasks.withScheduler(scheduler) { block(service, scheduler) }
    } finally {
        Velocity.telegramBot = previousTelegram
    }
}

private class TrackingStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
    var closed = false
        private set

    override fun close() {
        closed = true
        super.close()
    }
}
