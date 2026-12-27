package ru.arc.metrics

import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.DisconnectEvent.LoginStatus
import com.velocitypowered.api.event.connection.PostLoginEvent
import com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent
import com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent.Status
import com.velocitypowered.api.event.player.ServerResourcePackSendEvent
import com.velocitypowered.api.network.ProtocolVersion
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.player.ResourcePackInfo
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import ru.arc.telemetry.PlayerTelemetryEvent
import ru.arc.telemetry.PlayerTelemetryStore
import java.net.InetSocketAddress
import java.util.Optional
import java.util.UUID

class ProxyPlayerTelemetryListenerTest :
    FreeSpec({
        "a login and its end share a compact visit and bounded entry metadata" {
            val capture = Capture()
            val player = connection(host = "HmC.RUS-Crafting.ru.")
            capture.listener.onLogin(PostLoginEvent(player))
            capture.listener.attach(player, resumed = true)
            capture.listener.onDisconnect(DisconnectEvent(player, LoginStatus.SUCCESSFUL_LOGIN))
            capture.listener.close("shutdown")

            capture.events.map { it.event } shouldBe listOf("connection.login", "connection.end")
            val (login, end) = capture.events
            login.schemaVersion shouldBe 2
            login.source shouldBe "proxy"
            login.playerId shouldBe player.uniqueId.toString()
            login.playerName shouldBe "TestPlayer"
            login.attributes shouldBe mapOf("censoredStart" to "false", "entryRoute" to "hmc", "clientProtocol" to "767")
            end.sessionId shouldBe login.sessionId.shouldNotBeNull()
            (end.attributes.getValue("durationMs").toLong() >= 0L) shouldBe true
            end.attributes - "durationMs" shouldBe mapOf(
                "reason" to "connection_closed", "loginStatus" to "SUCCESSFUL_LOGIN", "censored" to "false",
                "entryRoute" to "hmc", "clientProtocol" to "767",
            )
        }

        "a conflicting attempt has its own QA and route without stealing an active visit or pack" {
            val capture = Capture()
            val active = connection(host = "mc.rus-crafting.ru")
            val conflict = connection(active.uniqueId, "GrOcErMC", "hotmc.rus-crafting.ru", ProtocolVersion.MINECRAFT_1_20)
            val pack = UUID.randomUUID()
            capture.listener.onLogin(PostLoginEvent(active))
            capture.send(active, pack)
            capture.listener.onDisconnect(DisconnectEvent(conflict, LoginStatus.CONFLICTING_LOGIN))
            val rejected = capture.events.last()
            rejected.event shouldBe "connection.end"
            rejected.sessionId shouldBe null
            rejected.playerName shouldBe null
            rejected.qa shouldBe true
            rejected.attributes shouldBe mapOf(
                "reason" to "connection_closed", "loginStatus" to "CONFLICTING_LOGIN", "censored" to "false",
                "entryRoute" to "hotmc", "clientProtocol" to "763",
            )

            capture.status(active, pack, Status.SUCCESSFUL)
            val success = capture.events.last()
            success.attributes["timingBasis"] shouldBe "backend_send"
            success.attributes["entryRoute"] shouldBe null
            success.attributes["clientProtocol"] shouldBe null
            capture.listener.onDisconnect(DisconnectEvent(active, LoginStatus.SUCCESSFUL_LOGIN))
            val end = capture.events.last()
            end.qa shouldBe false
            end.sessionId shouldBe capture.events.first().sessionId.shouldNotBeNull()
            end.attributes["durationMs"].shouldNotBeNull()
        }

        "a late disconnect and pack callbacks cannot overwrite a replacement using the same UUID" {
            val capture = Capture()
            val previous = connection(host = "mc1.rus-crafting.ru")
            val replacement = connection(previous.uniqueId, host = "play.rus-crafting.ru")
            val pack = UUID.randomUUID()
            capture.listener.onLogin(PostLoginEvent(previous))
            val original = capture.events.last().sessionId.shouldNotBeNull()
            capture.send(previous, pack)
            capture.listener.onLogin(PostLoginEvent(replacement))
            val current = capture.events.last().sessionId.shouldNotBeNull()
            current shouldNotBe original
            capture.status(replacement, pack, Status.ACCEPTED)
            capture.events.last().attributes["timingBasis"] shouldBe "accepted"
            capture.listener.onDisconnect(DisconnectEvent(previous, LoginStatus.CONFLICTING_LOGIN))
            capture.events.last().sessionId shouldBe original
            capture.events.last().attributes["entryRoute"] shouldBe "mc1"
            capture.send(previous, pack)
            capture.status(previous, pack, Status.ACCEPTED)
            capture.events.last().sessionId shouldBe null
            capture.events.last().attributes["elapsedMs"] shouldBe null
            capture.status(replacement, pack, Status.SUCCESSFUL)
            capture.events.last().attributes["timingBasis"] shouldBe "accepted"
            capture.events.last().sessionId shouldBe current
            capture.listener.onDisconnect(DisconnectEvent(replacement, LoginStatus.SUCCESSFUL_LOGIN))
            capture.events.last().sessionId shouldBe current
            capture.events.last().attributes["entryRoute"] shouldBe "play"
            capture.listener.close("shutdown")
            capture.events.count { it.event == "connection.end" } shouldBe 2
        }

        "only exact public names survive classification, including separate HotMC listings" {
            val capture = Capture()
            val routes = listOf("mc", "mc1", "play", "mcr", "mm", "gm", "hmc", "hotmc", "inside", "first", "launcher-mc", "launcher-gtnh")
            val cases = routes.associateBy { "$it.rus-crafting.ru" } + mapOf(
                "rus-crafting.ru." to "root", "MC.Rus-Crafting.Ru." to "mc", "mc.rus-crafting.ru.." to "other",
                "mc.rus-crafting.ru.attacker.invalid" to "other", "mc.attacker.invalid" to "other",
                "private.mc.rus-crafting.ru" to "other", "private.rus-crafting.ru" to "other",
                "192.0.2.2" to "other", "::1" to "other", "mc.rus-crafting.ru\u0000untrusted" to "other",
                "" to "unknown", null to "unknown",
            )
            for ((host, route) in cases) {
                val player = connection(name = "invalid untrusted name", host = host)
                capture.listener.onDisconnect(DisconnectEvent(player, LoginStatus.CANCELLED_BY_USER_BEFORE_COMPLETE))
                val event = capture.events.last()
                event.playerName shouldBe null
                event.sessionId shouldBe null
                event.attributes shouldBe mapOf(
                    "reason" to "connection_closed", "loginStatus" to "CANCELLED_BY_USER_BEFORE_COMPLETE",
                    "censored" to "false", "entryRoute" to route, "clientProtocol" to "767",
                )
            }
        }

        "reload censors the resumed visit once and ignores expired players and late callbacks" {
            val capture = Capture()
            val player = connection(name = "GrocerMC", host = null)
            val expired = connection()
            every { expired.isActive } returns false
            capture.listener.attach(expired, resumed = true)
            capture.listener.onLogin(PostLoginEvent(expired))
            capture.listener.attach(player, resumed = true)
            val pack = UUID.randomUUID()
            capture.send(player, pack)
            capture.listener.close("reload")
            capture.listener.close("shutdown")
            capture.listener.attach(player, resumed = false)
            capture.listener.onDisconnect(DisconnectEvent(player, LoginStatus.SUCCESSFUL_LOGIN))
            capture.send(player, pack)
            capture.status(player, pack, Status.ACCEPTED)

            capture.events.map { it.event } shouldBe listOf("connection.resume", "resource_pack.sent", "connection.end")
            capture.events.first().attributes shouldBe mapOf("censoredStart" to "true")
            val end = capture.events.last()
            end.qa shouldBe true
            end.sessionId shouldBe capture.events.first().sessionId.shouldNotBeNull()
            end.attributes - "durationMs" shouldBe mapOf(
                "reason" to "reload", "censored" to "true", "entryRoute" to "unknown", "clientProtocol" to "767",
            )
        }
    })

private fun connection(
    id: UUID = UUID.randomUUID(),
    name: String = "TestPlayer",
    host: String? = "mc.rus-crafting.ru",
    version: ProtocolVersion = ProtocolVersion.MINECRAFT_1_21,
): Player = mockk {
    every { uniqueId } returns id
    every { username } returns name
    every { isActive } returns true
    every { virtualHost } returns Optional.ofNullable(host?.let { InetSocketAddress.createUnresolved(it, 25565) })
    every { protocolVersion } returns version
}

private class Capture {
    val events = mutableListOf<PlayerTelemetryEvent>()
    private val store = mockk<PlayerTelemetryStore> {
        every { offer(capture(events)) } returns true
    }
    val listener = ProxyPlayerTelemetryListener(store, setOf("grocermc"))

    fun send(owner: Player, pack: UUID) {
        val info = mockk<ResourcePackInfo> {
            every { id } returns pack
            every { hash } returns null
        }
        val server = mockk<ServerConnection> { every { player } returns owner }
        listener.onPackSent(ServerResourcePackSendEvent(info, server))
    }

    fun status(owner: Player, pack: UUID, status: Status) =
        listener.onPackStatus(PlayerResourcePackStatusEvent(owner, pack, status, null))
}
