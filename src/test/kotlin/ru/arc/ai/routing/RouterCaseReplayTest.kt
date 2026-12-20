package ru.arc.ai.routing

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import ru.arc.ai.routing.dispatch.RouteDecisionPolicy
import ru.arc.ai.routing.ingress.InboundMessage
import ru.arc.ai.routing.live.RouterLiveCaseLoader
import ru.arc.ai.routing.router.AssistantRouter
import ru.arc.ai.routing.router.RouteDecision
import ru.arc.ai.routing.router.RouteIntent
import ru.arc.ai.routing.router.RoutePrefilter
import ru.arc.ai.routing.router.RouterConfig
import ru.arc.ai.routing.router.RouterLlmGateway
import ru.arc.ai.routing.router.RouterPrompt
import ru.arc.ai.routing.survey.BugSurveySessionStore
import ru.arc.ai.tickets.IssueTicketStore
import ru.arc.config.EmptyConfig
import java.util.concurrent.CompletableFuture

class RouterCaseReplayTest : FreeSpec({
    val cases = RouterLiveCaseLoader.load()

    "a plain in-game message has no ticket, conversation or permission to respond" {
        val context = RouterLiveCaseLoader.toContext(cases.single { it.id == "skip_greeting" })
        context.message.source shouldBe InboundMessage.Source.GAME
        context.message.rawText shouldBe "че как все"
        val payload = context.toUserContent()
        payload shouldContain "chat_allowed=false"
        payload shouldNotContain "open_ticket:"
        payload shouldNotContain "recent_chat:"
        payload shouldNotContain "recent_routes:"
    }

    "a follow-up keeps the open ticket, private reply and bug route in the router request" {
        val context = RouterLiveCaseLoader.toContext(cases.single { it.id == "bug_followup_after_pm" })
        context.meta.replyToBot shouldBe true
        val previous = context.recentRoutes.single()
        previous.intent shouldBe RouteIntent.BUG
        previous.messageSnippet shouldBe "у меня баг"
        previous.confidence shouldBe 0.85
        val payload = context.toUserContent()
        payload shouldContain "id=RB-00001\nstatus=open\nsummary=rtp"
        payload shouldContain "личка: rtp не пашет"
        payload shouldContain "recent_routes:\n- 21:49:56 bug conf="
        payload shouldContain "chat_allowed=true"
    }

    "ordinary chat is ignored but a direct mention reaches chat even without the global prefix" {
        val config = RouterConfig.from(EmptyConfig)
        for (id in listOf("skip_greeting", "chat_how_are_you_assistant_no_prefix", "chat_assistant_no_prefix_greeting")) {
            val case = cases.single { it.id == id }
            val decision = RoutePrefilter.classify(RouterLiveCaseLoader.toContext(case), config)
            withClue(id) { decision?.intent shouldBe RouterLiveCaseLoader.expectedIntent(case) }
        }
    }

    "an identical world name follows different routes inside and outside an active bug survey" {
        val chat = cases.single { it.id == "bug_continue_after_route_bug" }
        val survey = cases.single { it.id == "survey_continue_after_route_bug" }
        val publicContext = RouterLiveCaseLoader.toContext(chat)
        val surveyContext = RouterLiveCaseLoader.toContext(survey)
        publicContext.message.displayText shouldBe surveyContext.message.displayText
        publicContext.toUserContent() shouldNotContain "active_bug_survey"
        surveyContext.toUserContent() shouldContain "active_bug_survey=true\nsurvey_primary=grocer\nsurvey_ticket=RB-00007"
        val config = RouterConfig.from(EmptyConfig)
        RoutePrefilter.classify(publicContext, config)?.intent shouldBe RouteIntent.CHAT
        RoutePrefilter.classify(surveyContext, config)?.intent shouldBe RouteIntent.BUG
    }

    "the post-filter uses the active survey and open ticket even if the model returns chat" {
        val config = RouterConfig.from(EmptyConfig)
        val modelChat = RouteDecision(RouteIntent.CHAT, 0.9, "model", """{"intent":"chat"}""")
        fun finalIntent(id: String): RouteIntent {
            val context = RouterLiveCaseLoader.toContext(cases.single { it.id == id })
            IssueTicketStore.bind(null)
            BugSurveySessionStore.clear()
            try {
                context.openTicket?.let(IssueTicketStore::save)
                context.activeBugSurvey?.let { survey ->
                    BugSurveySessionStore.openOrTouch(survey.player)
                    survey.ticketId?.let { BugSurveySessionStore.bindTicket(survey.player, it, survey.topicHint) }
                }
                return RouteDecisionPolicy.apply(context.message, context.meta, modelChat, config).intent
            } finally {
                IssueTicketStore.bind(null)
                BugSurveySessionStore.clear()
            }
        }
        finalIntent("bug_followup_short_no") shouldBe RouteIntent.CHAT
        finalIntent("survey_followup_short_no") shouldBe RouteIntent.BUG
        finalIntent("survey_followup_close") shouldBe RouteIntent.BUG
        finalIntent("bug_assistant_fixed_question") shouldBe RouteIntent.CHAT
        finalIntent("bug_assistant_with_open_ticket") shouldBe RouteIntent.CHAT
    }

    "asking if the server is fixed should not turn into a ticket resolution" {
        val message = RouterLiveCaseLoader.toContext(cases.single { it.id == "bug_assistant_fixed_question" })
        val config = RouterConfig.from(EmptyConfig)
        RoutePrefilter.classify(message, config)?.intent shouldBe RouteIntent.CHAT
    }

    "a missing intent takes the existing fallback once while an explicit skip stops immediately" {
        val context = RouterLiveCaseLoader.toContext(cases.single { it.id == "skip_greeting" })
        val config = RouterConfig.from(EmptyConfig).copy(model = "primary", fallbackModel = "fallback")
        val calls = mutableListOf<String>()
        val skip = """{"intent":"skip","confidence":1.0,"reason":"ordinary chat"}"""
        var firstResponse = "{}"
        val gateway = RouterLlmGateway { _, _, model, _ ->
            calls.add(model)
            CompletableFuture.completedFuture(if (model == config.model) firstResponse else skip)
        }
        val router = AssistantRouter(RouterPrompt.forTest("test"), gateway, config)
        router.classify(context).join().model shouldBe "fallback"
        calls shouldBe listOf("primary", "fallback")
        calls.clear()
        firstResponse = skip
        router.classify(context).join().model shouldBe "primary"
        calls shouldBe listOf("primary")
    }

    "a misspelled expected route cannot turn a failed classification into a successful skip" {
        shouldThrow<IllegalArgumentException> {
            RouterLiveCaseLoader.expectedIntent(cases.first().copy(expected = "cht"))
        }
    }

    "each model example builds a router request with its original message and chat permissions" {
        for (case in cases) {
            withClue(case.id) {
                val payload = RouterLiveCaseLoader.toContext(case).toUserContent()
                payload shouldContain "player=${case.input.player}"
                payload shouldContain "message=${case.input.message}"
                case.input.chat_allowed?.let { payload shouldContain "chat_allowed=$it" }
            }
        }
    }
})
