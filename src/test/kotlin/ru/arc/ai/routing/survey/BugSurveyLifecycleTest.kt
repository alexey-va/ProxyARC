package ru.arc.ai.routing.survey

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import ru.arc.ai.AssistantRunMode

class BugSurveyLifecycleTest : FreeSpec({
    "private message keeps an unfinished survey active" {
        BugSurveyLifecycle.shouldOpenAfterPrivateMessage(surveyCompleted = false) shouldBe true
    }

    "private message cannot reopen a survey completed earlier in the tool chain" {
        BugSurveyLifecycle.shouldOpenAfterPrivateMessage(surveyCompleted = true) shouldBe false
    }

    "late resolution PM cannot reopen an already closed survey" {
        BugSurveyLifecycle.shouldOpenAfterPrivateMessage(
            surveyCompleted = false,
            isResolutionWithoutOpenTicket = true,
        ) shouldBe false
    }

    "explicit resolution without model tools uses deterministic close" {
        BugSurveyLifecycle.shouldResolveWithoutTools(
            mode = AssistantRunMode.BUG_SURVEY,
            hadToolCalls = false,
            message = "уже заработало после перезахода, проблему решил",
        ) shouldBe true
    }

    "asking about a fix, reporting it failed or declining closure cannot close the ticket automatically" {
        val messages =
            listOf(
                "скорен починили rtp?",
                "нет не починили",
                "пока не заработало",
                "не закрывай тикет",
                "всё ок, но не закрывай тикет",
                "можно закрыть тикет?",
                "don't close ticket",
                "я не просил закрыть тикет",
                "не надо пока закрывать тикет, всё ок",
                "я не уверен, что починилось",
            )
        for (text in messages) {
            withClue(text) {
                BugSurveyLifecycle.shouldResolveWithoutTools(AssistantRunMode.BUG_SURVEY, false, text) shouldBe false
            }
        }
        BugSurveyLifecycle.shouldResolveWithoutTools(AssistantRunMode.BUG_SURVEY, false, "закрой тикет") shouldBe true
        BugSurveyLifecycle.shouldResolveWithoutTools(AssistantRunMode.BUG_SURVEY, false, "ложная тревога, не баг") shouldBe true
    }

    "deterministic close does not override a successful tool chain" {
        BugSurveyLifecycle.shouldResolveWithoutTools(
            mode = AssistantRunMode.BUG_SURVEY,
            hadToolCalls = true,
            message = "проблему решил",
        ) shouldBe false
    }
})
