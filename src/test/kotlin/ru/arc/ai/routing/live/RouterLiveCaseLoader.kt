package ru.arc.ai.routing.live

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import ru.arc.ai.routing.context.RouterContext
import ru.arc.ai.routing.history.RouteRecord
import ru.arc.ai.routing.ingress.InboundMessage
import ru.arc.ai.routing.ingress.InboundMeta
import ru.arc.ai.routing.router.RouteIntent
import ru.arc.ai.routing.survey.BugSurveySession
import ru.arc.ai.tickets.IssueTicket
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

data class RouterLiveCase(
    val id: String,
    val input: RouterLiveCaseInput,
    val expected: String,
)

data class RouterLiveCaseInput(
    // Gson invokes the no-arg constructor so omitted JSON fields retain their Kotlin defaults.
    val player: String = "",
    val message: String = "",
    val raw_text: String? = null,
    val server: String? = null,
    val source: String = "game",
    val directed_at_bot: Boolean = false,
    val reply_to_bot: Boolean = false,
    val continuation_with_bot: Boolean = false,
    val seconds_since_bot: Int? = null,
    val reply_to_player: String? = null,
    val chat_allowed: Boolean? = null,
    val open_ticket_id: String? = null,
    val open_ticket_status: String = "open",
    val open_ticket_summary: String? = null,
    val open_ticket_server: String? = null,
    val recent_chat: List<String> = emptyList(),
    val active_bug_survey: Boolean = false,
    val survey_ticket: String? = null,
    val survey_topic: String? = null,
    val recent_routes: List<RouterLiveRoute> = emptyList(),
)

data class RouterLiveRoute(
    val time: String,
    val intent: String,
    val confidence: Double,
    val message: String,
)

object RouterLiveCaseLoader {
    private val gson = Gson()

    fun load(resourcePath: String = "/router_eval/cases.json"): List<RouterLiveCase> {
        val stream =
            RouterLiveCaseLoader::class.java.getResourceAsStream(resourcePath)
                ?: error("Missing test resource: $resourcePath")
        val type = object : TypeToken<List<RouterLiveCase>>() {}.type
        val cases = stream.bufferedReader(Charsets.UTF_8).use { gson.fromJson<List<RouterLiveCase>>(it, type) }
        require(cases.isNotEmpty()) { "Empty router suite: $resourcePath" }
        val ids = mutableSetOf<String>()
        for (case in cases) {
            require(case.id.isNotBlank() && ids.add(case.id)) { "Missing or duplicate router case id: ${case.id}" }
            require(case.input.player.isNotBlank() && case.input.message.isNotBlank()) { "Incomplete router case: ${case.id}" }
            expectedIntent(case)
        }
        return cases
    }

    fun toContext(case: RouterLiveCase): RouterContext {
        val input = case.input
        val rawText = input.raw_text ?: input.message
        val source =
            when (input.source.lowercase()) {
                "discord" -> InboundMessage.Source.DISCORD
                "game" -> InboundMessage.Source.GAME
                else -> error("Unknown source for ${case.id}: ${input.source}")
            }

        val openTicket =
            input.open_ticket_id?.let { id ->
                IssueTicket(
                    ticketId = id,
                    threadId = "test-thread",
                    starterMessageId = null,
                    reporter = input.player,
                    title = input.open_ticket_summary ?: "bug",
                    createdAt = 1L,
                    status = input.open_ticket_status,
                    server = input.open_ticket_server,
                )
            }

        val recentRoutes =
            input.recent_routes.map { route ->
                val time = LocalDate.ofEpochDay(0).atTime(LocalTime.parse(route.time)).atZone(ZoneId.systemDefault())
                RouteRecord(
                    timestampMs = time.toInstant().toEpochMilli(),
                    intent = requireNotNull(RouteIntent.fromWire(route.intent)) { "Unknown route for ${case.id}: ${route.intent}" },
                    messageSnippet = route.message,
                    confidence = route.confidence,
                )
            }

        return RouterContext(
            message =
                InboundMessage(
                    player = input.player,
                    rawText = rawText,
                    displayText = input.message,
                    timestampMs = System.currentTimeMillis(),
                    server = input.server,
                    source = source,
                ),
            meta =
                InboundMeta(
                    directedAtBot = input.directed_at_bot,
                    replyToBot = input.reply_to_bot,
                    continuationWithBot = input.continuation_with_bot,
                    secondsSinceBot = input.seconds_since_bot,
                    replyToPlayer = input.reply_to_player,
                ),
            recentChat = input.recent_chat,
            openTicket = openTicket,
            recentOpenTickets = emptyList(),
            recentRoutes = recentRoutes,
            activeBugSurvey =
                if (input.active_bug_survey) {
                    BugSurveySession(
                        player = input.player,
                        startedAtMs = 1L,
                        lastActivityAtMs = 1L,
                        ticketId = input.survey_ticket,
                        topicHint = input.survey_topic,
                        participants = linkedSetOf(input.player),
                    )
                } else {
                    null
                },
        )
    }

    fun expectedIntent(case: RouterLiveCase): RouteIntent =
        requireNotNull(RouteIntent.fromWire(case.expected)) { "Unknown intent for ${case.id}: ${case.expected}" }
}
