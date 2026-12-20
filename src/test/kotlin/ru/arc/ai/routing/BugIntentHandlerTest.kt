package ru.arc.ai.routing

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.Called
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifySequence
import ru.arc.ai.AssistantRunMode
import ru.arc.ai.routing.dispatch.DispatchServices
import ru.arc.ai.routing.dispatch.RouteDedup
import ru.arc.ai.routing.dispatch.assistant.AssistantAgentDispatch
import ru.arc.ai.routing.dispatch.assistant.BugSurveyAgentDispatch
import ru.arc.ai.routing.dispatch.handlers.BugIntentHandler
import ru.arc.ai.routing.history.RouteHistoryStore
import ru.arc.ai.routing.ingress.InboundMessage
import ru.arc.ai.routing.ingress.InboundMeta
import ru.arc.ai.routing.pipeline.PipelineContext
import ru.arc.ai.routing.router.RouteDecision
import ru.arc.ai.routing.router.RouteIntent
import ru.arc.ai.routing.router.RouterConfig
import ru.arc.ai.routing.survey.BugSurveySessionStore
import ru.arc.ai.tickets.IssueTicket
import ru.arc.ai.tickets.IssueTicketStore
import ru.arc.config.Config
import ru.arc.config.EmptyConfig
import java.nio.file.Files

class BugIntentHandlerTest : FreeSpec({
    fun clearState() {
        BugSurveySessionStore.clear()
        RouteDedup.clear()
        IssueTicketStore.bind(null)
    }
    beforeEach { clearState() }
    afterEach { clearState() }

    "observe-only does not start an agent or survey even on direct bug dispatch" {
        val fixture = BugDispatchFixture(bugConfig("observe-only: true"))
        fixture.dispatch("Tester", "rtp не работает")

        BugSurveySessionStore.activeCount() shouldBe 0
        verify { fixture.survey wasNot Called }
        verify { fixture.legacy wasNot Called }
    }

    "a fresh report becomes an investigation only after a ticket exists and ends when closed" {
        val fixture = BugDispatchFixture()
        val first = fixture.dispatch("Koxae", "помогитя баг")
        val detail = fixture.dispatch("Koxae", "не растёт кокос", reply = true)
        BugSurveySessionStore.isActive("Koxae") shouldBe false

        val ticket = IssueTicket("RB-00010", "thread", null, "Koxae", "палка строителя", 1L)
        IssueTicketStore.save(ticket)
        val command = fixture.dispatch("Koxae", "палка строителя не пашет на survival")
        val session = BugSurveySessionStore.findForPlayer("Koxae").shouldNotBeNull()
        val followUp = fixture.dispatch("Koxae", "а, в левую руку блок надо было", reply = true)
        BugSurveySessionStore.findForPlayer("Koxae") shouldBeSameInstanceAs session

        IssueTicketStore.save(ticket.copy(status = IssueTicket.STATUS_CLOSED))
        BugSurveySessionStore.close("Koxae", "resolved") shouldBe true
        val fresh = fixture.dispatch("Koxae", "другой баг — /rtp не работает")
        BugSurveySessionStore.isActive("Koxae") shouldBe false
        verifySequence {
            fixture.legacy.enqueue(first, AssistantRunMode.BUG)
            fixture.legacy.enqueue(detail, AssistantRunMode.BUG)
            fixture.survey.enqueue(command, session)
            fixture.survey.enqueue(followUp, session)
            fixture.legacy.enqueue(fresh, AssistantRunMode.BUG)
        }
    }

    "a question links two witnesses to one reporter and releases both when closed" {
        val fixture = BugDispatchFixture()
        val reporter = "GrocerMC"
        val first = fixture.dispatch(reporter, "про RB-00042 ещё вопрос")
        val session = BugSurveySessionStore.get(reporter).shouldNotBeNull()
        BugSurveySessionStore.bindTicket(reporter, "RB-00042", "rtp")
        BugSurveySessionStore.markAwaitingGlobalResponses(reporter, "у кого ещё не работает /rtp?")

        val reply = fixture.dispatch("Koxae", "команда не телепортирует", reply = true)
        val short = fixture.dispatch("yarostuf", "да")
        val primary = fixture.dispatch(reporter, "у меня точно не работает", reply = true)
        // The global window expires. A linked witness can still add details to the same ticket.
        session.lastGlobalAskedAtMs = 0L
        val detail = fixture.dispatch("Koxae", "жму /rtp в мире биомов")
        val late = fixture.dispatch("Late", "да, у меня тоже", reply = true)

        session.participants shouldBe setOf(reporter, "Koxae", "yarostuf")
        session.ticketId shouldBe "RB-00042"
        BugSurveySessionStore.findForPlayer("Late").shouldBeNull()
        BugSurveySessionStore.activeCount() shouldBe 1
        verifySequence {
            fixture.survey.enqueue(first, session)
            fixture.survey.enqueue(reply, session)
            fixture.survey.enqueue(short, session)
            fixture.survey.enqueue(primary, session)
            fixture.survey.enqueue(detail, session)
            fixture.legacy.enqueue(late, AssistantRunMode.BUG)
        }

        BugSurveySessionStore.close(reporter, "fixed") shouldBe true
        for (player in listOf(reporter, "Koxae", "yarostuf")) {
            BugSurveySessionStore.findForPlayer(player).shouldBeNull()
        }
        // Reopening under the same name must not reattach witnesses from the old inquiry.
        BugSurveySessionStore.openOrTouch(reporter)
        BugSurveySessionStore.findForPlayer("Koxae").shouldBeNull()
        BugSurveySessionStore.findForPlayer("yarostuf").shouldBeNull()
    }

    "disabled surveys route ticket references only to the ordinary bug agent" {
        val fixture = BugDispatchFixture(bugConfig("survey: {enabled: false}"))
        IssueTicketStore.save(IssueTicket("RB-00042", "thread", null, "GrocerMC", "rtp", 1L))
        val message = fixture.dispatch("GrocerMC", "на survival жму /rtp")
        verify(exactly = 1) { fixture.legacy.enqueue(message, AssistantRunMode.BUG) }
        verify { fixture.survey wasNot Called }
        BugSurveySessionStore.activeCount() shouldBe 0
    }
})

private fun bugConfig(setting: String): Config {
    val directory = Files.createTempDirectory("bug-intent")
    try {
        Files.writeString(directory.resolve("assistant.yml"), "bug:\n  $setting\n")
        return Config(directory, "assistant.yml")
    } finally {
        directory.toFile().deleteRecursively()
    }
}

// Stop at the two agent queues. The dispatch, ticket cache, session index and deduplication are real.
private class BugDispatchFixture(config: Config = EmptyConfig) {
    val survey = mockk<BugSurveyAgentDispatch>(relaxed = true)
    val legacy = mockk<AssistantAgentDispatch>(relaxed = true)
    private val handler = BugIntentHandler(survey, legacy)
    private val router = RouterConfig.from(config)
    private val services = DispatchServices(mockk(relaxed = true), router, config, RouteHistoryStore(router.maxRouteHistory))

    fun dispatch(player: String, text: String, reply: Boolean = false): PipelineContext {
        val context =
            PipelineContext(
                message = InboundMessage(player, text, text, 1L, "survival", InboundMessage.Source.GAME),
                meta = InboundMeta(false, reply, reply, null, null),
                decision = RouteDecision(RouteIntent.BUG, 0.98, "prefilter:clear_bug", ""),
            )
        handler.dispatch(context, services)
        return context
    }
}
