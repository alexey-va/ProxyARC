package ru.arc.ai

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import ru.arc.ai.routing.survey.BugSurveySessionStore
import ru.arc.ai.tickets.IssueTicketTitles

class BugSurveyActionHintTest : FreeSpec({
    beforeEach { BugSurveySessionStore.clear() }
    afterEach { BugSurveySessionStore.clear() }

    "turnHint" - {
        "menu text in survey requires ticket update" {
            BugSurveySessionStore.openOrTouch("GrocerMC")
            BugSurveySessionStore.bindTicket("GrocerMC", "RB-00004", "rtp")

            val hint =
                BugSurveyActionHint.turnHint(
                    "GrocerMC",
                    "в меню написано скорен лох",
                    "RB-00004",
                )

            hint.shouldNotBeNull()
            hint shouldContain "updateissueticket"
            hint shouldContain "RB-00004"
            hint shouldContain "sendprivatemessage"
        }

        "a vague follow-up asks privately for details without modifying the current ticket" {
            val hint = BugSurveyActionHint.turnHint("GrocerMC", "есть бага", "RB-00004").shouldNotBeNull()
            hint shouldContain "sendprivatemessage"
            hint shouldNotContain "updateissueticket"
            hint shouldNotContain "createissueticket"
            hint shouldNotContain "completebugsurvey"
        }

        "a new command and world are appended to the bound ticket even without an explicit ticket id" {
            BugSurveySessionStore.openOrTouch("GrocerMC")
            BugSurveySessionStore.bindTicket("GrocerMC", "RB-00004", "rtp")
            val hint = BugSurveyActionHint.turnHint("GrocerMC", "rtp не работает в мире биомов /rtp", null).shouldNotBeNull()
            hint shouldContain "updateissueticket ticketId=RB-00004"
            hint shouldContain "sendprivatemessage"
            hint shouldNotContain "createissueticket"
            hint shouldNotContain "status=closed"
        }

        "a tentative explanation keeps the existing ticket available for an update" {
            val hint = BugSurveyActionHint.turnHint("Koxae", "а поняла, надо было блок в левую руку", "RB-00003").shouldNotBeNull()
            hint shouldContain "updateissueticket"
            hint shouldContain "RB-00003"
            hint shouldContain "sendprivatemessage"
            hint shouldNotContain "createissueticket"
        }

        "a joke ends the survey with a private reply and no ticket update" {
            val hint = BugSurveyActionHint.turnHint("GrocerMC", "го в войс пошутим", "RB-00004").shouldNotBeNull()
            hint shouldContain "completebugsurvey"
            hint shouldContain "sendprivatemessage"
            hint shouldNotContain "updateissueticket"
        }

        "a status question or a negative answer cannot instruct the agent to close the ticket" {
            for (text in listOf("скорен починили rtp?", "нет не починили", "всё ок, но не закрывай тикет")) {
                BugSurveyActionHint.turnHint("GrocerMC", text, "RB-00004").shouldNotBeNull() shouldNotContain "status=closed"
            }
        }

        "resolved message closes ticket with closed title prefix" {
            BugSurveySessionStore.openOrTouch("RuneShard")
            BugSurveySessionStore.bindTicket("RuneShard", "RB-00006", "riptide")

            val hint =
                BugSurveyActionHint.turnHint(
                    "RuneShard",
                    "кароч забей нашёл — adventure mode был",
                    "RB-00006",
                )

            hint.shouldNotBeNull()
            hint shouldContain "status=closed"
            hint shouldContain IssueTicketTitles.CLOSED_PREFIX
        }

        "survey detail on classic is update not complete" {
            BugSurveySessionStore.openOrTouch("Dorfik")
            BugSurveySessionStore.bindTicket("Dorfik", "RB-00003", "stick")

            val hint =
                BugSurveyActionHint.turnHint(
                    "Dorfik",
                    "у меня вчера так же было на classic",
                    "RB-00003",
                )

            hint.shouldNotBeNull()
            hint shouldContain "updateissueticket"
            hint shouldNotContain "completebugsurvey"
        }

        "legacy new report hints create without list" {
            val hint = BugSurveyActionHint.turnHint("NovaPlayer", "vote ключ не приходит", null)
            hint.shouldNotBeNull()
            hint shouldContain "createissueticket"
            hint shouldContain "skip listissuetickets"
        }

        "survey detail without ticket yet uses create not list" {
            BugSurveySessionStore.openOrTouch("EchoBolt")
            val hint =
                BugSurveyActionHint.turnHint(
                    "EchoBolt",
                    "/warp shop крашит клиент на classic",
                    null,
                )
            hint.shouldNotBeNull()
            hint shouldContain "createissueticket"
            hint shouldContain "do not listissuetickets"
        }
    }
})
