package ru.arc.discord

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.dv8tion.jda.api.entities.MessageEmbed
import ru.arc.config.Config

class DiscordPlayerListUpdateTest : FreeSpec({
    "public network status" - {
        "shows one name per line in alphabetical order across all servers, including players in transit" {
            val feed = playerListFeed(title = "Игроки на сервере (%amount%/%max%)")
            val snapshot = DiscordNetworkSnapshot(
                listOf(
                    DiscordOnlinePlayer("Zed", "spawn"),
                    DiscordOnlinePlayer("_Alex_", "survival"),
                    DiscordOnlinePlayer("bob", null),
                    DiscordOnlinePlayer("Zed", "parkour"),
                ),
                setOf("spawn", "survival", "parkour"),
            )
            val embed = feed.buildPlayerListEmbed(snapshot)

            embed.author?.name shouldBe "Игроки в сети (3/100)"
            embed.description shouldBe "\\_Alex\\_\nbob\nZed"
            embed.fields shouldBe emptyList()
            embed.footer shouldBe null
            embed.isSendable shouldBe true
            val moved = snapshot.copy(players = snapshot.players.reversed().distinctBy { it.name })
            DiscordFeedService.networkSignature(moved) shouldBe DiscordFeedService.networkSignature(snapshot)
            feed.buildPlayerListEmbed(moved).description shouldBe embed.description
        }

        "shows the current empty state for both new and existing installations" {
            val snapshot = DiscordNetworkSnapshot(emptyList(), setOf("spawn"))
            for (legacyEmpty in listOf(null, "Сейчас на серверах никого нет.")) {
                val embed = playerListFeed(empty = legacyEmpty).buildPlayerListEmbed(snapshot)
                embed.author?.name shouldBe "Игроки в сети (0/100)"
                embed.description shouldBe "Сейчас никто не играет."
                embed.fields shouldBe emptyList()
            }
        }

        "keeps custom titles, capacity and empty text" {
            val feed = playerListFeed("Игроки на сервере %amount% из %max%", "Пока пусто.", 250)
            val embed = feed.buildPlayerListEmbed(DiscordNetworkSnapshot(emptyList(), emptySet()))
            embed.author?.name shouldBe "Игроки на сервере 0 из 250"
            embed.description shouldBe "Пока пусто."
        }

        "all 100 full-length names fit and larger lists stop at a complete escaped name" {
            val feed = playerListFeed()
            for (size in listOf(100, 250)) {
                val names = List(size) { "_____________" + it.toString().padStart(3, '0') }
                val snapshot = DiscordNetworkSnapshot(names.map { DiscordOnlinePlayer(it, "spawn") }, setOf("spawn"))
                val embed = feed.buildPlayerListEmbed(snapshot)
                val description = requireNotNull(embed.description)
                val shown = description.lines()

                embed.author?.name shouldBe "Игроки в сети ($size/100)"
                embed.fields shouldBe emptyList()
                embed.isSendable shouldBe true
                (description.length <= MessageEmbed.DESCRIPTION_MAX_LENGTH) shouldBe true
                shown shouldBe names.take(shown.size).map { it.replace("_", "\\_") }
                if (size == 100) {
                    shown.size shouldBe size
                    embed.footer shouldBe null
                } else {
                    (shown.size in 100 until size) shouldBe true
                    embed.footer?.text shouldBe "Показано ${shown.size} из $size."
                }
            }
        }
    }

    "playerListSignature" - {
        "should ignore player order" {
            DiscordBot.playerListSignature(listOf("b", "a", "c")) shouldBe "a\nb\nc"
        }

        "should change when roster changes" {
            val before = DiscordBot.playerListSignature(listOf("a", "b"))
            val after = DiscordBot.playerListSignature(listOf("a", "b", "c"))
            before shouldBe "a\nb"
            (before != after) shouldBe true
        }
    }

    "keeps the sixty-second roster refresh when presence is disabled or slower" {
        DiscordBot.needsPlayerListFallback(null, 60) shouldBe true
        DiscordBot.needsPlayerListFallback(61, 60) shouldBe true
        DiscordBot.needsPlayerListFallback(60, 60) shouldBe false
        DiscordBot.needsPlayerListFallback(30, 60) shouldBe false
    }

    "shouldUpdatePlayerList" - {
        val heartbeatMs = 10 * 60 * 1000L

        "should publish when roster changed" {
            DiscordBot.shouldUpdatePlayerList("a\nb", "a", 0, 1_000, heartbeatMs) shouldBe true
        }

        "should skip when unchanged and heartbeat not due" {
            DiscordBot.shouldUpdatePlayerList("a\nb", "a\nb", 1_000, 60_000, heartbeatMs) shouldBe false
        }

        "should publish heartbeat when unchanged but interval elapsed" {
            DiscordBot.shouldUpdatePlayerList("a\nb", "a\nb", 0, heartbeatMs + 1, heartbeatMs) shouldBe true
        }

        "should publish on first sync" {
            DiscordBot.shouldUpdatePlayerList("a", null, 0, 1, heartbeatMs) shouldBe true
        }
    }

    "status updates are single-flight" - {
        "should retain only the latest snapshot while Discord edit is pending" {
            val gate = DiscordStatusPublishGate<String>()

            gate.offer("spawn") shouldBe "spawn"
            gate.offer("survival") shouldBe null
            gate.offer("parkour") shouldBe null

            gate.complete() shouldBe "parkour"
            gate.offer("end") shouldBe null
            gate.complete() shouldBe "end"
            gate.complete() shouldBe null
            gate.offer("parkour") shouldBe "parkour"
        }

        "should release the slot when there is no pending snapshot" {
            val gate = DiscordStatusPublishGate<String>()

            gate.offer("spawn") shouldBe "spawn"
            gate.complete() shouldBe null
            gate.offer("survival") shouldBe "survival"
        }

        "should discard stale pending state after a failed request" {
            val gate = DiscordStatusPublishGate<String>()

            gate.offer("spawn") shouldBe "spawn"
            gate.offer("survival") shouldBe null
            gate.abandon()

            gate.offer("parkour") shouldBe "parkour"
        }
    }
})

private fun playerListFeed(title: String? = null, empty: String? = null, maxPlayers: Int? = null): DiscordFeedService {
    val config = mockk<Config> {
        every { stringOrNull("player-list.title") } returns title
        every { stringOrNull("player-list.empty") } returns empty
        every { intOrNull("player-list.max-players") } returns maxPlayers
    }
    return DiscordFeedService(DiscordSession(), config, config, mockk())
}
