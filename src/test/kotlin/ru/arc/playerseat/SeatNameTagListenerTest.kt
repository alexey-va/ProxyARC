package ru.arc.playerseat

import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.event.player.ServerPostConnectEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.messages.ChannelMessageSource
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier
import com.velocitypowered.api.proxy.server.RegisteredServer
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.neznamy.tab.api.TabAPI
import me.neznamy.tab.api.TabPlayer
import me.neznamy.tab.api.nametag.NameTagManager
import ru.arc.core.TestTaskScheduler
import java.nio.ByteBuffer
import java.util.Optional
import java.util.UUID

class SeatNameTagListenerTest : StringSpec({
    "only the named carrier is hidden from the sending rider, and dismount or replacement restores it" {
        Fixture().use { f ->
            f.send(f.carrier, f.observer)
            f.send(f.rider, f.carrier)
            f.send(f.rider, f.carrier)
            f.clock.tick(40)
            verify(exactly = 1) { f.tags.hideNameTag(f.carrier.tab, f.rider.tab) }
            verify(exactly = 0) { f.tags.hideNameTag(f.carrier.tab, f.observer.tab) }
            verify(exactly = 0) { f.tags.hideNameTag(any()) }
            f.send(f.rider, f.observer)
            verify(exactly = 1) { f.tags.showNameTag(f.carrier.tab, f.rider.tab) }
            f.send(f.rider, null)
            verify(exactly = 1) { f.tags.showNameTag(f.observer.tab, f.rider.tab) }
            verify(exactly = 0) { f.tags.showNameTag(f.observer.tab, f.carrier.tab) }
            f.listener.close()
            verify(exactly = 1) { f.tags.showNameTag(f.observer.tab, f.carrier.tab) }
            f.clock.timerCount() shouldBe 0
        }
    }

    "TAB loading and reload replay current rides without clearing another API user's hide" {
        Fixture().use { f ->
            every { f.carrier.tab.isLoaded } returns false
            f.send(f.rider, f.carrier)
            verify(exactly = 0) { f.tags.hideNameTag(any(), any()) }
            every { f.carrier.tab.isLoaded } returns true
            f.clock.tick(20)
            verify(exactly = 1) { f.tags.hideNameTag(f.carrier.tab, f.rider.tab) }
            val replacement = mockk<NameTagManager>(relaxed = true)
            every { f.api.nameTagManager } returns replacement
            f.clock.tick(20)
            verify(exactly = 1) { replacement.hideNameTag(f.carrier.tab, f.rider.tab) }
            f.send(f.rider, null)
            verify(exactly = 1) { replacement.showNameTag(f.carrier.tab, f.rider.tab) }
            verify(exactly = 0) { f.tags.showNameTag(any(), any()) }
            every { replacement.hasHiddenNameTag(f.observer.tab, f.rider.tab) } returns true
            f.send(f.rider, f.observer)
            f.send(f.rider, null)
            verify(exactly = 0) { replacement.showNameTag(f.observer.tab, f.rider.tab) }
        }
    }

    "consumes the seat channel and ignores invalid payloads, clients, other backends and retired sessions" {
        Fixture().use { f ->
            val mount = f.carrier.payload()
            f.event(f.rider.player, f.rider.player, mount).result.isAllowed shouldBe false
            f.event(f.rider.connection, f.observer.player, mount)
            f.event(f.rider.connection, f.rider.player, ByteArray(15))
            f.event(f.rider.connection, f.rider.player, ByteArray(17))
            f.send(f.rider, f.rider)
            val stale = f.rider.connection
            f.rider.connect(f.backend)
            f.event(stale, f.rider.player, mount)
            f.carrier.connect(mockk())
            f.send(f.rider, f.carrier)
            val different = MinecraftChannelIdentifier.from("other:message")
            f.event(f.rider.connection, f.rider.player, mount, different).result.isAllowed shouldBe true
            f.clock.timerCount() shouldBe 0
            verify(exactly = 0) { f.tags.hideNameTag(any(), any()) }
        }
    }

    "switch and quit retire either participant's old connection without clearing a newer ride" {
        Fixture().use { f ->
            f.send(f.rider, f.carrier)
            val stale = f.rider.connection
            f.rider.connect(f.backend)
            f.send(f.rider, f.observer)
            f.event(stale, f.rider.player, byteArrayOf())
            f.listener.onServerPostConnect(ServerPostConnectEvent(f.rider.player, f.backend))
            verify(exactly = 0) { f.tags.showNameTag(f.observer.tab, f.rider.tab) }
            f.observer.connect(mockk())
            f.listener.onServerPostConnect(ServerPostConnectEvent(f.observer.player, f.backend))
            verify(exactly = 1) { f.tags.showNameTag(f.observer.tab, f.rider.tab) }
            f.send(f.rider, f.carrier)
            val quit = mockk<DisconnectEvent>()
            every { quit.player } returns f.rider.player
            f.listener.onDisconnect(quit)
            verify(exactly = 2) { f.tags.showNameTag(f.carrier.tab, f.rider.tab) }
            f.clock.timerCount() shouldBe 0
        }
    }
})

private class Client(backend: RegisteredServer) {
    val id: UUID = UUID.randomUUID()
    val player = mockk<Player>()
    val tab = mockk<TabPlayer>()
    lateinit var connection: ServerConnection
        private set

    init {
        every { player.uniqueId } returns id
        every { tab.player } returns player
        every { tab.isLoaded } returns true
        connect(backend)
    }

    fun connect(server: RegisteredServer) {
        val next = mockk<ServerConnection>()
        every { next.player } returns player
        every { next.server } returns server
        connection = next
        every { player.currentServer } returns Optional.of(next)
    }

    fun payload(): ByteArray = ByteBuffer.allocate(16).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array()
}

private class Fixture : AutoCloseable {
    val backend = mockk<RegisteredServer>()
    val rider = Client(backend)
    val carrier = Client(backend)
    val observer = Client(backend)
    val tags = mockk<NameTagManager>(relaxed = true)
    val api = mockk<TabAPI>()
    val clock = TestTaskScheduler()
    private val proxy = mockk<ProxyServer>()
    val listener = SeatNameTagListener(proxy, clock) { api }

    init {
        every { api.nameTagManager } returns tags
        listOf(rider, carrier, observer).forEach { client ->
            every { proxy.getPlayer(client.id) } returns Optional.of(client.player)
            every { api.getPlayer(client.id) } returns client.tab
        }
    }

    fun event(source: ChannelMessageSource, viewer: Player, payload: ByteArray,
              channel: MinecraftChannelIdentifier = SEAT_NAME_TAG_CHANNEL): PluginMessageEvent =
        PluginMessageEvent(source, viewer, channel, payload).also(listener::onPluginMessage)

    fun send(viewer: Client, target: Client?) = event(viewer.connection, viewer.player, target?.payload() ?: byteArrayOf())

    override fun close() = listener.close()
}
