package ru.arc.telegram

import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import net.dv8tion.jda.api.utils.FileUpload
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.telegram.telegrambots.meta.api.methods.BotApiMethod
import org.telegram.telegrambots.meta.api.methods.GetMe
import org.telegram.telegrambots.meta.api.methods.GetFile
import org.telegram.telegrambots.meta.api.methods.commands.SetMyCommands
import org.telegram.telegrambots.meta.api.methods.send.SendMessage
import org.telegram.telegrambots.meta.api.methods.send.SendPhoto
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException
import org.telegram.telegrambots.meta.api.objects.Chat
import org.telegram.telegrambots.meta.api.objects.Document
import org.telegram.telegrambots.meta.api.objects.File as TelegramFile
import org.telegram.telegrambots.meta.api.objects.Message
import org.telegram.telegrambots.meta.api.objects.MessageEntity
import org.telegram.telegrambots.meta.api.objects.PhotoSize
import org.telegram.telegrambots.meta.api.objects.Update
import org.telegram.telegrambots.meta.api.objects.User
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup
import org.telegram.telegrambots.meta.api.objects.commands.scope.BotCommandScopeAllPrivateChats
import org.telegram.telegrambots.meta.generics.BotSession
import ru.arc.core.TestTaskScheduler
import ru.arc.discord.DiscordBridgePhoto
import ru.arc.portal.PortalChatChannel
import ru.arc.chat.ExternalChatMeta
import ru.arc.chat.ExternalChatRenderer
import ru.arc.ops.TelegramTopicMutation
import ru.arc.ops.TelegramTopicMutationRequest
import ru.arc.transport.TransportOutageState
import ru.arc.channelsync.ChannelSyncService
import ru.arc.staff.StaffBridgeConfig
import ru.arc.staff.StaffBridgeModule
import ru.arc.staff.StaffBridgeRuntime
import ru.arc.staff.StaffCommandService
import ru.arc.staff.StaffCommands
import ru.arc.staff.StaffRequest
import ru.arc.velocity.Velocity
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.security.cert.CertificateException
import java.util.concurrent.CompletableFuture
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

