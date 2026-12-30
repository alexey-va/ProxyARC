package ru.arc.ambient

import com.velocitypowered.api.event.ResultedEvent.GenericResult
import com.velocitypowered.api.event.proxy.ProxyPingEvent
import com.velocitypowered.api.proxy.server.ServerPing
import com.velocitypowered.api.proxy.server.ServerPing.SamplePlayer
import com.velocitypowered.api.util.Favicon
import com.velocitypowered.api.util.ModInfo
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import net.kyori.adventure.text.Component
import java.awt.image.BufferedImage
import java.util.UUID

class AmbientPingTest : FreeSpec({
    val cast = List(6) { AmbientBot("Ambient${it + 1}", "Крестьянин", emptyList()) }
    val listener = AmbientPing { cast }

    "the tab total and ping count agree near capacity without hiding real players" {
        for ((connected, expected) in listOf(0 to 6, 3 to 9, 98 to 100, 100 to 100, 101 to 101)) {
            val event = pingEvent(ping(connected, 100).build())
            listener.onPing(event)
            displayOnline(connected, 100, cast.size) shouldBe expected
            event.ping.players.orElseThrow().online shouldBe expected
        }
    }

    "adds six plain fictional nicknames once after the existing sample and preserves the ping fields" {
        val visible = SamplePlayer("VisiblePlayer", UUID.randomUUID())
        val original = ping(3, 100).samplePlayers(visible)
            .favicon(Favicon.create(BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB)))
            .modType("FML").mods(ModInfo.Mod("test", "1")).build()
        val event = pingEvent(original)

        listener.onPing(event)
        listener.onPing(event)

        val players = event.ping.players.orElseThrow()
        players.online shouldBe 9
        players.max shouldBe 100
        players.sample shouldBe listOf(visible) + cast.map { SamplePlayer(it.name, it.id) }
        event.ping.version shouldBe original.version
        event.ping.descriptionComponent shouldBe original.descriptionComponent
        event.ping.favicon shouldBe original.favicon
        event.ping.modinfo shouldBe original.modinfo
        original.players.orElseThrow().sample shouldBe listOf(visible)
    }

    "only exposes fictional names when the original sample was empty" {
        val event = pingEvent(ping(0, 100).build())
        listener.onPing(event)

        val players = event.ping.players.orElseThrow()
        players.online shouldBe 6
        players.sample.map { it.name } shouldBe cast.map { it.name }
    }

    "deduplicates cast members and existing sample identities before applying available capacity" {
        val originalSample = listOf(
            SamplePlayer(cast[0].name.lowercase(), UUID.randomUUID()),
            SamplePlayer("ExistingAlias", cast[1].id),
        )
        val event = pingEvent(ping(98, 100).samplePlayers(*originalSample.toTypedArray()).build())
        AmbientPing { cast.take(3) + cast.drop(2) }.onPing(event)

        val players = event.ping.players.orElseThrow()
        players.online shouldBe 100
        players.sample shouldBe originalSample + cast.subList(2, 4).map { SamplePlayer(it.name, it.id) }
    }

    "treats a non-positive maximum as unspecified and keeps the counter in integer range" {
        val event = pingEvent(ping(Int.MAX_VALUE - 1, 0).build())
        listener.onPing(event)

        val players = event.ping.players.orElseThrow()
        players.online shouldBe Int.MAX_VALUE
        players.max shouldBe 0
        players.sample.size shouldBe 1
    }

    "preserves denied, hidden, full, oversubscribed and no-cast responses" {
        val events = listOf(
            pingEvent(ping(3, 10).build()).apply { result = GenericResult.denied() },
            pingEvent(ping(3, 10).nullPlayers().build()),
            pingEvent(ping(-1, 10).build()),
            pingEvent(ping(10, 10).build()),
            pingEvent(ping(11, 10).build()),
        )
        for (event in events) {
            val original = event.ping
            val result = event.result
            listener.onPing(event)
            (event.ping === original) shouldBe true
            (event.result === result) shouldBe true
        }

        val original = ping(3, 10).build()
        val event = pingEvent(original)
        AmbientPing { emptyList() }.onPing(event)
        (event.ping === original) shouldBe true
    }
})

private fun ping(online: Int, max: Int): ServerPing.Builder = ServerPing.builder()
    .version(ServerPing.Version(767, "Test"))
    .description(Component.text("Test server"))
    .onlinePlayers(online)
    .maximumPlayers(max)

private fun pingEvent(ping: ServerPing) = ProxyPingEvent(mockk(), ping)
