package ru.arc.ops

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.slf4j.LoggerFactory
import ru.arc.ai.routing.survey.BugSurveySessionStore
import ru.arc.chat.ProxyGlobalChat
import ru.arc.chat.ProxyGlobalChatDelivery
import ru.arc.chat.ProxyGlobalChatService
import ru.arc.chat.ProxyGlobalChatSubmission
import ru.arc.core.ModuleRegistry
import ru.arc.core.moduleRuntimeHealth
import ru.arc.discord.DiscordIdentityStore
import ru.arc.discord.DiscordIntegrationStore
import ru.arc.observability.RuntimeHealthContribution
import ru.arc.observability.RuntimeHealthProvider
import ru.arc.observability.RuntimeHealthRegistry
import ru.arc.observability.StructuredRuntimeHealthLine
import ru.arc.velocity.IngressRole
import ru.arc.velocity.Velocity
import ru.arc.telegram.TelegramIdentityStore
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ProxyOpsHttpServer(
    private val executorFactory: () -> ExecutorService = {
        Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "proxyarc-ops-http").apply { isDaemon = true }
        }
    },
    private val configProvider: () -> ProxyOpsHttpConfig = ProxyOpsHttpConfig::current,
    private val discordProvider: () -> DiscordOpsGateway? = { Velocity.discordBot },
    private val telegramProvider: () -> TelegramOpsGateway? = { Velocity.telegramBot },
    private val onlineProvider: () -> ProxyOnlineSnapshot = { ProxyOnlineSnapshot.capture(Velocity.proxyServer) },
    private val globalChatProvider: () -> ProxyGlobalChatService = { ProxyGlobalChat.service },
    private val globalChatDeliveryProvider: () -> ProxyGlobalChatDelivery = { ProxyGlobalChat.delivery },
) {
    private val log = LoggerFactory.getLogger(ProxyOpsHttpServer::class.java)
    private val mapper = ObjectMapper()
    private var httpServer: HttpServer? = null
    private var executor: ExecutorService? = null

    val actualPort: Int
        get() = httpServer?.address?.port ?: configProvider().bindPort

    fun start() {
        stop()
        val cfg = configProvider()
        if (!cfg.enabled) return

        val server = HttpServer.create(InetSocketAddress(cfg.bindHost, cfg.bindPort), 0)
        server.createContext("/ops") { exchange -> handle(exchange) }
        val newExecutor = executorFactory()
        server.executor = newExecutor
        try {
            server.start()
        } catch (e: Exception) {
            newExecutor.shutdownNow()
            server.stop(0)
            throw e
        }
        executor = newExecutor
        httpServer = server
        log.info("ProxyARC ops HTTP on {}:{}", cfg.bindHost, actualPort)
        if (cfg.token.isBlank() || cfg.token.startsWith("CHANGE_ME")) {
            log.warn("ProxyARC ops token not configured — set modules/ops-http.yml token")
        }
    }

    fun stop() {
        httpServer?.stop(0)
        httpServer = null
        executor?.shutdownNow()
        executor = null
    }

    private fun handle(exchange: HttpExchange) {
        try {
            if (exchange.requestMethod.equals("OPTIONS", ignoreCase = true)) {
                respond(exchange, 204, "")
                return
            }
            val cfg = configProvider()
            val headers = exchange.requestHeaders.mapValues { it.value.firstOrNull().orEmpty() }
            if (!ProxyOpsAuth.isAuthorized(headers, cfg.token)) {
                respond(exchange, 401, ProxyOpsJson.error("Unauthorized"))
                return
            }
            route(exchange, cfg)
        } catch (t: Throwable) {
            log.error("ProxyARC ops handler failed", t)
            respond(exchange, 500, ProxyOpsJson.error(t.message ?: "Internal error"))
        } finally {
            exchange.close()
        }
    }

    private fun route(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        val path = exchange.requestURI.path.removePrefix("/ops").trim('/')
        val method = exchange.requestMethod.uppercase()

        when {
            path.isEmpty() && method == "GET" ->
                respond(exchange, 200, ProxyOpsJson.ok("routes" to routes(cfg)))
            path == "health" && method == "GET" ->
                respond(exchange, 200, healthJson())
            path == "online" && method == "GET" -> {
                exchange.responseHeaders.set("Cache-Control", "no-store")
                val snapshot = onlineProvider()
                respond(exchange, if (snapshot.available) 200 else 503, snapshot.json())
            }
            path == "chat" && method == "GET" -> globalChatHistory(exchange)
            path == "chat" && method == "POST" -> globalChatSend(exchange)
            path == "assistant/status" && method == "GET" ->
                respond(exchange, 200, statusJson())
            path == "assistant/simulate" && method == "POST" ->
                simulate(exchange, cfg, previewOnly = false)
            path == "assistant/preview" && method == "POST" ->
                simulate(exchange, cfg, previewOnly = true)
            path == "assistant/logs" && method == "GET" ->
                logs(exchange, cfg)
            path == "discord/guilds" && method == "GET" ->
                discordGuilds(exchange, cfg)
            path == "discord/capabilities" && method == "GET" ->
                discordCapabilities(exchange, cfg)
            path == "discord/channels" && method == "GET" ->
                discordChannels(exchange, cfg)
            path == "discord/roles" && method == "GET" ->
                discordRoles(exchange, cfg)
            path == "discord/invites" && method == "GET" ->
                discordInvites(exchange, cfg)
            path == "discord/member" && method == "GET" ->
                discordMember(exchange, cfg)
            path == "discord/messages" && method == "GET" ->
                discordHistory(exchange, cfg)
            path.startsWith("discord/messages/") && method == "GET" ->
                discordMessage(exchange, cfg, path.removePrefix("discord/messages/"))
            path == "discord/pins" && method == "GET" ->
                discordPins(exchange, cfg)
            path == "discord/search" && method == "GET" ->
                discordSearch(exchange, cfg)
            path == "discord/messages" && method == "POST" ->
                discordSend(exchange, cfg)
            path == "discord/messages/actions" && method == "POST" ->
                discordMessageMutation(exchange, cfg)
            path == "discord/threads/actions" && method == "POST" ->
                discordThreadMutation(exchange, cfg)
            path == "discord/channels/actions" && method == "POST" ->
                discordChannelMutation(exchange, cfg)
            path == "discord/roles/actions" && method == "POST" ->
                discordRoleMutation(exchange, cfg)
            path == "discord/members/actions" && method == "POST" ->
                discordMemberMutation(exchange, cfg)
            path == "discord/guilds/actions" && method == "POST" ->
                discordGuildMutation(exchange, cfg)
            path == "discord/invites/actions" && method == "POST" ->
                discordInviteMutation(exchange, cfg)
            path == "telegram/chats" && method == "GET" ->
                telegramChats(exchange, cfg)
            path == "telegram/chat" && method == "GET" ->
                telegramChat(exchange, cfg)
            path == "telegram/administrators" && method == "GET" ->
                telegramAdministrators(exchange, cfg)
            path == "telegram/member" && method == "GET" ->
                telegramMember(exchange, cfg)
            path == "telegram/messages/actions" && method == "POST" ->
                telegramMessageMutation(exchange, cfg)
            path == "telegram/chats/actions" && method == "POST" ->
                telegramChatMutation(exchange, cfg)
            path == "telegram/topics/actions" && method == "POST" ->
                telegramTopicMutation(exchange, cfg)
            path == "telegram/invites/actions" && method == "POST" ->
                telegramInviteMutation(exchange, cfg)
            path == "telegram/members/actions" && method == "POST" ->
                telegramMemberMutation(exchange, cfg)
            else -> respond(exchange, 404, ProxyOpsJson.error("Not found: /ops/$path"))
        }
    }

    private fun globalChatHistory(exchange: HttpExchange) {
        exchange.responseHeaders.set("Cache-Control", "no-store")
        val query =
            try {
                parseQuery(exchange.requestURI.rawQuery)
            } catch (_: IllegalArgumentException) {
                respond(exchange, 400, ProxyOpsJson.error("invalid chat query"))
                return
            }
        val limit = query["limit"]?.toIntOrNull() ?: if ("limit" in query) null else ProxyGlobalChatService.DEFAULT_READ_LIMIT
        if (limit == null || limit !in 1..ProxyGlobalChatService.MAX_READ_LIMIT) {
            respond(exchange, 400, ProxyOpsJson.error("limit must be in 1..${ProxyGlobalChatService.MAX_READ_LIMIT}"))
            return
        }
        val after = if ("after" in query) query.getValue("after") else null
        val player = query["player"]?.takeIf(String::isNotBlank)
        val page =
            try {
                globalChatProvider().read(limit, after, player)
            } catch (error: IllegalArgumentException) {
                respond(exchange, 400, ProxyOpsJson.error(error.message ?: "invalid chat query"))
                return
            }
        val messages =
            page.messages.map { message ->
                linkedMapOf<String, Any?>(
                    "cursor" to message.cursor,
                    "timestamp" to message.timestamp,
                    "source" to message.source,
                    "author" to message.author,
                    "playerUuid" to message.playerUuid,
                    "content" to message.content,
                    "contentTruncated" to message.contentTruncated,
                )
            }
        respond(
            exchange,
            200,
            ProxyOpsJson.ok(
                "instanceId" to page.instanceId,
                "messages" to messages,
                "nextCursor" to page.nextCursor,
                "historyGap" to page.historyGap,
                "gapReason" to page.gapReason,
            ),
        )
    }

    private fun globalChatSend(exchange: HttpExchange) {
        val map = readGlobalChatJsonMap(exchange) ?: return
        val requestId = map["requestId"] as? String
        val instanceId = map["instanceId"] as? String
        val content = map["content"] as? String
        if (requestId == null || instanceId == null || content == null) {
            respond(exchange, 400, ProxyOpsJson.error("requestId, instanceId and content are required"))
            return
        }
        val service = globalChatProvider()
        service.validateOutgoingContent(content)?.let { error ->
            respond(exchange, 400, ProxyOpsJson.error(error))
            return
        }
        when (val submission = service.submit(requestId, instanceId, content, globalChatDeliveryProvider())) {
            is ProxyGlobalChatSubmission.Rejected ->
                respond(exchange, submission.httpStatus, ProxyOpsJson.error(submission.error))
            is ProxyGlobalChatSubmission.Submitted -> {
                try {
                    val receipt = submission.receipt.get(CHAT_DELIVERY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    respond(exchange, 200, successJson(receipt.toMap(submission.replayed)))
                } catch (_: java.util.concurrent.TimeoutException) {
                    respond(
                        exchange,
                        504,
                        ProxyOpsJson.error(
                            "delivery-outcome-pending; retry only with the same requestId and instanceId",
                        ),
                    )
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    respond(exchange, 503, ProxyOpsJson.error("delivery-wait-interrupted"))
                } catch (_: Exception) {
                    respond(exchange, 502, ProxyOpsJson.error("delivery-outcome-unknown"))
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun readGlobalChatJsonMap(exchange: HttpExchange): Map<String, Any?>? =
        try {
            val bytes = exchange.requestBody.readNBytes(MAX_CHAT_REQUEST_BODY_BYTES + 1)
            require(bytes.size <= MAX_CHAT_REQUEST_BODY_BYTES) { "chat request body too large" }
            mapper.readValue(String(bytes, StandardCharsets.UTF_8), Map::class.java) as Map<String, Any?>
        } catch (_: Exception) {
            respond(exchange, 400, ProxyOpsJson.error("invalid or oversized chat request body"))
            null
        }

    private fun telegramChats(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireTelegramRead(exchange, cfg)) return
        val gateway = requireTelegramGateway(exchange) ?: return
        val chatIds = cfg.telegramAllowedChatIds - "*"
        if (chatIds.isEmpty() || chatIds.any { !validTelegramChatId(it) }) {
            respond(
                exchange,
                400,
                ProxyOpsJson.error("explicit canonical numeric telegram-allowed-chat-ids required for listing"),
            )
            return
        }
        val result = gateway.listChats(chatIds).get(TELEGRAM_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        respond(exchange, 200, successJson(result))
    }

    private fun telegramChat(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireTelegramRead(exchange, cfg)) return
        val gateway = requireTelegramGateway(exchange) ?: return
        val chatId = parseQuery(exchange.requestURI.rawQuery)["chatId"].orEmpty()
        if (!validTelegramChatId(chatId)) {
            respond(exchange, 400, ProxyOpsJson.error("valid chatId required"))
            return
        }
        if (!telegramChatAllowed(chatId, cfg.telegramAllowedChatIds)) {
            respond(exchange, 403, ProxyOpsJson.error("telegram-chat-not-allowed"))
            return
        }
        val result = gateway.readChat(chatId).get(TELEGRAM_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        respond(exchange, 200, successJson(result))
    }

    private fun telegramAdministrators(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireTelegramRead(exchange, cfg)) return
        val gateway = requireTelegramGateway(exchange) ?: return
        val chatId = parseQuery(exchange.requestURI.rawQuery)["chatId"].orEmpty()
        if (!validTelegramChatId(chatId)) {
            respond(exchange, 400, ProxyOpsJson.error("valid chatId required"))
            return
        }
        if (!telegramChatAllowed(chatId, cfg.telegramAllowedChatIds)) {
            respond(exchange, 403, ProxyOpsJson.error("telegram-chat-not-allowed"))
            return
        }
        val result = gateway.listAdministrators(chatId).get(TELEGRAM_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        respond(exchange, 200, successJson(result))
    }

    private fun telegramMember(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireTelegramRead(exchange, cfg)) return
        val gateway = requireTelegramGateway(exchange) ?: return
        val query = parseQuery(exchange.requestURI.rawQuery)
        val chatId = query["chatId"].orEmpty()
        val userId = query["userId"]?.toLongOrNull()
        if (!validTelegramChatId(chatId) || userId == null || userId <= 0) {
            respond(exchange, 400, ProxyOpsJson.error("valid chatId and userId required"))
            return
        }
        if (!telegramChatAllowed(chatId, cfg.telegramAllowedChatIds)) {
            respond(exchange, 403, ProxyOpsJson.error("telegram-chat-not-allowed"))
            return
        }
        val result = gateway.readMember(chatId, userId).get(TELEGRAM_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        respond(exchange, 200, successJson(result))
    }

    private fun telegramMessageMutation(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireTelegramWrite(exchange, cfg)) return
        val gateway = requireTelegramGateway(exchange) ?: return
        val map = readJsonMap(exchange) ?: return
        val request = parseTelegramMessageMutation(map)
        if (request == null) {
            respond(exchange, 400, ProxyOpsJson.error("invalid Telegram message action"))
            return
        }
        if (!telegramChatAllowed(request.chatId, cfg.telegramWriteChatIds)) {
            respond(exchange, 403, ProxyOpsJson.error("telegram-chat-not-allowed"))
            return
        }
        val target = request.messageId?.toString() ?: request.chatId
        if (!requireConfirmation(exchange, map, "TELEGRAM MESSAGE ${request.operation.name} $target")) return
        val result = gateway.mutateMessage(request).get(TELEGRAM_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        log.info(
            "Telegram ops mutation surface=message operation={} chat={} message={}",
            request.operation.name,
            request.chatId,
            result["messageId"] ?: request.messageId,
        )
        respond(exchange, 200, successJson(result))
    }

    private fun telegramChatMutation(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireTelegramAdmin(exchange, cfg)) return
        val gateway = requireTelegramGateway(exchange) ?: return
        val map = readJsonMap(exchange) ?: return
        val request = parseTelegramChatMutation(map)
        if (request == null) {
            respond(exchange, 400, ProxyOpsJson.error("invalid Telegram chat action"))
            return
        }
        if (!telegramChatAllowed(request.chatId, cfg.telegramAdminChatIds)) {
            respond(exchange, 403, ProxyOpsJson.error("telegram-chat-not-allowed"))
            return
        }
        if (!requireConfirmation(exchange, map, "TELEGRAM CHAT ${request.operation.name} ${request.chatId}")) return
        val result = gateway.mutateChat(request).get(TELEGRAM_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        log.info(
            "Telegram ops mutation surface=chat operation={} chat={} fields={}",
            request.operation.name,
            request.chatId,
            result["updated"],
        )
        respond(exchange, 200, successJson(result))
    }

    private fun telegramTopicMutation(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireTelegramAdmin(exchange, cfg)) return
        val gateway = requireTelegramGateway(exchange) ?: return
        val map = readJsonMap(exchange) ?: return
        val request = parseTelegramTopicMutation(map)
        if (request == null) {
            respond(exchange, 400, ProxyOpsJson.error("invalid Telegram topic action"))
            return
        }
        if (!telegramChatAllowed(request.chatId, cfg.telegramAdminChatIds)) {
            respond(exchange, 403, ProxyOpsJson.error("telegram-chat-not-allowed"))
            return
        }
        val target = request.threadId?.toString() ?: request.chatId
        if (!requireConfirmation(exchange, map, "TELEGRAM TOPIC ${request.operation.name} $target")) return
        val result = gateway.mutateTopic(request).get(TELEGRAM_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        log.info(
            "Telegram ops mutation surface=topic operation={} chat={} thread={}",
            request.operation.name,
            request.chatId,
            result["threadId"] ?: request.threadId,
        )
        respond(exchange, 200, successJson(result))
    }

    private fun telegramInviteMutation(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireTelegramAdmin(exchange, cfg)) return
        val gateway = requireTelegramGateway(exchange) ?: return
        val map = readJsonMap(exchange) ?: return
        val request = parseTelegramInviteMutation(map)
        if (request == null) {
            respond(exchange, 400, ProxyOpsJson.error("invalid Telegram invite action"))
            return
        }
        if (!telegramChatAllowed(request.chatId, cfg.telegramAdminChatIds)) {
            respond(exchange, 403, ProxyOpsJson.error("telegram-chat-not-allowed"))
            return
        }
        if (!requireConfirmation(exchange, map, "TELEGRAM INVITE ${request.operation.name} ${request.chatId}")) return
        val result = gateway.mutateInvite(request).get(TELEGRAM_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        log.info(
            "Telegram ops mutation surface=invite operation={} chat={}",
            request.operation.name,
            request.chatId,
        )
        respond(exchange, 200, successJson(result))
    }

    private fun telegramMemberMutation(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireTelegramAdmin(exchange, cfg)) return
        val gateway = requireTelegramGateway(exchange) ?: return
        val map = readJsonMap(exchange) ?: return
        val request = parseTelegramMemberMutation(map)
        if (request == null) {
            respond(exchange, 400, ProxyOpsJson.error("invalid Telegram member action"))
            return
        }
        if (!telegramChatAllowed(request.chatId, cfg.telegramAdminChatIds)) {
            respond(exchange, 403, ProxyOpsJson.error("telegram-chat-not-allowed"))
            return
        }
        if (!requireConfirmation(exchange, map, "TELEGRAM MEMBER ${request.operation.name} ${request.userId}")) return
        val result = gateway.mutateMember(request).get(TELEGRAM_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        log.info(
            "Telegram ops mutation surface=member operation={} chat={} user={}",
            request.operation.name,
            request.chatId,
            request.userId,
        )
        respond(exchange, 200, successJson(result))
    }

    private fun discordGuilds(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordRead(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        respond(exchange, 200, successJson(gateway.listGuilds(cfg.discordAllowedGuildIds)))
    }

    private fun discordCapabilities(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordRead(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        val guildId = parseQuery(exchange.requestURI.rawQuery)["guildId"].orEmpty()
        if (!requireAllowedGuild(exchange, gateway, cfg, guildId)) return
        respond(exchange, 200, successJson(gateway.readCapabilities(guildId)))
    }

    private fun discordChannels(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordRead(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        respond(
            exchange,
            200,
            successJson(gateway.listChannels(cfg.discordAllowedGuildIds, cfg.discordAllowedChannelIds)),
        )
    }

    private fun discordRoles(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordRead(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        val guildId = parseQuery(exchange.requestURI.rawQuery)["guildId"].orEmpty()
        if (!requireAllowedGuild(exchange, gateway, cfg, guildId)) return
        respond(exchange, 200, successJson(gateway.listRoles(guildId)))
    }

    private fun discordInvites(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordRead(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        val guildId = parseQuery(exchange.requestURI.rawQuery)["guildId"].orEmpty()
        if (!requireAllowedGuild(exchange, gateway, cfg, guildId)) return
        val result = gateway.listInvites(guildId).get(DISCORD_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        respond(exchange, 200, successJson(result))
    }

    private fun discordMember(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordRead(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        val query = parseQuery(exchange.requestURI.rawQuery)
        val guildId = query["guildId"].orEmpty()
        val userId = query["userId"].orEmpty()
        if (!requireAllowedGuild(exchange, gateway, cfg, guildId)) return
        if (!validSnowflake(userId)) {
            respond(exchange, 400, ProxyOpsJson.error("valid userId required"))
            return
        }
        val result =
            gateway.readMember(DiscordMemberReadRequest(guildId, userId))
                .get(DISCORD_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        respond(exchange, 200, successJson(result))
    }

    private fun discordHistory(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordRead(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        val query = parseQuery(exchange.requestURI.rawQuery)
        val channelId = query["channelId"].orEmpty()
        if (!validSnowflake(channelId)) {
            respond(exchange, 400, ProxyOpsJson.error("valid channelId required"))
            return
        }
        if (!gateway.isChannelAllowed(channelId, cfg.discordAllowedGuildIds, cfg.discordAllowedChannelIds)) {
            respond(exchange, 403, ProxyOpsJson.error("discord-channel-not-allowed"))
            return
        }
        val before = query["before"]?.takeIf(String::isNotBlank)
        if (before != null && !validSnowflake(before)) {
            respond(exchange, 400, ProxyOpsJson.error("before must be a valid message id"))
            return
        }
        val limit =
            query["limit"]?.toIntOrNull()
                ?.coerceIn(1, cfg.discordMaxHistory)
                ?: minOf(20, cfg.discordMaxHistory)
        val result =
            gateway.readHistory(
                DiscordHistoryRequest(
                    channelId = channelId,
                    limit = limit,
                    beforeMessageId = before,
                ),
            ).get(DISCORD_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        respond(exchange, 200, successJson(result))
    }

    private fun discordMessage(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
        messageId: String,
    ) {
        if (!requireDiscordRead(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        val query = parseQuery(exchange.requestURI.rawQuery)
        val channelId = query["channelId"].orEmpty()
        if (!validSnowflake(channelId) || !validSnowflake(messageId)) {
            respond(exchange, 400, ProxyOpsJson.error("valid channelId and messageId required"))
            return
        }
        if (!gateway.isChannelAllowed(channelId, cfg.discordAllowedGuildIds, cfg.discordAllowedChannelIds)) {
            respond(exchange, 403, ProxyOpsJson.error("discord-channel-not-allowed"))
            return
        }
        val result =
            gateway.readMessage(DiscordMessageRequest(channelId, messageId))
                .get(DISCORD_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        respond(exchange, 200, successJson(result))
    }

    private fun discordPins(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordRead(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        val query = parseQuery(exchange.requestURI.rawQuery)
        val channelId = query["channelId"].orEmpty()
        if (!validSnowflake(channelId)) {
            respond(exchange, 400, ProxyOpsJson.error("valid channelId required"))
            return
        }
        if (!gateway.isChannelAllowed(channelId, cfg.discordAllowedGuildIds, cfg.discordAllowedChannelIds)) {
            respond(exchange, 403, ProxyOpsJson.error("discord-channel-not-allowed"))
            return
        }
        val limit = query["limit"]?.toIntOrNull()?.coerceIn(1, 50) ?: 50
        val result =
            gateway.readPins(DiscordPinsRequest(channelId, limit))
                .get(DISCORD_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        respond(exchange, 200, successJson(result))
    }

    private fun discordSearch(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordRead(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        val query = parseQuery(exchange.requestURI.rawQuery)
        val guildId = query["guildId"].orEmpty()
        val channelId = query["channelId"]?.takeIf(String::isNotBlank)
        val authorId = query["authorId"]?.takeIf(String::isNotBlank)
        if (!requireAllowedGuild(exchange, gateway, cfg, guildId)) return
        if (channelId == null && "*" !in cfg.discordAllowedChannelIds) {
            respond(exchange, 400, ProxyOpsJson.error("channelId required for a bounded Discord search"))
            return
        }
        if (channelId != null &&
            (!validSnowflake(channelId) ||
                !gateway.isChannelAllowed(channelId, cfg.discordAllowedGuildIds, cfg.discordAllowedChannelIds))
        ) {
            respond(exchange, 403, ProxyOpsJson.error("discord-channel-not-allowed"))
            return
        }
        if (authorId != null && !validSnowflake(authorId)) {
            respond(exchange, 400, ProxyOpsJson.error("authorId must be a valid user id"))
            return
        }
        val text = query["query"].orEmpty()
        if (text.isBlank()) {
            respond(exchange, 400, ProxyOpsJson.error("query required"))
            return
        }
        val result =
            gateway.searchMessages(
                DiscordSearchRequest(
                    guildId = guildId,
                    query = text,
                    limit = query["limit"]?.toIntOrNull()?.coerceIn(1, 25) ?: 10,
                    channelId = channelId,
                    authorId = authorId,
                ),
            ).get(DISCORD_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        respond(exchange, 200, successJson(result))
    }

    private fun discordSend(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!cfg.discordWriteEnabled) {
            respond(exchange, 403, ProxyOpsJson.error("discord-write-disabled"))
            return
        }
        val gateway = requireDiscordGateway(exchange) ?: return
        val request = parseDiscordSendRequest(readBody(exchange))
        if (request == null) {
            respond(exchange, 400, ProxyOpsJson.error("Invalid JSON body"))
            return
        }
        if (!validSnowflake(request.channelId)) {
            respond(exchange, 400, ProxyOpsJson.error("valid channelId required"))
            return
        }
        if (!gateway.isChannelAllowed(request.channelId, cfg.discordAllowedGuildIds, cfg.discordWriteChannelIds)) {
            respond(exchange, 403, ProxyOpsJson.error("discord-channel-not-allowed"))
            return
        }
        if (request.content.isBlank() || request.content.length > DISCORD_MESSAGE_MAX_LENGTH) {
            respond(exchange, 400, ProxyOpsJson.error("content must contain 1..2000 characters"))
            return
        }
        if (request.replyToMessageId != null && !validSnowflake(request.replyToMessageId)) {
            respond(exchange, 400, ProxyOpsJson.error("replyToMessageId must be a valid message id"))
            return
        }
        if (request.confirmation != "SEND ${request.channelId}") {
            respond(exchange, 400, ProxyOpsJson.error("confirmation must equal SEND <channelId>"))
            return
        }
        val result =
            gateway.mutateMessage(
                DiscordMessageMutationRequest(
                    operation = DiscordMessageMutation.SEND,
                    channelId = request.channelId,
                    content = request.content,
                    replyToMessageId = request.replyToMessageId,
                ),
            ).get(DISCORD_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        log.info(
            "Discord ops sent message channel={} message={} reply={}",
            request.channelId,
            result["id"],
            request.replyToMessageId,
        )
        respond(exchange, 200, successJson(result))
    }

    private fun discordMessageMutation(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordWrite(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        val map = readJsonMap(exchange) ?: return
        val request = parseMessageMutation(map)
        if (request == null) {
            respond(exchange, 400, ProxyOpsJson.error("invalid Discord message action"))
            return
        }
        val channels = listOfNotNull(request.channelId, request.destinationChannelId)
        if (channels.any { !gateway.isChannelAllowed(it, cfg.discordAllowedGuildIds, cfg.discordWriteChannelIds) }) {
            respond(exchange, 403, ProxyOpsJson.error("discord-channel-not-allowed"))
            return
        }
        val target = request.messageId ?: request.channelId
        if (!requireConfirmation(exchange, map, "DISCORD MESSAGE ${request.operation.name} $target")) return
        val result = gateway.mutateMessage(request).get(DISCORD_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        logDiscordMutation("message", request.operation.name, target, result)
        respond(exchange, 200, successJson(result))
    }

    private fun discordThreadMutation(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordWrite(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        val map = readJsonMap(exchange) ?: return
        val request = parseThreadMutation(map)
        if (request == null) {
            respond(exchange, 400, ProxyOpsJson.error("invalid Discord thread action"))
            return
        }
        if (!gateway.isChannelAllowed(request.channelId, cfg.discordAllowedGuildIds, cfg.discordWriteChannelIds)) {
            respond(exchange, 403, ProxyOpsJson.error("discord-channel-not-allowed"))
            return
        }
        if (request.threadId != null &&
            !gateway.isChannelAllowed(request.threadId, cfg.discordAllowedGuildIds, cfg.discordWriteChannelIds)
        ) {
            respond(exchange, 403, ProxyOpsJson.error("discord-thread-not-allowed"))
            return
        }
        val target = request.threadId ?: request.channelId
        if (!requireConfirmation(exchange, map, "DISCORD THREAD ${request.operation.name} $target")) return
        val result = gateway.mutateThread(request).get(DISCORD_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        logDiscordMutation("thread", request.operation.name, target, result)
        respond(exchange, 200, successJson(result))
    }

    private fun discordChannelMutation(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordAdmin(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        val map = readJsonMap(exchange) ?: return
        val request = parseChannelMutation(map)
        if (request == null || !validSnowflake(request.guildId)) {
            respond(exchange, 400, ProxyOpsJson.error("invalid Discord channel action"))
            return
        }
        if (!requireAllowedGuild(exchange, gateway, cfg, request.guildId)) return
        if (request.channelId != null &&
            !gateway.isChannelAllowed(request.channelId, cfg.discordAllowedGuildIds, cfg.discordAllowedChannelIds)
        ) {
            respond(exchange, 403, ProxyOpsJson.error("discord-channel-not-allowed"))
            return
        }
        if (request.parentCategoryId != null &&
            !gateway.isChannelAllowed(request.parentCategoryId, cfg.discordAllowedGuildIds, cfg.discordAllowedChannelIds)
        ) {
            respond(exchange, 403, ProxyOpsJson.error("discord-parent-not-allowed"))
            return
        }
        val target = request.channelId ?: request.guildId
        if (!requireConfirmation(exchange, map, "DISCORD CHANNEL ${request.operation.name} $target")) return
        val result = gateway.mutateChannel(request).get(DISCORD_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        logDiscordMutation("channel", request.operation.name, target, result)
        respond(exchange, 200, successJson(result))
    }

    private fun discordRoleMutation(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordAdmin(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        val map = readJsonMap(exchange) ?: return
        val request = parseRoleMutation(map)
        if (request == null || !validSnowflake(request.guildId)) {
            respond(exchange, 400, ProxyOpsJson.error("invalid Discord role action"))
            return
        }
        if (!requireAllowedGuild(exchange, gateway, cfg, request.guildId)) return
        val target =
            if (request.operation in setOf(DiscordRoleMutation.ASSIGN, DiscordRoleMutation.REMOVE)) {
                "${request.roleId}:${request.userId}"
            } else {
                request.roleId ?: request.guildId
            }
        if (!requireConfirmation(exchange, map, "DISCORD ROLE ${request.operation.name} $target")) return
        val result = gateway.mutateRole(request).get(DISCORD_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        logDiscordMutation("role", request.operation.name, target, result)
        respond(exchange, 200, successJson(result))
    }

    private fun discordMemberMutation(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordAdmin(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        val map = readJsonMap(exchange) ?: return
        val request = parseMemberMutation(map)
        if (request == null || !validSnowflake(request.guildId) || !validSnowflake(request.userId)) {
            respond(exchange, 400, ProxyOpsJson.error("invalid Discord member action"))
            return
        }
        if (!requireAllowedGuild(exchange, gateway, cfg, request.guildId)) return
        if (request.channelId != null &&
            !gateway.isChannelAllowed(request.channelId, cfg.discordAllowedGuildIds, cfg.discordAllowedChannelIds)
        ) {
            respond(exchange, 403, ProxyOpsJson.error("discord-channel-not-allowed"))
            return
        }
        val target = "${request.guildId}:${request.userId}"
        if (!requireConfirmation(exchange, map, "DISCORD MEMBER ${request.operation.name} $target")) return
        val result = gateway.mutateMember(request).get(DISCORD_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        logDiscordMutation("member", request.operation.name, target, result)
        respond(exchange, 200, successJson(result))
    }

    private fun discordGuildMutation(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordAdmin(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        val map = readJsonMap(exchange) ?: return
        val request = parseGuildMutation(map)
        if (request == null || !validSnowflake(request.guildId)) {
            respond(exchange, 400, ProxyOpsJson.error("invalid Discord guild action"))
            return
        }
        if (!requireAllowedGuild(exchange, gateway, cfg, request.guildId)) return
        val referencedChannels =
            listOfNotNull(
                request.afkChannelId,
                request.systemChannelId,
                request.rulesChannelId,
                request.communityUpdatesChannelId,
                request.safetyAlertsChannelId,
            )
        if (referencedChannels.any {
                !gateway.isChannelAllowed(it, cfg.discordAllowedGuildIds, cfg.discordAllowedChannelIds)
            }
        ) {
            respond(exchange, 403, ProxyOpsJson.error("discord-channel-not-allowed"))
            return
        }
        if (!requireConfirmation(exchange, map, "DISCORD GUILD ${request.operation.name} ${request.guildId}")) return
        val result = gateway.mutateGuild(request).get(DISCORD_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        logDiscordMutation("guild", request.operation.name, request.guildId, result)
        respond(exchange, 200, successJson(result))
    }

    private fun discordInviteMutation(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!requireDiscordAdmin(exchange, cfg)) return
        val gateway = requireDiscordGateway(exchange) ?: return
        val map = readJsonMap(exchange) ?: return
        val request = parseDiscordInviteMutation(map)
        if (request == null || !validSnowflake(request.guildId)) {
            respond(exchange, 400, ProxyOpsJson.error("invalid Discord invite action"))
            return
        }
        if (!requireAllowedGuild(exchange, gateway, cfg, request.guildId)) return
        if (request.channelId != null &&
            !gateway.isChannelAllowed(request.channelId, cfg.discordAllowedGuildIds, cfg.discordAllowedChannelIds)
        ) {
            respond(exchange, 403, ProxyOpsJson.error("discord-channel-not-allowed"))
            return
        }
        val target = request.channelId ?: request.code.orEmpty()
        if (!requireConfirmation(exchange, map, "DISCORD INVITE ${request.operation.name} $target")) return
        val result = gateway.mutateInvite(request).get(DISCORD_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        logDiscordMutation("invite", request.operation.name, target, result)
        respond(exchange, 200, successJson(result))
    }

    private fun requireDiscordWrite(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ): Boolean {
        if (cfg.discordWriteEnabled) return true
        respond(exchange, 403, ProxyOpsJson.error("discord-write-disabled"))
        return false
    }

    private fun requireDiscordAdmin(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ): Boolean {
        if (cfg.discordAdminEnabled) return true
        respond(exchange, 403, ProxyOpsJson.error("discord-admin-disabled"))
        return false
    }

    private fun requireAllowedGuild(
        exchange: HttpExchange,
        gateway: DiscordOpsGateway,
        cfg: ProxyOpsHttpConfig,
        guildId: String,
    ): Boolean {
        if (!validSnowflake(guildId)) {
            respond(exchange, 400, ProxyOpsJson.error("valid guildId required"))
            return false
        }
        if (gateway.isGuildAllowed(guildId, cfg.discordAllowedGuildIds)) return true
        respond(exchange, 403, ProxyOpsJson.error("discord-guild-not-allowed"))
        return false
    }

    private fun requireConfirmation(
        exchange: HttpExchange,
        map: Map<String, Any?>,
        expected: String,
    ): Boolean {
        if (map["confirmation"]?.toString() == expected) return true
        respond(exchange, 400, ProxyOpsJson.error("confirmation must equal $expected"))
        return false
    }

    private fun logDiscordMutation(
        surface: String,
        operation: String,
        target: String,
        result: Map<String, Any?>,
    ) {
        log.info(
            "Discord ops mutation surface={} operation={} target={} resultId={}",
            surface,
            operation,
            target,
            result["id"] ?: result["channelId"] ?: result["roleId"] ?: result["userId"],
        )
    }

    private fun requireDiscordRead(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ): Boolean {
        if (cfg.discordReadEnabled) return true
        respond(exchange, 403, ProxyOpsJson.error("discord-read-disabled"))
        return false
    }

    private fun requireDiscordGateway(exchange: HttpExchange): DiscordOpsGateway? {
        val gateway = discordProvider()
        if (gateway?.isReady() == true) return gateway
        respond(exchange, 503, ProxyOpsJson.error("discord-not-ready"))
        return null
    }

    private fun requireTelegramRead(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ): Boolean {
        if (cfg.telegramReadEnabled) return true
        respond(exchange, 403, ProxyOpsJson.error("telegram-read-disabled"))
        return false
    }

    private fun requireTelegramWrite(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ): Boolean {
        if (cfg.telegramWriteEnabled) return true
        respond(exchange, 403, ProxyOpsJson.error("telegram-write-disabled"))
        return false
    }

    private fun requireTelegramAdmin(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ): Boolean {
        if (cfg.telegramAdminEnabled) return true
        respond(exchange, 403, ProxyOpsJson.error("telegram-admin-disabled"))
        return false
    }

    private fun requireTelegramGateway(exchange: HttpExchange): TelegramOpsGateway? {
        val gateway = telegramProvider()
        if (gateway?.isReady() == true) return gateway
        respond(exchange, 503, ProxyOpsJson.error("telegram-not-ready"))
        return null
    }

    private fun telegramChatAllowed(
        chatId: String,
        allowedChatIds: Set<String>,
    ): Boolean = "*" in allowedChatIds || chatId in allowedChatIds

    private fun successJson(payload: Map<String, Any?>): String =
        mapper.writeValueAsString(linkedMapOf<String, Any?>("ok" to true).apply { putAll(payload) })

    private fun simulate(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
        previewOnly: Boolean,
    ) {
        if (!cfg.simulateEnabled) {
            respond(exchange, 403, ProxyOpsJson.error("simulate-disabled"))
            return
        }
        val body = readBody(exchange)
        val req = parseSimulateRequest(body)
        if (req == null) {
            respond(exchange, 400, ProxyOpsJson.error("Invalid JSON body"))
            return
        }
        if (req.player.isBlank() || req.message.isBlank()) {
            respond(exchange, 400, ProxyOpsJson.error("player and message required"))
            return
        }
        val result =
            ru.arc.ai.routing.ingress.ChatIngress.simulateGameChat(
                player = req.player.trim(),
                message = req.message,
                rawText = req.rawText,
                server = req.server,
                replyToBot = req.replyToBot,
                continuationWithBot = req.continuationWithBot,
                waitSeconds = req.waitSeconds.coerceIn(5, 90),
                previewOnly = previewOnly,
            )
        respond(exchange, 200, mapper.writeValueAsString(result.toMap() + mapOf("ok" to true)))
    }

    private fun logs(
        exchange: HttpExchange,
        cfg: ProxyOpsHttpConfig,
    ) {
        if (!cfg.logsEnabled) {
            respond(exchange, 403, ProxyOpsJson.error("logs-disabled"))
            return
        }
        val query = parseQuery(exchange.requestURI.rawQuery)
        val pattern = query["pattern"] ?: "LLM|Router|Assistant|Route bug|Skip PM"
        val lines = query["lines"]?.toIntOrNull()?.coerceIn(1, 200) ?: 40
        val logPath = Velocity.dataFolder?.resolve("../../logs/latest.log")?.normalize()
        val text =
            if (logPath == null || !Files.exists(logPath)) {
                "(log file not found)"
            } else {
                grepLog(logPath, pattern, lines)
            }
        respond(
            exchange,
            200,
            ProxyOpsJson.ok(
                "pattern" to pattern,
                "lines" to lines,
                "text" to text,
            ),
        )
    }

    private fun grepLog(
        logPath: Path,
        pattern: String,
        maxLines: Int,
    ): String {
        val regex = Regex(pattern, RegexOption.IGNORE_CASE)
        return Files.lines(logPath).use { lines ->
            lines
                .filter { regex.containsMatchIn(it) }
                .toList()
                .takeLast(maxLines)
                .joinToString("\n")
                .ifBlank { "(no matches)" }
        }
    }

    private fun statusJson(): String {
        val surveyCount = BugSurveySessionStore.activeCount()
        return ProxyOpsJson.ok(
            "pipelineReady" to (ru.arc.ai.routing.RoutingModule.pipeline != null),
            "llmReady" to (Velocity.llmClient?.enabled == true),
            "activeSurveys" to surveyCount,
            "opsPort" to actualPort,
        )
    }

    private fun healthJson(): String {
        val snapshot = ProxyRuntimeHealth.snapshot()
        val fields = linkedMapOf<String, Any?>()
        fields.putAll(snapshot.asMap())
        fields["serverName"] = Velocity.serverName
        fields["online"] = Velocity.proxyServer?.playerCount ?: 0
        fields["modules"] =
            ModuleRegistry.getRuntimeStatuses().map { status ->
                linkedMapOf(
                    "name" to status.name,
                    "ready" to status.ready,
                    "failures" to status.failures,
                    "initDurationMs" to status.initDurationMs,
                    "reloadDurationMs" to status.reloadDurationMs,
                )
            }
        return ProxyOpsJson.ok(*fields.map { it.key to it.value }.toTypedArray())
    }

    private fun routes(cfg: ProxyOpsHttpConfig): List<String> =
        buildList {
            add("GET /ops/")
            add("GET /ops/health")
            add("GET /ops/online")
            add("GET /ops/chat?limit=&after=&player=")
            add("POST /ops/chat")
            add("GET /ops/assistant/status")
            if (cfg.simulateEnabled) add("POST /ops/assistant/simulate")
            if (cfg.simulateEnabled) add("POST /ops/assistant/preview")
            if (cfg.logsEnabled) add("GET /ops/assistant/logs?pattern=&lines=")
            if (cfg.discordReadEnabled) {
                add("GET /ops/discord/guilds")
                add("GET /ops/discord/capabilities?guildId=")
                add("GET /ops/discord/channels")
                add("GET /ops/discord/roles?guildId=")
                add("GET /ops/discord/invites?guildId=")
                add("GET /ops/discord/member?guildId=&userId=")
                add("GET /ops/discord/messages?channelId=&limit=&before=")
                add("GET /ops/discord/messages/{messageId}?channelId=")
                add("GET /ops/discord/pins?channelId=&limit=")
                add("GET /ops/discord/search?guildId=&query=&channelId=&authorId=&limit=")
            }
            if (cfg.discordWriteEnabled) {
                add("POST /ops/discord/messages")
                add("POST /ops/discord/messages/actions")
                add("POST /ops/discord/threads/actions")
            }
            if (cfg.discordAdminEnabled) {
                add("POST /ops/discord/channels/actions")
                add("POST /ops/discord/roles/actions")
                add("POST /ops/discord/members/actions")
                add("POST /ops/discord/guilds/actions")
                add("POST /ops/discord/invites/actions")
            }
            if (cfg.telegramReadEnabled) {
                add("GET /ops/telegram/chats")
                add("GET /ops/telegram/chat?chatId=")
                add("GET /ops/telegram/administrators?chatId=")
                add("GET /ops/telegram/member?chatId=&userId=")
            }
            if (cfg.telegramWriteEnabled) {
                add("POST /ops/telegram/messages/actions")
            }
            if (cfg.telegramAdminEnabled) {
                add("POST /ops/telegram/chats/actions")
                add("POST /ops/telegram/topics/actions")
                add("POST /ops/telegram/invites/actions")
                add("POST /ops/telegram/members/actions")
            }
        }

    private fun readBody(exchange: HttpExchange): String {
        val bytes = exchange.requestBody.readNBytes(MAX_REQUEST_BODY_BYTES + 1)
        require(bytes.size <= MAX_REQUEST_BODY_BYTES) { "Request body too large" }
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun parseQuery(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return raw.split("&").mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) return@mapNotNull null
            val key = URLDecoder.decode(part.substring(0, idx), StandardCharsets.UTF_8)
            val value = URLDecoder.decode(part.substring(idx + 1), StandardCharsets.UTF_8)
            key to value
        }.toMap()
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseSimulateRequest(body: String): SimulateRequest? =
        try {
            val map = mapper.readValue(body, Map::class.java) as Map<String, Any?>
            SimulateRequest(
                player = map["player"]?.toString().orEmpty(),
                message = map["message"]?.toString().orEmpty(),
                rawText = map["rawText"]?.toString(),
                server = map["server"]?.toString() ?: "survival",
                replyToBot = map["replyToBot"] as? Boolean ?: false,
                continuationWithBot = map["continuationWithBot"] as? Boolean ?: false,
                waitSeconds = (map["waitSeconds"] as? Number)?.toInt() ?: 45,
            )
        } catch (_: Exception) {
            null
        }

    @Suppress("UNCHECKED_CAST")
    private fun parseDiscordSendRequest(body: String): DiscordSendHttpRequest? =
        try {
            val map = mapper.readValue(body, Map::class.java) as Map<String, Any?>
            DiscordSendHttpRequest(
                channelId = map["channelId"]?.toString()?.trim().orEmpty(),
                content = map["content"]?.toString().orEmpty(),
                replyToMessageId = map["replyToMessageId"]?.toString()?.trim()?.takeIf(String::isNotEmpty),
                confirmation = map["confirmation"]?.toString().orEmpty(),
            )
        } catch (_: Exception) {
            null
        }

    @Suppress("UNCHECKED_CAST")
    private fun readJsonMap(exchange: HttpExchange): Map<String, Any?>? =
        try {
            mapper.readValue(readBody(exchange), Map::class.java) as Map<String, Any?>
        } catch (_: Exception) {
            respond(exchange, 400, ProxyOpsJson.error("Invalid JSON body"))
            null
        }

    private fun parseMessageMutation(map: Map<String, Any?>): DiscordMessageMutationRequest? =
        try {
            val operation = enumValue<DiscordMessageMutation>(map.string("operation"))
            val channelId = map.string("channelId")
            val messageId = map.optionalString("messageId")
            val replyTo = map.optionalString("replyToMessageId")
            require(validSnowflake(channelId))
            require(messageId == null || validSnowflake(messageId))
            require(replyTo == null || validSnowflake(replyTo))
            val content = map.optionalString("content", preserveBlank = true)
            require(content == null || content.length <= DISCORD_MESSAGE_MAX_LENGTH)
            DiscordMessageMutationRequest(
                operation = operation,
                channelId = channelId,
                messageId = messageId,
                messageIds = map.stringSet("messageIds").toList(),
                content = content,
                replyToMessageId = replyTo,
                embeds = if (map.containsKey("embeds")) map.mapList("embeds").map(::parseEmbed) else null,
                attachments = map.mapList("attachments").map(::parseAttachment),
                allowedUserMentionIds = map.stringSet("allowedUserMentionIds"),
                emoji = map.optionalString("emoji"),
                reason = map.optionalString("reason"),
                destinationChannelId = map.optionalString("destinationChannelId"),
                expectedRevision = map["expectedRevision"] as? Int,
            ).also { request ->
                require(request.messageIds.all(::validSnowflake))
                require(request.allowedUserMentionIds.all(::validSnowflake))
                val review = operation == DiscordMessageMutation.REVIEW || operation == DiscordMessageMutation.REVISE
                if (review) {
                    require(request.destinationChannelId?.let(::validSnowflake) == true && request.destinationChannelId != channelId)
                    require(map["content"] is String && map["embeds"] is List<*>)
                    require(!content.isNullOrBlank() || !request.embeds.isNullOrEmpty())
                    require(request.attachments.isEmpty() && request.allowedUserMentionIds.isEmpty())
                    require(replyTo == null && request.emoji == null)
                    when (operation) {
                        DiscordMessageMutation.REVIEW -> require(messageId == null && "expectedRevision" !in map)
                        else -> require(messageId != null && (request.expectedRevision ?: 0) in 1 until Int.MAX_VALUE)
                    }
                } else {
                    require("destinationChannelId" !in map && "expectedRevision" !in map)
                }
                when (request.operation) {
                    DiscordMessageMutation.BULK_DELETE -> require(request.messageId == null && request.messageIds.size in 2..100)
                    DiscordMessageMutation.CROSSPOST -> require(request.messageId != null && request.messageIds.isEmpty())
                    else -> require(request.messageIds.isEmpty())
                }
            }
        } catch (_: Exception) {
            null
        }

    private fun parseThreadMutation(map: Map<String, Any?>): DiscordThreadMutationRequest? =
        try {
            val channelId = map.string("channelId")
            val threadId = map.optionalString("threadId")
            val starterMessageId = map.optionalString("starterMessageId")
            require(validSnowflake(channelId))
            require(threadId == null || validSnowflake(threadId))
            require(starterMessageId == null || validSnowflake(starterMessageId))
            DiscordThreadMutationRequest(
                operation = enumValue(map.string("operation")),
                channelId = channelId,
                threadId = threadId,
                name = map.optionalString("name", preserveBlank = true),
                starterMessageId = starterMessageId,
                content = map.optionalString("content", preserveBlank = true),
                embeds = map.mapList("embeds").map(::parseEmbed),
                attachments = map.mapList("attachments").map(::parseAttachment),
                archived = map.boolean("archived"),
                locked = map.boolean("locked"),
                pinned = map.boolean("pinned"),
                invitable = map.boolean("invitable"),
                slowmodeSeconds = map.integer("slowmodeSeconds"),
                autoArchiveMinutes = map.integer("autoArchiveMinutes"),
                appliedTagIds = if (map.containsKey("appliedTagIds")) map.stringSet("appliedTagIds") else null,
                userId = map.optionalString("userId"),
                reason = map.optionalString("reason"),
            ).also { request ->
                require(request.userId == null || validSnowflake(request.userId))
                require(request.appliedTagIds == null || request.appliedTagIds.all(::validSnowflake))
                require(request.slowmodeSeconds == null || request.slowmodeSeconds in 0..21_600)
                require(request.autoArchiveMinutes == null || request.autoArchiveMinutes in DISCORD_THREAD_ARCHIVE_MINUTES)
                if (request.operation in setOf(DiscordThreadMutation.MEMBER_ADD, DiscordThreadMutation.MEMBER_REMOVE)) {
                    require(request.userId != null)
                }
            }
        } catch (_: Exception) {
            null
        }

    private fun parseChannelMutation(map: Map<String, Any?>): DiscordChannelMutationRequest? =
        try {
            DiscordChannelMutationRequest(
                operation = enumValue(map.string("operation")),
                guildId = map.string("guildId"),
                channelId = map.optionalString("channelId"),
                type = map.optionalString("type"),
                name = map.optionalString("name", preserveBlank = true),
                parentCategoryId = map.optionalString("parentCategoryId"),
                clearParent = map.boolean("clearParent"),
                syncPermissions = map.boolean("syncPermissions"),
                topic = map.optionalString("topic", preserveBlank = true),
                nsfw = map.boolean("nsfw"),
                slowmodeSeconds = map.integer("slowmodeSeconds"),
                defaultThreadSlowmodeSeconds = map.integer("defaultThreadSlowmodeSeconds"),
                bitrate = map.integer("bitrate"),
                userLimit = map.integer("userLimit"),
                region = map.optionalString("region"),
                position = map.integer("position"),
                permissionOverrides = map.mapList("permissionOverrides").map(::parsePermissionOverride),
                removePermissionOverrideIds = map.stringSet("removePermissionOverrideIds"),
                reason = map.optionalString("reason"),
            ).also { request ->
                require(request.channelId == null || validSnowflake(request.channelId))
                require(request.parentCategoryId == null || validSnowflake(request.parentCategoryId))
                require(request.parentCategoryId == null || request.clearParent != true)
                require(request.slowmodeSeconds == null || request.slowmodeSeconds in 0..21_600)
                require(request.defaultThreadSlowmodeSeconds == null || request.defaultThreadSlowmodeSeconds in 0..21_600)
                require(request.userLimit == null || request.userLimit in 0..99)
                if (request.operation in setOf(DiscordChannelMutation.COPY, DiscordChannelMutation.UPDATE, DiscordChannelMutation.DELETE)) {
                    require(request.channelId != null)
                }
            }
        } catch (_: Exception) {
            null
        }

    private fun parseRoleMutation(map: Map<String, Any?>): DiscordRoleMutationRequest? =
        try {
            DiscordRoleMutationRequest(
                operation = enumValue(map.string("operation")),
                guildId = map.string("guildId"),
                roleId = map.optionalString("roleId"),
                userId = map.optionalString("userId"),
                name = map.optionalString("name", preserveBlank = true),
                color = map.optionalString("color"),
                permissions = if (map.containsKey("permissions")) map.stringSet("permissions") else null,
                hoisted = map.boolean("hoisted"),
                mentionable = map.boolean("mentionable"),
                position = map.integer("position"),
                iconDataBase64 = map.optionalString("iconDataBase64"),
                removeIcon = map.boolean("removeIcon"),
                unicodeEmoji = map.optionalString("unicodeEmoji"),
                reason = map.optionalString("reason"),
            ).also { request ->
                require(request.roleId == null || validSnowflake(request.roleId))
                require(request.userId == null || validSnowflake(request.userId))
                require(request.position == null || request.position >= 0)
                val iconChoices = listOfNotNull(request.iconDataBase64, request.unicodeEmoji).size
                require(iconChoices + (if (request.removeIcon == true) 1 else 0) <= 1)
                request.iconDataBase64?.let(::validateDiscordImage)
            }
        } catch (_: Exception) {
            null
        }

    private fun parseMemberMutation(map: Map<String, Any?>): DiscordMemberMutationRequest? =
        try {
            DiscordMemberMutationRequest(
                operation = enumValue(map.string("operation")),
                guildId = map.string("guildId"),
                userId = map.string("userId"),
                nickname = map.optionalString("nickname", preserveBlank = true),
                durationSeconds = (map["durationSeconds"] as? Number)?.toLong(),
                enabled = map.boolean("enabled"),
                channelId = map.optionalString("channelId"),
                deleteMessageSeconds = map.integer("deleteMessageSeconds") ?: 0,
                reason = map.optionalString("reason"),
            ).also { request ->
                require(request.channelId == null || validSnowflake(request.channelId))
                if (request.operation == DiscordMemberMutation.MOVE) require(request.channelId != null)
            }
        } catch (_: Exception) {
            null
        }

    private fun parseGuildMutation(map: Map<String, Any?>): DiscordGuildMutationRequest? =
        try {
            DiscordGuildMutationRequest(
                operation = enumValue(map.string("operation")),
                guildId = map.string("guildId"),
                name = map.optionalString("name", preserveBlank = true),
                description = map.optionalString("description", preserveBlank = true),
                iconDataBase64 = map.optionalString("iconDataBase64"),
                removeIcon = map.boolean("removeIcon"),
                bannerDataBase64 = map.optionalString("bannerDataBase64"),
                removeBanner = map.boolean("removeBanner"),
                splashDataBase64 = map.optionalString("splashDataBase64"),
                removeSplash = map.boolean("removeSplash"),
                afkChannelId = map.optionalString("afkChannelId"),
                clearAfkChannel = map.boolean("clearAfkChannel"),
                afkTimeoutSeconds = map.integer("afkTimeoutSeconds"),
                systemChannelId = map.optionalString("systemChannelId"),
                clearSystemChannel = map.boolean("clearSystemChannel"),
                rulesChannelId = map.optionalString("rulesChannelId"),
                clearRulesChannel = map.boolean("clearRulesChannel"),
                communityUpdatesChannelId = map.optionalString("communityUpdatesChannelId"),
                clearCommunityUpdatesChannel = map.boolean("clearCommunityUpdatesChannel"),
                safetyAlertsChannelId = map.optionalString("safetyAlertsChannelId"),
                clearSafetyAlertsChannel = map.boolean("clearSafetyAlertsChannel"),
                systemChannelFlags = if (map.containsKey("systemChannelFlags")) map.stringSet("systemChannelFlags") else null,
                verificationLevel = map.optionalString("verificationLevel"),
                defaultNotificationLevel = map.optionalString("defaultNotificationLevel"),
                explicitContentLevel = map.optionalString("explicitContentLevel"),
                boostProgressBarEnabled = map.boolean("boostProgressBarEnabled"),
                invitesDisabled = map.boolean("invitesDisabled"),
                reason = map.optionalString("reason"),
            ).also { request ->
                require(validSnowflake(request.guildId))
                require(request.name == null || request.name.length in 2..DISCORD_GUILD_NAME_MAX_LENGTH)
                require(request.description == null || request.description.length <= DISCORD_GUILD_DESCRIPTION_MAX_LENGTH)
                require(request.iconDataBase64 == null || request.removeIcon != true)
                require(request.bannerDataBase64 == null || request.removeBanner != true)
                require(request.splashDataBase64 == null || request.removeSplash != true)
                require(request.afkChannelId == null || request.clearAfkChannel != true)
                require(request.systemChannelId == null || request.clearSystemChannel != true)
                require(request.rulesChannelId == null || request.clearRulesChannel != true)
                require(request.communityUpdatesChannelId == null || request.clearCommunityUpdatesChannel != true)
                require(request.safetyAlertsChannelId == null || request.clearSafetyAlertsChannel != true)
                listOfNotNull(
                    request.afkChannelId,
                    request.systemChannelId,
                    request.rulesChannelId,
                    request.communityUpdatesChannelId,
                    request.safetyAlertsChannelId,
                ).forEach { require(validSnowflake(it)) }
                require(request.afkTimeoutSeconds == null || request.afkTimeoutSeconds in DISCORD_AFK_TIMEOUT_SECONDS)
                request.iconDataBase64?.let(::validateDiscordImage)
                request.bannerDataBase64?.let(::validateDiscordImage)
                request.splashDataBase64?.let(::validateDiscordImage)
                request.systemChannelFlags?.forEach { enumValue<net.dv8tion.jda.api.entities.guild.SystemChannelFlag>(it) }
                request.verificationLevel?.let { enumValue<net.dv8tion.jda.api.entities.Guild.VerificationLevel>(it) }
                request.defaultNotificationLevel?.let { enumValue<net.dv8tion.jda.api.entities.Guild.NotificationLevel>(it) }
                request.explicitContentLevel?.let { enumValue<net.dv8tion.jda.api.entities.Guild.ExplicitContentLevel>(it) }
                require(
                    request.name != null || request.description != null || request.iconDataBase64 != null ||
                        request.removeIcon == true || request.bannerDataBase64 != null || request.removeBanner == true ||
                        request.splashDataBase64 != null || request.removeSplash == true ||
                        request.afkChannelId != null || request.clearAfkChannel == true || request.afkTimeoutSeconds != null ||
                        request.systemChannelId != null || request.clearSystemChannel == true ||
                        request.rulesChannelId != null || request.clearRulesChannel == true ||
                        request.communityUpdatesChannelId != null || request.clearCommunityUpdatesChannel == true ||
                        request.safetyAlertsChannelId != null || request.clearSafetyAlertsChannel == true ||
                        request.systemChannelFlags != null ||
                        request.verificationLevel != null || request.defaultNotificationLevel != null ||
                        request.explicitContentLevel != null || request.boostProgressBarEnabled != null ||
                        request.invitesDisabled != null,
                )
            }
        } catch (_: Exception) {
            null
        }

    private fun parseDiscordInviteMutation(map: Map<String, Any?>): DiscordInviteMutationRequest? =
        try {
            DiscordInviteMutationRequest(
                operation = enumValue(map.string("operation")),
                guildId = map.string("guildId"),
                channelId = map.optionalString("channelId"),
                code = map.optionalString("code"),
                maxAgeSeconds = map.integer("maxAgeSeconds"),
                maxUses = map.integer("maxUses"),
                temporary = map.boolean("temporary"),
                unique = map.boolean("unique"),
                reason = map.optionalString("reason"),
            ).also { request ->
                require(validSnowflake(request.guildId))
                require(request.channelId == null || validSnowflake(request.channelId))
                require(request.code == null || request.code.matches(Regex("[A-Za-z0-9_-]{2,64}")))
                require(request.maxAgeSeconds == null || request.maxAgeSeconds in 0..DISCORD_INVITE_MAX_AGE_SECONDS)
                require(request.maxUses == null || request.maxUses in 0..DISCORD_INVITE_MAX_USES)
                when (request.operation) {
                    DiscordInviteMutation.CREATE -> require(request.channelId != null && request.code == null)
                    DiscordInviteMutation.DELETE ->
                        require(
                            request.channelId == null && request.code != null && request.maxAgeSeconds == null &&
                                request.maxUses == null && request.temporary == null && request.unique == null,
                        )
                }
            }
        } catch (_: Exception) {
            null
        }

    private fun validateDiscordImage(dataBase64: String) {
        val bytes = java.util.Base64.getDecoder().decode(dataBase64)
        require(bytes.isNotEmpty() && bytes.size <= DISCORD_IMAGE_MAX_BYTES)
    }

    private fun parseTelegramMessageMutation(map: Map<String, Any?>): TelegramMessageMutationRequest? =
        try {
            val buttons =
                (map["buttons"] as? List<*>)?.map { rawRow ->
                    val row = rawRow as? List<*> ?: error("buttons must contain arrays")
                    require(row.isNotEmpty() && row.size <= TELEGRAM_BUTTONS_PER_ROW_MAX)
                    row.map { rawButton -> parseTelegramButton(rawButton as? Map<*, *> ?: error("invalid button")) }
                }.orEmpty()
            val request =
                TelegramMessageMutationRequest(
                    operation = enumValue(map.string("operation")),
                    chatId = map.string("chatId"),
                    messageId = map.integer("messageId"),
                    threadId = map.integer("threadId"),
                    text = map.optionalString("text", preserveBlank = true),
                    replyToMessageId = map.integer("replyToMessageId"),
                    disableNotification = map.boolean("disableNotification"),
                    parseMode = map.optionalString("parseMode")?.let(::enumValue) ?: TelegramParseMode.NONE,
                    disableWebPagePreview = map.boolean("disableWebPagePreview"),
                    protectContent = map.boolean("protectContent"),
                    buttons = buttons,
                    attachment = map.objectMap("attachment")?.let(::parseTelegramAttachment),
                )
            require(validTelegramChatId(request.chatId))
            require(request.messageId == null || request.messageId > 0)
            require(request.threadId == null || request.threadId > 0)
            require(request.replyToMessageId == null || request.replyToMessageId > 0)
            require(request.buttons.size <= TELEGRAM_BUTTON_ROWS_MAX)
            when (request.operation) {
                TelegramMessageMutation.SEND -> {
                    require(!request.text.isNullOrBlank() || request.attachment != null)
                    val maxText = if (request.attachment == null) TELEGRAM_MESSAGE_MAX_LENGTH else TELEGRAM_CAPTION_MAX_LENGTH
                    require(request.text == null || request.text.length <= maxText)
                }
                TelegramMessageMutation.EDIT -> {
                    require(request.messageId != null)
                    require(request.attachment == null)
                    require(!request.text.isNullOrBlank())
                    require(request.text.length <= TELEGRAM_MESSAGE_MAX_LENGTH)
                }
                TelegramMessageMutation.DELETE,
                TelegramMessageMutation.PIN,
                TelegramMessageMutation.UNPIN,
                -> require(request.messageId != null)
            }
            request
        } catch (_: Exception) {
            null
        }

    private fun parseTelegramChatMutation(map: Map<String, Any?>): TelegramChatMutationRequest? =
        try {
            TelegramChatMutationRequest(
                operation = enumValue(map.string("operation")),
                chatId = map.string("chatId"),
                title = map.optionalString("title", preserveBlank = true),
                description = map.optionalString("description", preserveBlank = true),
                permissions = map.objectMap("permissions")?.let(::parseTelegramPermissions),
                useIndependentPermissions = map.boolean("useIndependentPermissions"),
                photo = map.objectMap("photo")?.let(::parseTelegramAttachment),
                stickerSetName = map.optionalString("stickerSetName"),
            ).also { request ->
                require(validTelegramChatId(request.chatId))
                require(request.stickerSetName == null || request.stickerSetName.length <= TELEGRAM_STICKER_SET_NAME_MAX_LENGTH)
                when (request.operation) {
                    TelegramChatMutation.UPDATE -> {
                        require(request.title != null || request.description != null)
                        require(request.permissions == null && request.photo == null && request.stickerSetName == null)
                        require(request.title == null || request.title.length in 1..TELEGRAM_TITLE_MAX_LENGTH)
                        require(request.description == null || request.description.length <= TELEGRAM_DESCRIPTION_MAX_LENGTH)
                    }
                    TelegramChatMutation.SET_PERMISSIONS -> {
                        require(request.permissions != null)
                        require(request.title == null && request.description == null && request.photo == null && request.stickerSetName == null)
                    }
                    TelegramChatMutation.SET_PHOTO -> {
                        require(request.photo?.type == TelegramAttachmentType.PHOTO)
                        require(request.photo.dataBase64 != null)
                        require(request.title == null && request.description == null && request.permissions == null && request.stickerSetName == null)
                    }
                    TelegramChatMutation.SET_STICKER_SET -> {
                        require(request.stickerSetName != null)
                        require(request.title == null && request.description == null && request.permissions == null && request.photo == null)
                    }
                    TelegramChatMutation.DELETE_PHOTO,
                    TelegramChatMutation.UNPIN_ALL,
                    TelegramChatMutation.DELETE_STICKER_SET,
                    -> require(
                        request.title == null && request.description == null && request.permissions == null &&
                            request.photo == null && request.stickerSetName == null,
                    )
                }
            }
        } catch (_: Exception) {
            null
        }

    private fun parseTelegramTopicMutation(map: Map<String, Any?>): TelegramTopicMutationRequest? =
        try {
            TelegramTopicMutationRequest(
                operation = enumValue(map.string("operation")),
                chatId = map.string("chatId"),
                threadId = map.integer("threadId"),
                name = map.optionalString("name", preserveBlank = true),
                iconColor = map.integer("iconColor"),
                iconCustomEmojiId = map.optionalString("iconCustomEmojiId", preserveBlank = true),
            ).also { request ->
                require(validTelegramChatId(request.chatId))
                require(request.threadId == null || request.threadId > 0)
                require(request.name == null || request.name.length in 1..TELEGRAM_TOPIC_NAME_MAX_LENGTH)
                require(request.iconCustomEmojiId == null || request.iconCustomEmojiId.length <= 128)
                require(request.iconColor == null || request.iconColor in TELEGRAM_TOPIC_ICON_COLORS)
                when (request.operation) {
                    TelegramTopicMutation.CREATE -> require(request.threadId == null && request.name != null)
                    TelegramTopicMutation.UPDATE -> require(request.threadId != null && (request.name != null || request.iconCustomEmojiId != null))
                    TelegramTopicMutation.CLOSE,
                    TelegramTopicMutation.REOPEN,
                    TelegramTopicMutation.DELETE,
                    TelegramTopicMutation.UNPIN_ALL,
                    -> require(request.threadId != null)
                    TelegramTopicMutation.GENERAL_UPDATE ->
                        require(request.threadId == null && request.name != null && request.iconColor == null && request.iconCustomEmojiId == null)
                    TelegramTopicMutation.GENERAL_CLOSE,
                    TelegramTopicMutation.GENERAL_REOPEN,
                    TelegramTopicMutation.GENERAL_HIDE,
                    TelegramTopicMutation.GENERAL_UNHIDE,
                    TelegramTopicMutation.GENERAL_UNPIN_ALL,
                    -> require(request.threadId == null && request.name == null && request.iconColor == null && request.iconCustomEmojiId == null)
                }
            }
        } catch (_: Exception) {
            null
        }

    private fun parseTelegramInviteMutation(map: Map<String, Any?>): TelegramInviteMutationRequest? =
        try {
            TelegramInviteMutationRequest(
                operation = enumValue(map.string("operation")),
                chatId = map.string("chatId"),
                inviteLink = map.optionalString("inviteLink"),
                name = map.optionalString("name", preserveBlank = true),
                expireDate = map.integer("expireDate"),
                memberLimit = map.integer("memberLimit"),
                createsJoinRequest = map.boolean("createsJoinRequest"),
            ).also { request ->
                require(validTelegramChatId(request.chatId))
                require(request.name == null || request.name.length <= TELEGRAM_INVITE_NAME_MAX_LENGTH)
                require(request.expireDate == null || request.expireDate > 0)
                require(request.memberLimit == null || request.memberLimit in 1..TELEGRAM_INVITE_MEMBER_LIMIT_MAX)
                require(request.createsJoinRequest != true || request.memberLimit == null)
                when (request.operation) {
                    TelegramInviteMutation.CREATE -> require(request.inviteLink == null)
                    TelegramInviteMutation.EDIT -> require(!request.inviteLink.isNullOrBlank())
                    TelegramInviteMutation.REVOKE -> require(!request.inviteLink.isNullOrBlank())
                }
            }
        } catch (_: Exception) {
            null
        }

    private fun parseTelegramMemberMutation(map: Map<String, Any?>): TelegramMemberMutationRequest? =
        try {
            TelegramMemberMutationRequest(
                operation = enumValue(map.string("operation")),
                chatId = map.string("chatId"),
                userId = map.long("userId") ?: error("userId required"),
                untilDate = map.integer("untilDate"),
                revokeMessages = map.boolean("revokeMessages"),
                onlyIfBanned = map.boolean("onlyIfBanned"),
                permissions = map.objectMap("permissions")?.let(::parseTelegramPermissions),
                useIndependentPermissions = map.boolean("useIndependentPermissions"),
                administratorRights = map.objectMap("administratorRights")?.let(::parseTelegramAdministratorRights),
                customTitle = map.optionalString("customTitle", preserveBlank = true),
            ).also { request ->
                require(validTelegramChatId(request.chatId))
                require(request.userId > 0)
                require(request.untilDate == null || request.untilDate > 0)
                require(request.customTitle == null || request.customTitle.length in 0..TELEGRAM_ADMIN_TITLE_MAX_LENGTH)
                when (request.operation) {
                    TelegramMemberMutation.BAN ->
                        require(request.permissions == null && request.administratorRights == null && request.customTitle == null)
                    TelegramMemberMutation.UNBAN ->
                        require(
                            request.untilDate == null && request.revokeMessages == null && request.permissions == null &&
                                request.administratorRights == null && request.customTitle == null,
                        )
                    TelegramMemberMutation.RESTRICT ->
                        require(request.permissions != null && request.administratorRights == null && request.customTitle == null)
                    TelegramMemberMutation.PROMOTE ->
                        require(
                            request.administratorRights != null && request.permissions == null && request.customTitle == null &&
                                request.untilDate == null && request.revokeMessages == null && request.onlyIfBanned == null,
                        )
                    TelegramMemberMutation.SET_ADMIN_TITLE ->
                        require(
                            request.customTitle != null && request.permissions == null && request.administratorRights == null &&
                                request.untilDate == null && request.revokeMessages == null && request.onlyIfBanned == null,
                        )
                    TelegramMemberMutation.APPROVE_JOIN_REQUEST,
                    TelegramMemberMutation.DECLINE_JOIN_REQUEST,
                    -> require(
                        request.permissions == null && request.administratorRights == null && request.customTitle == null &&
                            request.untilDate == null && request.revokeMessages == null && request.onlyIfBanned == null,
                    )
                }
            }
        } catch (_: Exception) {
            null
        }

    private fun parseTelegramButton(map: Map<*, *>): TelegramButtonSpec {
        val text = map["text"]?.toString().orEmpty()
        val url = map["url"]?.toString().orEmpty()
        require(text.length in 1..TELEGRAM_BUTTON_TEXT_MAX_LENGTH)
        require(url.length in 1..TELEGRAM_URL_MAX_LENGTH)
        require(url.startsWith("https://") || url.startsWith("http://") || url.startsWith("tg://"))
        return TelegramButtonSpec(text, url)
    }

    private fun parseTelegramAttachment(map: Map<String, Any?>): TelegramAttachmentSpec {
        val media = map.optionalString("media")
        val fileName = map.optionalString("fileName")
        val dataBase64 = map.optionalString("dataBase64")
        require((media == null) != (dataBase64 == null))
        require(dataBase64 == null || !fileName.isNullOrBlank())
        require(fileName == null || (fileName.length <= 128 && '/' !in fileName && '\\' !in fileName))
        if (dataBase64 != null) {
            require(java.util.Base64.getDecoder().decode(dataBase64).size <= TELEGRAM_ATTACHMENT_MAX_BYTES)
        }
        return TelegramAttachmentSpec(
            type = enumValue(map.string("type")),
            media = media,
            fileName = fileName,
            dataBase64 = dataBase64,
            hasSpoiler = map.boolean("hasSpoiler"),
        )
    }

    private fun parseTelegramPermissions(map: Map<String, Any?>): TelegramChatPermissionsSpec {
        require(map.isNotEmpty())
        val allowed =
            setOf(
                "canSendMessages", "canSendAudios", "canSendDocuments", "canSendPhotos", "canSendVideos",
                "canSendVideoNotes", "canSendVoiceNotes", "canSendPolls", "canSendOtherMessages",
                "canAddWebPagePreviews", "canChangeInfo", "canInviteUsers", "canPinMessages", "canManageTopics",
            )
        require(map.keys.all(allowed::contains))
        require(map.values.all { it is Boolean })
        return TelegramChatPermissionsSpec(
            canSendMessages = map.boolean("canSendMessages"),
            canSendAudios = map.boolean("canSendAudios"),
            canSendDocuments = map.boolean("canSendDocuments"),
            canSendPhotos = map.boolean("canSendPhotos"),
            canSendVideos = map.boolean("canSendVideos"),
            canSendVideoNotes = map.boolean("canSendVideoNotes"),
            canSendVoiceNotes = map.boolean("canSendVoiceNotes"),
            canSendPolls = map.boolean("canSendPolls"),
            canSendOtherMessages = map.boolean("canSendOtherMessages"),
            canAddWebPagePreviews = map.boolean("canAddWebPagePreviews"),
            canChangeInfo = map.boolean("canChangeInfo"),
            canInviteUsers = map.boolean("canInviteUsers"),
            canPinMessages = map.boolean("canPinMessages"),
            canManageTopics = map.boolean("canManageTopics"),
        )
    }

    private fun parseTelegramAdministratorRights(map: Map<String, Any?>): TelegramAdministratorRightsSpec {
        require(map.isNotEmpty())
        val allowed =
            setOf(
                "canManageChat", "canChangeInfo", "canPostMessages", "canEditMessages", "canDeleteMessages",
                "canInviteUsers", "canRestrictMembers", "canPinMessages", "canPromoteMembers",
                "canManageVideoChats", "canManageTopics", "canPostStories", "canEditStories",
                "canDeleteStories", "isAnonymous",
            )
        require(map.keys.all(allowed::contains))
        require(map.values.all { it is Boolean })
        return TelegramAdministratorRightsSpec(
            canManageChat = map.boolean("canManageChat"),
            canChangeInfo = map.boolean("canChangeInfo"),
            canPostMessages = map.boolean("canPostMessages"),
            canEditMessages = map.boolean("canEditMessages"),
            canDeleteMessages = map.boolean("canDeleteMessages"),
            canInviteUsers = map.boolean("canInviteUsers"),
            canRestrictMembers = map.boolean("canRestrictMembers"),
            canPinMessages = map.boolean("canPinMessages"),
            canPromoteMembers = map.boolean("canPromoteMembers"),
            canManageVideoChats = map.boolean("canManageVideoChats"),
            canManageTopics = map.boolean("canManageTopics"),
            canPostStories = map.boolean("canPostStories"),
            canEditStories = map.boolean("canEditStories"),
            canDeleteStories = map.boolean("canDeleteStories"),
            isAnonymous = map.boolean("isAnonymous"),
        )
    }

    private fun parseEmbed(map: Map<String, Any?>): DiscordEmbedSpec =
        DiscordEmbedSpec(
            title = map.optionalString("title", preserveBlank = true),
            description = map.optionalString("description", preserveBlank = true),
            url = map.optionalString("url"),
            color = map.optionalString("color"),
            timestamp = map.optionalString("timestamp"),
            authorName = map.optionalString("authorName", preserveBlank = true),
            authorUrl = map.optionalString("authorUrl"),
            authorIconUrl = map.optionalString("authorIconUrl"),
            footerText = map.optionalString("footerText", preserveBlank = true),
            footerIconUrl = map.optionalString("footerIconUrl"),
            thumbnailUrl = map.optionalString("thumbnailUrl"),
            imageUrl = map.optionalString("imageUrl"),
            fields =
                map.mapList("fields").map { field ->
                    DiscordEmbedFieldSpec(
                        name = field.string("name"),
                        value = field.string("value"),
                        inline = field.boolean("inline") ?: false,
                    )
                },
        )

    private fun parseAttachment(map: Map<String, Any?>): DiscordAttachmentSpec =
        DiscordAttachmentSpec(
            fileName = map.string("fileName"),
            dataBase64 = map.string("dataBase64"),
            description = map.optionalString("description", preserveBlank = true),
        )

    private fun parsePermissionOverride(map: Map<String, Any?>): DiscordPermissionOverrideSpec =
        DiscordPermissionOverrideSpec(
            targetType = map.string("targetType"),
            targetId = map.string("targetId"),
            allow = map.stringSet("allow"),
            deny = map.stringSet("deny"),
        ).also { require(validSnowflake(it.targetId)) }

    private fun Map<String, Any?>.string(key: String): String =
        this[key]?.toString()?.trim()?.takeIf(String::isNotEmpty) ?: error("$key required")

    private fun Map<String, Any?>.optionalString(
        key: String,
        preserveBlank: Boolean = false,
    ): String? {
        if (!containsKey(key) || this[key] == null) return null
        val value = this[key].toString()
        return if (preserveBlank) value else value.trim().takeIf(String::isNotEmpty)
    }

    private fun Map<String, Any?>.boolean(key: String): Boolean? = this[key] as? Boolean

    private fun Map<String, Any?>.integer(key: String): Int? = (this[key] as? Number)?.toInt()

    private fun Map<String, Any?>.long(key: String): Long? =
        when (val value = this[key]) {
            is Number -> value.toLong()
            is String -> value.toLongOrNull()
            else -> null
        }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.objectMap(key: String): Map<String, Any?>? =
        this[key]?.let { it as? Map<String, Any?> ?: error("$key must be an object") }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.mapList(key: String): List<Map<String, Any?>> =
        (this[key] as? List<*>)?.map { it as? Map<String, Any?> ?: error("$key must contain objects") }.orEmpty()

    private fun Map<String, Any?>.stringSet(key: String): Set<String> =
        (this[key] as? List<*>)?.map { it?.toString() ?: error("$key must contain strings") }?.toSet().orEmpty()

    private inline fun <reified T : Enum<T>> enumValue(value: String): T =
        enumValueOf(value.trim().uppercase().replace('-', '_'))

    private fun validSnowflake(value: String): Boolean =
        value.length in 17..20 && value.all(Char::isDigit)

    private fun validTelegramChatId(value: String): Boolean {
        val parsed = value.toLongOrNull() ?: return false
        return parsed != 0L && parsed.toString() == value
    }

    private fun respond(
        exchange: HttpExchange,
        code: Int,
        body: String,
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private data class SimulateRequest(
        val player: String = "",
        val message: String = "",
        val rawText: String? = null,
        val server: String? = "survival",
        val replyToBot: Boolean = false,
        val continuationWithBot: Boolean = false,
        val waitSeconds: Int = 45,
    )

    private data class DiscordSendHttpRequest(
        val channelId: String,
        val content: String,
        val replyToMessageId: String?,
        val confirmation: String,
    )

    companion object {
        private const val CHAT_DELIVERY_TIMEOUT_SECONDS = 20L
        private const val MAX_CHAT_REQUEST_BODY_BYTES = 16 * 1024
        private const val DISCORD_MESSAGE_MAX_LENGTH = 2_000
        private const val DISCORD_GUILD_NAME_MAX_LENGTH = 100
        private const val DISCORD_GUILD_DESCRIPTION_MAX_LENGTH = 1_200
        private const val DISCORD_IMAGE_MAX_BYTES = 8 * 1024 * 1024
        private const val DISCORD_INVITE_MAX_AGE_SECONDS = 604_800
        private const val DISCORD_INVITE_MAX_USES = 100
        private val DISCORD_THREAD_ARCHIVE_MINUTES = setOf(60, 1_440, 4_320, 10_080)
        private val DISCORD_AFK_TIMEOUT_SECONDS = setOf(60, 300, 900, 1_800, 3_600)
        private const val DISCORD_REQUEST_TIMEOUT_SECONDS = 15L
        private const val TELEGRAM_MESSAGE_MAX_LENGTH = 4_096
        private const val TELEGRAM_CAPTION_MAX_LENGTH = 1_024
        private const val TELEGRAM_TITLE_MAX_LENGTH = 128
        private const val TELEGRAM_DESCRIPTION_MAX_LENGTH = 255
        private const val TELEGRAM_TOPIC_NAME_MAX_LENGTH = 128
        private const val TELEGRAM_INVITE_NAME_MAX_LENGTH = 32
        private const val TELEGRAM_STICKER_SET_NAME_MAX_LENGTH = 64
        private const val TELEGRAM_ADMIN_TITLE_MAX_LENGTH = 16
        private const val TELEGRAM_INVITE_MEMBER_LIMIT_MAX = 99_999
        private const val TELEGRAM_BUTTON_ROWS_MAX = 8
        private const val TELEGRAM_BUTTONS_PER_ROW_MAX = 8
        private const val TELEGRAM_BUTTON_TEXT_MAX_LENGTH = 64
        private const val TELEGRAM_URL_MAX_LENGTH = 2_048
        private const val TELEGRAM_ATTACHMENT_MAX_BYTES = 8 * 1024 * 1024
        private val TELEGRAM_TOPIC_ICON_COLORS = setOf(7_322_096, 16_766_590, 13_338_331, 9_367_192, 16_749_490, 16_478_047)
        private const val TELEGRAM_REQUEST_TIMEOUT_SECONDS = 15L
        private const val MAX_REQUEST_BODY_BYTES = 12 * 1024 * 1024
    }
}

internal object ProxyRuntimeHealth : RuntimeHealthProvider {
    private val renderer = StructuredRuntimeHealthLine()
    private val registry =
        RuntimeHealthRegistry("proxyarc").apply {
            register("runtime", ::runtimeContribution)
            markReady()
        }

    override fun snapshot() = registry.snapshot()

    fun line(): String = renderer.line(snapshot())

    private fun runtimeContribution(): RuntimeHealthContribution {
        val modules = moduleRuntimeHealth(ModuleRegistry.getRuntimeStatuses())
        val discord = if (IngressRole.secondary) emptyMap() else
            Velocity.discordBot?.healthDependencies() ?: mapOf("discord_initialized" to false)
        val dependencies = ProxyRedisHealthBinding.dependencies(Velocity.redisManager) + discord
        return withDependencyHealth(modules, dependencies).copy(
            schemas =
                modules.schemas +
                    mapOf(
                        "discord_identity" to DiscordIdentityStore.CURRENT_SCHEMA_VERSION,
                        "discord_integration" to DiscordIntegrationStore.CURRENT_SCHEMA_VERSION,
                        "telegram_identity" to TelegramIdentityStore.CURRENT_SCHEMA_VERSION,
                    ),
        )
    }
}

internal fun withDependencyHealth(
    modules: RuntimeHealthContribution,
    dependencies: Map<String, Boolean>,
): RuntimeHealthContribution = modules.copy(
    state = if (modules.state == ru.arc.observability.RuntimeHealthState.UP && dependencies.values.any { !it }) {
        ru.arc.observability.RuntimeHealthState.DEGRADED
    } else modules.state,
    dependencies = modules.dependencies + dependencies,
)