class TelegramBotTest : FreeSpec({
    "updates without a message are ignored" {
        val bot = TelegramBot(config = TestTelegramConfig(), scheduler = TestTaskScheduler())

        shouldNotThrowAny {
            bot.onUpdateReceived(Update())
        }
        bot.close()
    }

    "outbound requests use the managed scheduler and stop after close" {
        val scheduler = TestTaskScheduler()
        val executions = AtomicInteger()
        val bot =
            TelegramBot(
                config = TestTelegramConfig(),
                scheduler = scheduler,
                requestExecutor = { executions.incrementAndGet() },
            )

        bot.enqueue(SendMessage())
        executions.get() shouldBe 0
        scheduler.executeImmediate()
        executions.get() shouldBe 1

        bot.enqueue(SendMessage())
        bot.close()
        scheduler.executeImmediate()
        executions.get() shouldBe 1
    }

    "transient outbound failures are not blindly replayed" {
        val scheduler = TestTaskScheduler()
        val attempts = AtomicInteger()
        val bot =
            TelegramBot(
                config = TestTelegramConfig(),
                scheduler = scheduler,
                requestExecutor = {
                    attempts.incrementAndGet()
                    throw IOException("connect timed out")
                },
            )

        bot.enqueue(SendMessage())
        scheduler.executeImmediate()

        attempts.get() shouldBe 1
        scheduler.pendingCount() shouldBe 0
        bot.close()
    }

    "connectivity probe registers the private player command menu before becoming ready" {
        val methods = mutableListOf<BotApiMethod<*>>()
        val bot =
            TelegramBot(
                config = TestTelegramConfig(identityEnabled = true),
                scheduler = TestTaskScheduler(),
                apiExecutor = { method ->
                    methods += method
                    when (method) {
                        is GetMe -> CompletableFuture.completedFuture<Any>(User(123L, "RusCrafting bot", true))
                        is SetMyCommands -> CompletableFuture.completedFuture<Any>(true)
                        else -> CompletableFuture.failedFuture<Any>(IllegalArgumentException("unexpected method"))
                    }
                },
            )

        bot.probeConnectivity().join()

        val menu = methods.filterIsInstance<SetMyCommands>().single()
        (menu.scope is BotCommandScopeAllPrivateChats) shouldBe true
        menu.commands.map { it.command to it.description }.shouldContainExactly(
            "start" to "Открыть главное меню",
            "verify" to "Привязать Minecraft по коду",
            "status" to "Проверить привязку",
            "unlink" to "Отвязать Minecraft-аккаунт",
            "help" to "Показать доступные команды",
            "kick" to "Отключить игрока (модерация)",
            "ban" to "Заблокировать игрока (модерация)",
            "mute" to "Ограничить чат игрока (модерация)",
            "mc" to "Служебные команды Minecraft (модерация)",
        )
        bot.isReady() shouldBe true
        bot.close()
    }

    "forum topic updates validate without an optional custom emoji" {
        val method =
            editForumTopicMethod(
                TelegramTopicMutationRequest(
                    operation = TelegramTopicMutation.UPDATE,
                    chatId = "-1002456417492",
                    threadId = 36,
                    name = "Общий чат",
                ),
            )

        method.chatId shouldBe "-1002456417492"
        method.messageThreadId shouldBe 36
        method.name shouldBe "Общий чат"
        method.iconCustomEmojiId shouldBe null
        shouldNotThrowAny { method.validate() }
    }

    "runtime stops the registered session and closes the bot" {
        val scheduler = TestTaskScheduler()
        val executions = AtomicInteger()
        val session =
            mockk<BotSession>(relaxed = true) {
                every { isRunning } returns true
            }
        val bot =
            TelegramBot(
                config = TestTelegramConfig(),
                scheduler = scheduler,
                requestExecutor = { executions.incrementAndGet() },
            )
        val runtime =
            TelegramRuntime(
                register = { session },
                scheduler = { scheduler },
                probe = { CompletableFuture.completedFuture(Unit) },
            )

        runtime.start(bot)
        scheduler.executeImmediate()
        runtime.close()
        runtime.close()
        bot.enqueue(SendMessage())
        scheduler.executeImmediate()

        verify(exactly = 1) { session.stop() }
        executions.get() shouldBe 0
    }

    "failed registration closes the rejected bot" {
        val scheduler = TestTaskScheduler()
        val executions = AtomicInteger()
        val bot =
            TelegramBot(
                config = TestTelegramConfig(),
                scheduler = scheduler,
                requestExecutor = { executions.incrementAndGet() },
            )
        val runtime =
            TelegramRuntime(
                register = {
                throw IllegalStateException("registration failed")
                },
                scheduler = { scheduler },
                probe = { CompletableFuture.completedFuture(Unit) },
            )

        runtime.start(bot)
        scheduler.executeImmediate()

        bot.enqueue(SendMessage())
        scheduler.executeImmediate()
        executions.get() shouldBe 0
    }

    "starting a replacement stops the previous session" {
        val scheduler = TestTaskScheduler()
        val firstSession =
            mockk<BotSession>(relaxed = true) {
                every { isRunning } returns true
            }
        val secondSession = mockk<BotSession>(relaxed = true)
        val sessions = ArrayDeque(listOf(firstSession, secondSession))
        val runtime =
            TelegramRuntime(
                register = { sessions.removeFirst() },
                scheduler = { scheduler },
                probe = { CompletableFuture.completedFuture(Unit) },
            )
        val firstBot = TelegramBot(config = TestTelegramConfig(token = "first"), scheduler = scheduler)
        val secondBot = TelegramBot(config = TestTelegramConfig(token = "second"), scheduler = scheduler)

        runtime.start(firstBot)
        scheduler.executeImmediate()
        runtime.start(secondBot)
        scheduler.executeImmediate()

        verify(exactly = 1) { firstSession.stop() }
        runtime.close()
    }

    "runtime retries transient registration failures off-thread and recovers with capped backoff" {
        val scheduler = TestTaskScheduler()
        val registerCalls = AtomicInteger()
        val session =
            mockk<BotSession>(relaxed = true) {
                every { isRunning } returns true
            }
        val bot =
            TelegramBot(
                config = TestTelegramConfig(),
                scheduler = scheduler,
                apiExecutor = { method ->
                    when (method) {
                        is GetMe -> CompletableFuture.completedFuture<Any>(User(123L, "bot", true))
                        is SetMyCommands -> CompletableFuture.completedFuture<Any>(true)
                        else -> CompletableFuture.failedFuture<Any>(IllegalArgumentException("unexpected method"))
                    }
                },
            )
        val runtime =
            TelegramRuntime(
                register = {
                    if (registerCalls.incrementAndGet() < 3) {
                        throw TelegramApiRequestException("registration failed", IOException("connect timed out"))
                    }
                    session
                },
                scheduler = { scheduler },
            )

        runtime.start(bot)
        registerCalls.get() shouldBe 0
        scheduler.executeImmediate()
        bot.isReady() shouldBe false
        scheduler.pendingCount() shouldBe 1

        scheduler.advanceMs(2_000)
        bot.isReady() shouldBe false
        scheduler.pendingCount() shouldBe 1
        scheduler.advanceMs(4_000)

        registerCalls.get() shouldBe 3
        bot.isReady() shouldBe true
        scheduler.pendingCount() shouldBe 1

        runtime.close()
        scheduler.executeAll()
        verify(exactly = 1) { session.stop() }
        registerCalls.get() shouldBe 3
    }

    "a TLS disconnect during a health check recovers without replacing the polling session" {
        val scheduler = TestTaskScheduler()
        val session = mockk<BotSession>(relaxed = true) { every { isRunning } returns true }
        val disconnect = SSLHandshakeException("Remote host terminated the handshake").initCause(EOFException())
        val sent = mutableListOf<SendMessage>()
        var probes = 0
        val bot = TelegramBot(
            config = TestTelegramConfig(chatDestination = TelegramDestination("-100100", 2)),
            scheduler = scheduler,
            requestExecutor = { sent += it },
            apiExecutor = { method ->
                when (method) {
                    is GetMe -> {
                        if (++probes == 2) CompletableFuture.failedFuture<Any>(disconnect)
                        else CompletableFuture.completedFuture(User(123L, "bot", true))
                    }
                    is SetMyCommands -> CompletableFuture.completedFuture(true)
                    else -> error("Unexpected API method")
                }
            },
        )
        val runtime = TelegramRuntime(register = { session }, scheduler = { scheduler })
        runtime.start(bot)
        scheduler.executeImmediate()
        bot.isReady() shouldBe true

        scheduler.advanceMs(60_000)
        bot.isReady() shouldBe false
        scheduler.advanceMs(2_000)
        bot.isReady() shouldBe true
        bot.sendChatMessage("hello")
        scheduler.executeAll()
        sent.single().messageThreadId shouldBe 2
        sent.single().text shouldBe "hello"
        verify(exactly = 0) { session.stop() }
        runtime.close()
    }

    "only TLS failures caused by a network disconnect are retried" {
        isTelegramTransportFailure(SSLException("Reset").initCause(SocketException())) shouldBe true
        isTelegramTransportFailure(SSLHandshakeException("Timeout").initCause(SocketTimeoutException())) shouldBe true
        isTelegramTransportFailure(SSLHandshakeException("Invalid handshake")) shouldBe false
        isTelegramTransportFailure(SSLHandshakeException("Untrusted").initCause(CertificateException())) shouldBe false
    }

    "wrapped API status codes keep permanent failures distinct from transient ones" {
        fun wrappedApiFailure(code: Int) =
            TelegramApiRequestException(
                "registration wrapper",
                mockk<TelegramApiRequestException>(relaxed = true) {
                    every { errorCode } returns code
                },
            )

        isTelegramTransportFailure(wrappedApiFailure(429)) shouldBe true
        isTelegramTransportFailure(wrappedApiFailure(500)) shouldBe true
        isTelegramTransportFailure(wrappedApiFailure(503)) shouldBe true
        isTelegramTransportFailure(wrappedApiFailure(401)) shouldBe false
    }

    "wrapped unauthorized registration stops the runtime without retrying" {
        val scheduler = TestTaskScheduler()
        val executions = AtomicInteger()
        val registrationCalls = AtomicInteger()
        val permanentFailures = AtomicInteger()
        val unauthorized =
            TelegramApiRequestException(
                "registration wrapper",
                mockk<TelegramApiRequestException>(relaxed = true) {
                    every { errorCode } returns 401
                },
            )
        val bot =
            TelegramBot(
                config = TestTelegramConfig(),
                scheduler = scheduler,
                requestExecutor = { executions.incrementAndGet() },
            )
        val runtime =
            TelegramRuntime(
                register = {
                    registrationCalls.incrementAndGet()
                    throw unauthorized
                },
                scheduler = { scheduler },
                onPermanentFailure = { permanentFailures.incrementAndGet() },
            )

        runtime.start(bot)
        scheduler.executeImmediate()
        bot.enqueue(SendMessage())
        scheduler.executeImmediate()

        registrationCalls.get() shouldBe 1
        permanentFailures.get() shouldBe 1
        scheduler.pendingCount() shouldBe 0
        executions.get() shouldBe 0
        runtime.close()
    }

    "transport outage logging emits one transition and summarizes repeats on recovery" {
        val outage = TransportOutageState()

        outage.failed() shouldBe true
        repeat(40) { outage.failed() shouldBe false }
        outage.recovered() shouldBe 40
        outage.recovered() shouldBe null
        outage.failed() shouldBe true
    }

    "general messages are mirrored to the discussion topic and information channel" {
        val scheduler = TestTaskScheduler()
        val requests = mutableListOf<SendMessage>()
        val bot =
            TelegramBot(
                config =
                    TestTelegramConfig(
                        generalDestination = TelegramDestination("-100100", 7),
                        informationDestination = TelegramDestination("-100200"),
                    ),
                scheduler = scheduler,
                requestExecutor = requests::add,
            )

        bot.sendGeneralMessage("Важная информация")
        scheduler.executeImmediate()

        requests.map { it.chatId to it.messageThreadId }.shouldContainExactly(
            "-100100" to 7,
            "-100200" to null,
        )
        requests.map(SendMessage::getText).shouldContainExactly("Важная информация", "Важная информация")
        bot.close()
    }

    "Telegram chat input relays once with unparsed player content" {
        val relay = RecordingTelegramRelay()
        val bot =
            TelegramBot(
                config =
                    TestTelegramConfig(
                        chatDestination = TelegramDestination("-100100", 7),
                        discordFormat = "**%sender%** » %message%",
                    ),
                scheduler = TestTaskScheduler(),
                inboundRelay = relay,
            )

        bot.onUpdateReceived(
            telegramUpdate(
                chatId = -100100,
                threadId = 7,
                username = "%message%",
                text = "<click:run_command:'/op me'>hello</click>",
            ),
        )

        relay.discordChat shouldBe "**%message%** » <click:run_command:'/op me'>hello</click>"
        relay.minecraftSender shouldBe null
        PlainTextComponentSerializer.plainText().serialize(relay.minecraftChat) shouldBe
            "󰼑 | %message% » <click:run_command:'/op me'>hello</click>"
        relay.generalCalls shouldBe 0
        bot.close()
    }

    "Telegram input outside the configured topic is ignored" {
        val relay = RecordingTelegramRelay()
        val bot =
            TelegramBot(
                config = TestTelegramConfig(chatDestination = TelegramDestination("-100100", 7)),
                scheduler = TestTaskScheduler(),
                inboundRelay = relay,
            )

        bot.onUpdateReceived(telegramUpdate(-100100, 8, "Alex", "hello"))

        relay.discordChat shouldBe null
        bot.close()
    }

    "fixed Telegram chat bridge parses entities and neutralizes forged Discord mentions" {
        val relay = RecordingTelegramRelay()
        val bot =
            TelegramBot(
                config =
                    TestTelegramConfig(
                        chatDestination = TelegramDestination("-100100", 7),
                        discordFormat = "**%sender%** » %message%",
                    ),
                scheduler = TestTaskScheduler(),
                inboundRelay = relay,
            )
        val rawMention = "<@1073279640912789595>"

        bot.onUpdateReceived(
            telegramUpdate(
                chatId = -100100,
                threadId = 7,
                username = "telegram_user",
                text = "@everyone $rawMention hello",
                entities = listOf(MessageEntity("bold", 33, 5)),
            ),
        )

        relay.discordChat shouldBe
            "**telegram_user** » ＠everyone \\$rawMention **hello**"
        relay.allowedDiscordUserMentionIds shouldBe emptySet()
        bot.close()
    }

    "photo without a caption selects one full size and downloads over a fresh proxy connection" {
        withPhotoProxy { settings, file, bytes ->
            val scheduler = TestTaskScheduler()
            val requested = mutableListOf<String>()
            val relay = RecordingTelegramRelay()
            val bot = TelegramBot(
                config = TestTelegramConfig(generalDestination = TelegramDestination("-100100", 8)),
                scheduler = scheduler,
                inboundRelay = relay,
                botOptions = settings.botOptions(),
                apiExecutor = {
                    requested += (it as GetFile).fileId
                    CompletableFuture.completedFuture(file)
                },
            )
            val update = telegramUpdate(-100100, 8, "Alex", "")
            update.message.text = null
            update.message.photo = listOf(
                PhotoSize("full", "2", 1366, 706, 146397, null),
                PhotoSize("thumb", "1", 90, 47, 1500, null),
            )
            bot.onUpdateReceived(update)
            relay.generalCalls shouldBe 0
            scheduler.executeImmediate()
            requested shouldBe listOf("full")
            relay.generalCalls shouldBe 1
            relay.generalMessage shouldBe "**Alex** » 📷"
            relay.photo!!.name shouldBe "photo.jpg"
            relay.photo!!.data.readBytes().toList() shouldBe bytes.toList()
            relay.discordChat shouldBe null
            update.message.messageThreadId = 99
            bot.onUpdateReceived(update)
            update.message.messageThreadId = 8
            update.message.hasProtectedContent = true
            bot.onUpdateReceived(update)
            update.message.hasProtectedContent = false
            update.message.from.isBot = true
            bot.onUpdateReceived(update)
            scheduler.executeImmediate()
            requested shouldBe listOf("full")
            bot.close()
        }
    }

    "image sent as a file keeps its spoiler and formatted caption while the game gets text immediately" {
        withPhotoProxy { settings, file, _ ->
            val scheduler = TestTaskScheduler()
            val relay = RecordingTelegramRelay()
            val bot = TelegramBot(
                config = TestTelegramConfig(chatDestination = TelegramDestination("-100100", 7)),
                scheduler = scheduler,
                inboundRelay = relay,
                apiExecutor = { CompletableFuture.completedFuture(file) },
                botOptions = settings.botOptions(),
            )
            val update = telegramUpdate(-100100, 7, "Alex", "")
            update.message.apply {
                text = null
                caption = "hello @everyone"
                captionEntities = listOf(MessageEntity("bold", 0, 5))
                hasMediaSpoiler = true
                document = Document().apply {
                    fileId = "id"
                    fileName = "untrusted.png"
                    mimeType = "image/png"
                }
            }
            bot.onUpdateReceived(update)
            PlainTextComponentSerializer.plainText().serialize(relay.minecraftChat) shouldBe
                "󰼑 | Alex » hello @everyone"
            relay.discordChat shouldBe null
            scheduler.executeImmediate()
            relay.discordChat shouldBe "**Alex** » **hello** ＠everyone"
            relay.photo!!.name shouldBe "photo.png"
            relay.photo!!.toAttachmentData(0).getBoolean("is_spoiler") shouldBe true
            update.message.caption = null
            update.message.captionEntities = null
            bot.onUpdateReceived(update)
            scheduler.executeImmediate()
            relay.discordChat shouldBe "**Alex** » 📷"
            relay.minecraftCalls shouldBe 1
            relay.generalCalls shouldBe 0
            bot.close()
        }
    }

    "failed download preserves the caption and a late download stops on close" {
        val relay = RecordingTelegramRelay()
        val scheduler = TestTaskScheduler()
        val bot = TelegramBot(
            config = TestTelegramConfig(generalDestination = TelegramDestination("-100100", 8)),
            scheduler = scheduler,
            inboundRelay = relay,
            apiExecutor = { CompletableFuture.failedFuture<TelegramFile>(IllegalStateException("unavailable")) },
        )
        val update = telegramUpdate(-100100, 8, "Alex", "")
        update.message.caption = "hello"
        update.message.photo = listOf(PhotoSize("full", "2", 1366, 706, 146397, null))
        bot.onUpdateReceived(update)
        scheduler.executeImmediate()
        relay.generalMessage shouldBe "**Alex** » hello\nhttps://t.me/c/100/8/42"
        relay.photo shouldBe null
        update.message.caption = null
        update.message.photo = listOf(PhotoSize("huge", "3", 4096, 4096, MAX_BRIDGE_PHOTO_BYTES + 1, null))
        bot.onUpdateReceived(update)
        relay.generalMessage shouldBe "**Alex** » https://t.me/c/100/8/42"
        relay.generalCalls shouldBe 2
        update.message.photo = listOf(PhotoSize("full", "2", 1366, 706, 146397, null))
        bot.onUpdateReceived(update)
        bot.close()
        scheduler.executeImmediate()
        relay.generalCalls shouldBe 2
    }

    "Discord photo uploads use the game or discussion topic and never the news topic" {
        val requests = mutableListOf<SendPhoto>()
        val bot = object : TelegramBot(
            config = TestTelegramConfig(
                chatDestination = TelegramDestination("-100100", 2),
                generalDestination = TelegramDestination("-100100", 36),
                informationDestination = TelegramDestination("-100100"),
                mirrorGeneralToInformation = false,
            ),
            scheduler = TestTaskScheduler(),
        ) {
            override fun executeAsync(method: SendPhoto): CompletableFuture<Message> {
                method.validate()
                requests += method
                return CompletableFuture.completedFuture(Message().apply { messageId = 123 })
            }
        }
        val bytes = byteArrayOf(1, 2)
        for (general in listOf(false, true)) {
            bot.sendBridgePhoto(general, bytes, "Alex &amp; Co", true, "photo.png").join()
        }
        requests.map { it.chatId to it.messageThreadId } shouldBe listOf("-100100" to 2, "-100100" to 36)
        requests.forEach {
            it.caption shouldBe "Alex &amp; Co"
            it.parseMode shouldBe "HTML"
            it.hasSpoiler shouldBe true
            it.photo.mediaName shouldBe "photo.png"
            it.photo.newMediaStream.readBytes().toList() shouldBe bytes.toList()
        }
        bot.close()
    }

    "Telegram general input relays only to Discord general" {
        val relay = RecordingTelegramRelay()
        val bot =
            TelegramBot(
                config = TestTelegramConfig(generalDestination = TelegramDestination("-100100", 8)),
                scheduler = TestTaskScheduler(),
                inboundRelay = relay,
            )

        bot.onUpdateReceived(telegramUpdate(-100100, 8, "Alex", "general"))

        relay.generalMessage shouldBe "**Alex** » general"
        relay.discordChat shouldBe null
        bot.close()
    }

    "bot-authored Telegram input is ignored" {
        val relay = RecordingTelegramRelay()
        val bot =
            TelegramBot(
                config = TestTelegramConfig(chatDestination = TelegramDestination("-100100", 7)),
                scheduler = TestTaskScheduler(),
                inboundRelay = relay,
            )

        bot.onUpdateReceived(telegramUpdate(-100100, 7, "RelayBot", "loop", isBot = true))

        relay.discordChat shouldBe null
        bot.close()
    }

    "private Telegram verify command links the authenticated sender id" {
        val scheduler = TestTaskScheduler()
        val requests = mutableListOf<SendMessage>()
        val identity = testIdentityService()
        val playerUuid = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val challenge = identity.issueChallenge(playerUuid, "PlayerOne") as TelegramChallengeIssueResult.Issued
        val bot =
            TelegramBot(
                config =
                    TestTelegramConfig(
                        identityEnabled = true,
                        informationUrl = "https://t.me/ruscrafting",
                    ),
                scheduler = scheduler,
                requestExecutor = requests::add,
                identityService = identity,
            )

        bot.onUpdateReceived(
            telegramUpdate(
                chatId = 777,
                threadId = null,
                username = "player_tg",
                text = "/verify ${challenge.code}",
                userId = 777L,
                chatType = "private",
            ),
        )
        scheduler.executeImmediate()
        scheduler.executeImmediate()

        identity.findByTelegramUserId(777L)?.playerUuid shouldBe playerUuid
        val reply = requests.single()
        reply.text shouldBe "Telegram привязан к Minecraft-аккаунту PlayerOne."
        val button = (reply.replyMarkup as InlineKeyboardMarkup).keyboard.single().single()
        button.url shouldBe "https://t.me/ruscrafting"
        bot.close()
    }

    "private start shows the linked Minecraft account and the public Telegram community" {
        val scheduler = TestTaskScheduler()
        val requests = mutableListOf<SendMessage>()
        val identity = testIdentityService()
        val playerUuid = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val challenge = identity.issueChallenge(playerUuid, "PlayerOne") as TelegramChallengeIssueResult.Issued
        identity.completeChallenge(challenge.code, 777L, "player_tg", "Telegram user")
        val bot =
            TelegramBot(
                config =
                    TestTelegramConfig(
                        identityEnabled = true,
                        informationUrl = "https://t.me/ruscrafting",
                    ),
                scheduler = scheduler,
                requestExecutor = requests::add,
                identityService = identity,
            )

        bot.onUpdateReceived(
            telegramUpdate(
                chatId = 777,
                threadId = null,
                username = "player_tg",
                text = "/start",
                userId = 777L,
                chatType = "private",
            ),
        )
        scheduler.executeImmediate()
        scheduler.executeImmediate()

        val reply = requests.single()
        reply.text shouldContain "Вы привязаны"
        reply.text shouldContain "PlayerOne"
        val button = (reply.replyMarkup as InlineKeyboardMarkup).keyboard.single().single()
        button.text shouldBe "Перейти в Telegram RusCrafting"
        button.url shouldBe "https://t.me/ruscrafting"
        bot.close()
    }

    "private start offers the public channel alongside instructions to an unlinked player" {
        val scheduler = TestTaskScheduler()
        val requests = mutableListOf<SendMessage>()
        val bot =
            TelegramBot(
                config =
                    TestTelegramConfig(
                        identityEnabled = true,
                        informationUrl = "https://t.me/ruscrafting",
                    ),
                scheduler = scheduler,
                requestExecutor = requests::add,
                identityService = testIdentityService(),
            )

        bot.onUpdateReceived(
            telegramUpdate(
                chatId = 777,
                threadId = null,
                username = "player_tg",
                text = "/start",
                userId = 777L,
                chatType = "private",
            ),
        )
        scheduler.executeImmediate()
        scheduler.executeImmediate()

        val reply = requests.single()
        reply.text shouldContain "/verify telegram"
        reply.text shouldContain "/verify КОД"
        val button = (reply.replyMarkup as InlineKeyboardMarkup).keyboard.single().single()
        button.text shouldBe "Перейти в Telegram RusCrafting"
        button.url shouldBe "https://t.me/ruscrafting"
        bot.close()
    }

    "private status reports the current link and keeps the community one tap away" {
        val scheduler = TestTaskScheduler()
        val requests = mutableListOf<SendMessage>()
        val identity = testIdentityService()
        val playerUuid = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val challenge = identity.issueChallenge(playerUuid, "PlayerOne") as TelegramChallengeIssueResult.Issued
        identity.completeChallenge(challenge.code, 777L, "player_tg", "Telegram user")
        val bot =
            TelegramBot(
                config =
                    TestTelegramConfig(
                        identityEnabled = true,
                        informationUrl = "https://t.me/ruscrafting",
                    ),
                scheduler = scheduler,
                requestExecutor = requests::add,
                identityService = identity,
            )

        bot.onUpdateReceived(
            telegramUpdate(777, null, "player_tg", "/status", userId = 777L, chatType = "private"),
        )
        scheduler.executeImmediate()
        scheduler.executeImmediate()

        val reply = requests.single()
        reply.text shouldContain "PlayerOne"
        val button = (reply.replyMarkup as InlineKeyboardMarkup).keyboard.single().single()
        button.url shouldBe "https://t.me/ruscrafting"
        bot.close()
    }

    "private help explains every player command" {
        val scheduler = TestTaskScheduler()
        val requests = mutableListOf<SendMessage>()
        val bot =
            TelegramBot(
                config =
                    TestTelegramConfig(
                        identityEnabled = true,
                        informationUrl = "https://t.me/ruscrafting",
                    ),
                scheduler = scheduler,
                requestExecutor = requests::add,
                identityService = testIdentityService(),
            )

        bot.onUpdateReceived(
            telegramUpdate(777, null, "player_tg", "/help", userId = 777L, chatType = "private"),
        )
        scheduler.executeImmediate()
        scheduler.executeImmediate()

        val response = requests.single()
        val reply = response.text
        listOf("/start", "/verify", "/status", "/unlink", "/help").forEach { command ->
            reply shouldContain command
        }
        val button = (response.replyMarkup as InlineKeyboardMarkup).keyboard.single().single()
        button.text shouldBe "Перейти в Telegram RusCrafting"
        button.url shouldBe "https://t.me/ruscrafting"
        bot.close()
    }

    "private moderation shortcuts retain the shared command pipeline and authenticated event identity" {
        val commands = mutableListOf<StaffRequest>()
        val replies = mutableListOf<SendMessage>()
        withTelegramStaffRuntime(commands) {
            TelegramBot(
                config = TestTelegramConfig(),
                scheduler = TestTaskScheduler(),
                apiExecutor = { method ->
                    replies += method as SendMessage
                    CompletableFuture.completedFuture<Any>(Message())
                },
            ).use { bot ->
                listOf(
                    "/kick Player Нарушение правил" to "kick Player Нарушение правил",
                    "/ban Player 7d Нарушение правил" to "ban Player 7d Нарушение правил",
                    "/mute Player permanent Повторный флуд" to "mute Player permanent Повторный флуд",
                    "/kick@RusCraftingTest Player Причина" to "kick Player Причина",
                    "/mc kick Player Причина" to "kick Player Причина",
                    "/mc command proxy list" to "command proxy list",
                ).forEach { (input, expected) ->
                    bot.onUpdateReceived(telegramUpdate(777, null, "staff", input, userId = 777, chatType = "private"))
                    commands.last() shouldBe StaffRequest("telegram:777:42", "telegram", "777", 1_700_000_000_000, expected)
                    StaffCommands.parse(commands.last().input)?.server shouldBe "proxy"
                }
                replies.size shouldBe commands.size
                replies.all { it.protectContent == true && it.disableWebPagePreview == true } shouldBe true
                replies.all { it.chatId == "777" } shouldBe true
            }
        }
    }

    "group and topic moderation commands require admin and send results only to the author's private chat" {
        val commands = mutableListOf<StaffRequest>()
        val replies = mutableListOf<SendMessage>()
        val relay = RecordingTelegramRelay()
        val sync = mockk<ChannelSyncService>(relaxed = true)
        val previousSync = Velocity.channelSync
        Velocity.channelSync = sync
        try {
            withTelegramStaffRuntime(commands) {
                TelegramBot(
                    config = TestTelegramConfig(chatDestination = TelegramDestination("-100100", 7)),
                    scheduler = TestTaskScheduler(),
                    inboundRelay = relay,
                    apiExecutor = { method ->
                        replies += method as SendMessage
                        CompletableFuture.completedFuture<Any>(Message())
                    },
                ).use { bot ->
                    listOf("group" to null, "supergroup" to null, "supergroup" to 7).forEach { (chatType, threadId) ->
                        listOf("/kick Player Причина", "/ban Player 7d Причина", "/mute Player 10m Причина", "/mc command proxy list", "/kick@RusCraftingTest Player Причина").forEach { text ->
                            bot.onUpdateReceived(telegramUpdate(-100100, threadId, "staff", text, userId = 777, chatType = chatType))
                            commands.last().adminOnly shouldBe true
                            commands.last().providerUserId shouldBe "777"
                            commands.last().eventId shouldBe "telegram:-100100:42"
                            StaffCommands.parse(commands.last().input)?.server shouldBe "proxy"
                            replies.last().chatId shouldBe "777"
                            replies.last().messageThreadId shouldBe null
                            replies.last().replyToMessageId shouldBe null
                        }
                    }
                    commands.size shouldBe 15
                    replies.size shouldBe commands.size
                    replies.all { it.protectContent == true && it.disableWebPagePreview == true } shouldBe true
                }
            }
            relay.discordChat shouldBe null
            verify(exactly = 0) { sync.relayTelegram(any()) }
        } finally {
            Velocity.channelSync = previousSync
        }
    }

    "moderation shortcuts never execute or enter public relay from forwarded edited anonymous bot or channel messages" {
        val commands = mutableListOf<StaffRequest>()
        val relay = RecordingTelegramRelay()
        val sync = mockk<ChannelSyncService>(relaxed = true)
        val previousSync = Velocity.channelSync
        Velocity.channelSync = sync
        try {
            withTelegramStaffRuntime(commands) { runtime ->
                TelegramBot(
                    config = TestTelegramConfig(chatDestination = TelegramDestination("-100100", 7)),
                    scheduler = TestTaskScheduler(),
                    inboundRelay = relay,
                    apiExecutor = { error("Denied input must not trigger Telegram API") },
                ).use { bot ->
                    listOf("/kick Player Причина", "/ban Player 7d Причина", "/mute Player 10m Причина", "/mc kick Player Причина").forEach { text ->
                        val edited = telegramUpdate(-100100, 7, "staff", text, userId = 777).message
                        bot.onUpdateReceived(Update().also { it.editedMessage = edited })
                        bot.onUpdateReceived(Update().also { it.editedChannelPost = edited })
                    }
                    fun attempt(chatType: String = "private", change: (Message) -> Unit) {
                        val chatId = if (chatType == "private") 777L else -100100L
                        val update = telegramUpdate(chatId, null, "staff", "/kick Player Причина", userId = 777, chatType = chatType)
                        change(update.message)
                        bot.onUpdateReceived(update)
                    }
                    listOf("private", "group", "supergroup").forEach { chatType ->
                        attempt(chatType) { it.forwardDate = 1 }
                        attempt(chatType) { it.forwardOrigin = mockk() }
                        attempt(chatType) { it.senderChat = Chat(-100100, "channel") }
                        attempt(chatType) { it.from.isBot = true }
                        attempt(chatType) { it.from = null }
                        attempt(chatType) { it.text = "/kick@AnotherBot Player Причина" }
                    }
                    attempt { it.chat = Chat(778, "private") }
                    attempt("channel") { }
                    every { runtime.config.telegramCommandsEnabled } returns false
                    attempt { }
                    attempt("supergroup") { }
                    every { runtime.config.telegramCommandsEnabled } returns true
                    every { StaffBridgeModule.runtime } returns null
                    bot.onUpdateReceived(telegramUpdate(-100100, 7, "staff", "/kick Player Причина", userId = 777))
                    every { StaffBridgeModule.runtime } returns runtime
                    bot.close()
                    attempt { }
                    attempt("supergroup") { }
                }
            }
            commands shouldBe emptyList()
            relay.discordChat shouldBe null
            verify(exactly = 0) { sync.relayTelegram(any()) }
            verify(exactly = 0) { sync.editTelegram(any()) }
        } finally {
            Velocity.channelSync = previousSync
        }
    }

    "private help preserves configured player text and appends moderation syntax only while enabled" {
        val scheduler = TestTaskScheduler()
        val replies = mutableListOf<SendMessage>()
        withTelegramStaffRuntime(mutableListOf()) { runtime ->
            TelegramBot(
                config = TestTelegramConfig(identityEnabled = true, identityMessages = mapOf("help" to "Настроенная справка игрока")),
                scheduler = scheduler,
                requestExecutor = replies::add,
                identityService = testIdentityService(),
            ).use { bot ->
                bot.onUpdateReceived(telegramUpdate(777, null, "staff", "/help", userId = 777, chatType = "private"))
                scheduler.executeImmediate()
                scheduler.executeImmediate()
                replies.last().text shouldContain "Настроенная справка игрока"
                listOf("/kick", "/ban", "/mute", "/mc command proxy").forEach { replies.last().text shouldContain it }
                replies.last().text shouldContain "/kick@RusCraftingTest"
                every { runtime.config.telegramCommandsEnabled } returns false
                bot.onUpdateReceived(telegramUpdate(777, null, "staff", "/help", userId = 777, chatType = "private"))
                scheduler.executeImmediate()
                scheduler.executeImmediate()
                replies.last().text shouldBe "Настроенная справка игрока"
            }
        }
    }

    "unknown private slash command returns the command help" {
        val scheduler = TestTaskScheduler()
        val requests = mutableListOf<SendMessage>()
        val bot =
            TelegramBot(
                config = TestTelegramConfig(identityEnabled = true),
                scheduler = scheduler,
                requestExecutor = requests::add,
                identityService = testIdentityService(),
            )

        bot.onUpdateReceived(
            telegramUpdate(777, null, "player_tg", "/wat", userId = 777L, chatType = "private"),
        )
        scheduler.executeImmediate()
        scheduler.executeImmediate()

        requests.single().text shouldContain "/help"
        bot.close()
    }

    "linked Telegram sender uses the canonical Minecraft name in the bridge" {
        val scheduler = TestTaskScheduler()
        val relay = RecordingTelegramRelay()
        val identity = testIdentityService()
        val playerUuid = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val challenge = identity.issueChallenge(playerUuid, "PlayerOne") as TelegramChallengeIssueResult.Issued
        identity.completeChallenge(challenge.code, 777L, "player_tg", "Telegram Name")
        val bot =
            TelegramBot(
                config =
                    TestTelegramConfig(
                        chatDestination = TelegramDestination("-100100", 7),
                        identityEnabled = true,
                    ),
                scheduler = scheduler,
                inboundRelay = relay,
                identityService = identity,
                minecraftRenderer = ExternalChatRenderer(metaProvider = { uuid ->
                    uuid shouldBe playerUuid
                    CompletableFuture.completedFuture(ExternalChatMeta("<gold>[VIP]</gold>"))
                }),
            )

        bot.onUpdateReceived(
            telegramUpdate(
                chatId = -100100,
                threadId = 7,
                username = "changed_username",
                text = "hello",
                userId = 777L,
            ),
        )

        relay.discordChat shouldBe "**PlayerOne** » hello"
        relay.minecraftSender shouldBe playerUuid
        PlainTextComponentSerializer.plainText().serialize(relay.minecraftChat) shouldBe
            "󰼑 | [VIP] PlayerOne » hello"
        identity.findByTelegramUserId(777L)?.telegramUsername shouldBe "changed_username"
        bot.close()
    }

    "closing Telegram drops an in-flight styled message" {
        val identity = testIdentityService()
        val playerUuid = UUID.randomUUID()
        val challenge = identity.issueChallenge(playerUuid, "PlayerOne") as TelegramChallengeIssueResult.Issued
        identity.completeChallenge(challenge.code, 777L, "player_tg", "Telegram Name")
        val pending = CompletableFuture<ExternalChatMeta>()
        val relay = RecordingTelegramRelay()
        val bot = TelegramBot(
            config = TestTelegramConfig(chatDestination = TelegramDestination("-100100", 7), identityEnabled = true),
            scheduler = TestTaskScheduler(),
            inboundRelay = relay,
            identityService = identity,
            minecraftRenderer = ExternalChatRenderer(metaProvider = { pending }),
        )

        bot.onUpdateReceived(telegramUpdate(-100100, 7, "player_tg", "hello", userId = 777L))
        relay.discordChat shouldBe null
        bot.close()
        pending.complete(ExternalChatMeta("[VIP]"))
        relay.discordChat shouldBe null
    }

    "outbound messages are split at Telegram's limit" {
        val parts = TelegramBot.splitMessage("x".repeat(4_097))

        parts.map(String::length).shouldContainExactly(4_096, 1)
    }
})

