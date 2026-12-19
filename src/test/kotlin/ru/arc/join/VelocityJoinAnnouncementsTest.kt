package ru.arc.join

import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import net.kyori.adventure.text.Component
import ru.arc.config.EmptyConfig
import ru.arc.events.ArcEventsChatIsolation
import ru.arc.ignore.ProxyIgnores
import ru.arc.velocity.Velocity
import java.util.Optional
import java.util.UUID

class VelocityJoinAnnouncementsTest : FreeSpec({
    "ignore and event isolation filter join and leave announcements without hiding system messages" {
        val senderId = UUID.randomUUID()
        val ignoresSender = mockk<Player>(relaxed = true)
        val isolated = mockk<Player>(relaxed = true)
        val observer = mockk<Player>(relaxed = true)
        val players = listOf(ignoresSender, isolated, observer)
        players.forEach { player -> every { player.currentServer } returns Optional.empty() }
        val server = mockk<ProxyServer> { every { allPlayers } returns players }
        val sink = VelocityJoinAnnouncementSink(server, JoinAnnouncementConfig(EmptyConfig), mockk())
        val isolation = mockk<ArcEventsChatIsolation> {
            every { recipients(any()) } answers { firstArg<Iterable<Player>>().filterNot { it === isolated } }
        }
        val system = Component.text("maintenance")
        val previous = Velocity.eventsChatIsolation
        mockkObject(ProxyIgnores)
        try {
            Velocity.eventsChatIsolation = isolation
            every { ProxyIgnores.ignores(any(), senderId) } answers { firstArg<Player>() === ignoresSender }
            JoinAnnouncementKind.entries.forEach { kind ->
                sink.publish(senderId, PublishedAnnouncement("Alex", kind, null, publishExternally = false))
            }
            verify(exactly = 0) { ignoresSender.sendMessage(any<Component>()) }
            verify(exactly = 3) { observer.sendMessage(any<Component>()) }
            Velocity.sendMessageToPlayers(players, senderId) { Component.text("chat") } shouldBe 1
            Velocity.sendMessageToPlayers(players, system) shouldBe 2
            verify(exactly = 1) { ignoresSender.sendMessage(system) }
            verify(exactly = 0) { isolated.sendMessage(any<Component>()) }
        } finally {
            Velocity.eventsChatIsolation = previous
            unmockkObject(ProxyIgnores)
        }
    }

    "regular players publish join and leave announcements only to Minecraft" {
        listOf(JoinAnnouncementKind.FIRST_TIME, JoinAnnouncementKind.JOIN, JoinAnnouncementKind.LEAVE)
            .forEach { kind ->
                PublishedAnnouncement("Alex", kind, null, publishExternally = false).destinations() shouldContainExactly
                    listOf(JoinAnnouncementDestination.MINECRAFT)
            }
    }

    "players with external permission also publish to Discord and Telegram" {
        PublishedAnnouncement("Alex", JoinAnnouncementKind.JOIN, null, publishExternally = true).destinations() shouldContainExactly
            listOf(
                JoinAnnouncementDestination.DISCORD,
                JoinAnnouncementDestination.TELEGRAM,
                JoinAnnouncementDestination.MINECRAFT,
            )
    }
})
