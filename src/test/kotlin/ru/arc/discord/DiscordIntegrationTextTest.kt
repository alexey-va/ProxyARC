package ru.arc.discord

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe

class DiscordIntegrationTextTest : FreeSpec({
    "untrusted Discord text cannot inject markdown or control characters" {
        DiscordTextSafety.markdown("**name**\n@everyone", 40) shouldBe "\\*\\*name\\*\\* @everyone"
    }

    "server transfers change player lookups but keep the public roster stable" {
        val spawn = DiscordNetworkSnapshot(listOf(DiscordOnlinePlayer("GrocerMC", "spawn")), setOf("spawn"))
        val survival = DiscordNetworkSnapshot(listOf(DiscordOnlinePlayer("GrocerMC", "survival")), setOf("survival"))

        spawn.serverFor("GrocerMC") shouldBe "spawn"
        survival.serverFor("GrocerMC") shouldBe "survival"
        DiscordFeedService.networkSignature(spawn) shouldBe DiscordFeedService.networkSignature(survival)
    }

    "join embed omits an unfinished website URL" {
        DiscordFeedService.joinAuthorUrl("") shouldBe null
        DiscordFeedService.joinAuthorUrl("   ") shouldBe null
        DiscordFeedService.joinAuthorUrl("https://example.com") shouldBe "https://example.com"
    }
})