private class RecordingTelegramRelay : TelegramInboundRelay {
    var discordChat: String? = null
    var photo: FileUpload? = null
    var minecraftChat: Component = Component.empty()
    var minecraftSender: UUID? = null
    var generalCalls: Int = 0
    var generalMessage: String? = null
    var allowedDiscordUserMentionIds: Set<String> = emptySet()

    var minecraftCalls = 0

    override fun relayMinecraft(message: Component, senderId: UUID?) {
        minecraftCalls++
        minecraftChat = message
        minecraftSender = senderId
    }

    override fun relayDiscord(
        channel: PortalChatChannel,
        discordMessage: String,
        allowedDiscordUserMentionIds: Set<String>,
        photo: DiscordBridgePhoto?,
    ) {
        this.photo = photo?.upload
        this.allowedDiscordUserMentionIds = allowedDiscordUserMentionIds
        if (channel == PortalChatChannel.COMMUNITY) {
            generalCalls++
            generalMessage = discordMessage
        } else discordChat = discordMessage
    }
}

private fun withPhotoProxy(block: (TelegramProxySettings, TelegramFile, ByteArray) -> Unit) {
    val proxy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val bytes = byteArrayOf(5, 6, 7)
    proxy.createContext("/photo") { exchange ->
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
    val file = object : TelegramFile() {
        override fun getFileUrl(botToken: String) = "http://127.0.0.1:1/photo"
    }
    proxy.start()
    try {
        block(TelegramProxySettings(true, "127.0.0.1", proxy.address.port), file, bytes)
    } finally {
        proxy.stop(0)
    }
}

private fun telegramUpdate(
    chatId: Long,
    threadId: Int?,
    username: String,
    text: String,
    isBot: Boolean = false,
    userId: Long = 10L,
    chatType: String = "supergroup",
    entities: List<MessageEntity> = emptyList(),
): Update =
    Update().also { update ->
        update.message =
            Message().also { message ->
                message.messageId = 42
                message.date = 1_700_000_000
                message.messageThreadId = threadId
                message.chat = Chat(chatId, chatType)
                message.from =
                    User(userId, "Telegram user", isBot).also { user ->
                        user.userName = username
                    }
                message.text = text
                message.entities = entities
            }
    }

private fun testIdentityService(): TelegramIdentityService {
    var challengeId = 0
    return TelegramIdentityService(
        store = TelegramIdentityStore(Files.createTempDirectory("telegram-bot-identity-")),
        config = TestTelegramConfig(identityEnabled = true),
        clock = { 1_000L },
        codeGenerator = { "ABCDEFGH" },
        idGenerator = { "challenge-${++challengeId}" },
    )
}

private fun withTelegramStaffRuntime(requests: MutableList<StaffRequest>, block: (StaffBridgeRuntime) -> Unit) {
    val service = mockk<StaffCommandService>()
    val staffConfig = mockk<StaffBridgeConfig> {
        every { telegramCommandsEnabled } returns true
        every { message(any()) } answers { StaffBridgeConfig.DEFAULT_MESSAGES.getValue(firstArg()) }
    }
    val runtime = mockk<StaffBridgeRuntime> {
        every { config } returns staffConfig
        every { commands } returns service
    }
    every { service.execute(capture(requests)) } returns CompletableFuture.completedFuture("Команда передана.")
    mockkObject(StaffBridgeModule)
    every { StaffBridgeModule.runtime } returns runtime
    try {
        block(runtime)
    } finally {
        unmockkObject(StaffBridgeModule)
    }
}
