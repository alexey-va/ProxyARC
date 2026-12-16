package ru.arc.pillory

import com.velocitypowered.api.event.Continuation
import com.velocitypowered.api.event.EventTask
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.player.ServerConnectedEvent
import com.velocitypowered.api.event.player.ServerPreConnectEvent
import com.velocitypowered.api.event.player.ServerPreConnectEvent.ServerResult
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.server.RegisteredServer
import com.velocitypowered.api.proxy.server.ServerInfo
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import java.net.InetSocketAddress
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture

class PilloryTransferGuardTest : FreeSpec({
    fun backend(name: String) = mockk<RegisteredServer> {
        every { serverInfo } returns ServerInfo(name, InetSocketAddress("127.0.0.1", 25565))
    }

    val spawn = backend("Spawn")
    val survival = backend("survival")
    val parkour = backend("parkour")
    val proxy = mockk<ProxyServer> { every { getServer("spawn") } returns Optional.of(spawn) }
    val id = UUID.randomUUID()
    fun online() = mockk<Player>(relaxed = true) {
        every { uniqueId } returns id
        every { isActive } returns true
        every { currentServer } returns Optional.empty()
    }

    "Velocity waits for the exact player before denying departure from Spawn" {
        val answer = CompletableFuture<Boolean?>()
        val guard = PilloryTransferGuard(proxy) { requested ->
            requested shouldBe id
            answer
        }
        val player = online()
        val event = ServerPreConnectEvent(player, parkour, spawn)
        val resumed = guard.onPreConnect(event).start()
        resumed.isDone shouldBe false
        event.result.isAllowed shouldBe true
        answer.complete(true)
        resumed.isDone shouldBe true
        event.result.isAllowed shouldBe false
        verify(exactly = 1) { player.sendMessage(Component.text("Сначала отбудь наказание на спавне.", NamedTextColor.GOLD)) }
    }

    "a login fallback cannot loop but a failed transfer from a live backend can retry" {
        val guard = PilloryTransferGuard(proxy) { CompletableFuture.completedFuture(true) }
        val player = online()
        fun route(previous: RegisteredServer?): RegisteredServer? {
            val event = ServerPreConnectEvent(player, survival, previous)
            guard.onPreConnect(event).start().isDone shouldBe true
            return event.result.server.orElse(null)
        }
        route(null) shouldBe spawn
        route(null) shouldBe null
        guard.onDisconnect(DisconnectEvent(player, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
        route(null) shouldBe spawn
        guard.onConnected(ServerConnectedEvent(player, spawn, null))
        // A failed transfer can leave the player on Parkour without firing either cleanup event.
        repeat(2) { route(parkour) shouldBe spawn }
    }

    "a pre-existing denial or an effective destination of Spawn never starts a lookup" {
        val guard = PilloryTransferGuard(proxy) { error("unexpected Redis request") }
        val event = ServerPreConnectEvent(online(), survival, null)
        event.result = ServerResult.denied()
        guard.onPreConnect(event) shouldBe null
        event.result.isAllowed shouldBe false
        event.result = ServerResult.allowed(spawn)
        guard.onPreConnect(event) shouldBe null
        event.result.server.get() shouldBe spawn
        guard.onPreConnect(ServerPreConnectEvent(online(), spawn, null)) shouldBe null
    }

    "free players, unavailable checks and closed connections keep their existing route" {
        for (status in listOf(false, null, true)) {
            val player = online()
            val answer = CompletableFuture<Boolean?>()
            val guard = PilloryTransferGuard(proxy) { answer }
            val event = ServerPreConnectEvent(player, survival, spawn)
            val initial = event.result
            val resumed = guard.onPreConnect(event).start()
            if (status == true) every { player.isActive } returns false
            answer.complete(status)
            resumed.isDone shouldBe true
            event.result shouldBe initial
        }
    }
})

private fun EventTask?.start(): CompletableFuture<Unit> {
    val done = CompletableFuture<Unit>()
    checkNotNull(this).execute(object : Continuation {
        override fun resume() { done.complete(Unit) }
        override fun resumeWithException(exception: Throwable) { done.completeExceptionally(exception) }
    })
    return done
}
