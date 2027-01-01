package ru.arc.rtp

import com.velocitypowered.api.command.SimpleCommand
import com.velocitypowered.api.proxy.ConnectionRequestBuilder
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.server.RegisteredServer
import com.velocitypowered.api.proxy.server.ServerInfo
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import ru.arc.Utils
import ru.arc.config.Config
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture

class RtpCommandTest : FreeSpec({
    "English completion exposes biomes and Russian usage links only to available worlds" {
        val fixture = CommandFixture("vanilla", "survival", "mining")
        val command = fixture.command
        command.suggest(fixture.input()) shouldBe listOf("vanilla", "biomes", "mining")
        command.suggestAsync(fixture.input("Bi")).join() shouldBe listOf("biomes")
        command.suggest(fixture.input("su")) shouldBe emptyList()
        command.suggest(fixture.input("biomes", "")) shouldBe emptyList()

        command.execute(fixture.input("biomes", "extra"))
        command.execute(fixture.input("unknown"))

        fixture.messages.map { Utils.plain(it).lines().drop(1) } shouldBe
            List(2) { listOf("  /ртп ванила", "  /ртп биомы", "  /ртп добыча") }
        fixture.messages.forEach { message ->
            message.commands() shouldBe listOf("/ртп ванила", "/ртп биомы", "/ртп добыча")
        }
        verify(exactly = 0) { fixture.proxy.getServer(any()) }
    }

    "paused biome world rejects both spellings before transfer and offers the allowed alternatives" {
        val fixture = CommandFixture("vanilla", "mining")
        fixture.command.suggest(fixture.input("")) shouldBe listOf("vanilla", "mining")
        for (alias in listOf("biomes", "SURVIVAL")) {
            fixture.command.execute(fixture.input(alias))
            val message = fixture.messages.removeFirst()
            Utils.plain(message) shouldBe " Мир биомов временно недоступен.\n  /ртп ванила\n  /ртп добыча"
            message.commands() shouldBe listOf("/ртп ванила", "/ртп добыча")
        }
        fixture.manager.pendingCount() shouldBe 0
        verify(exactly = 0) { fixture.proxy.getServer(any()) }
        verify(exactly = 0) { fixture.player.createConnectionRequest(any()) }
    }

    "the alias and legacy spelling send the same selector while bare RTP stays in the current world" {
        val fixture = CommandFixture("vanilla", "survival", "mining")
        val connection = mockk<ServerConnection>()
        val received = mutableListOf<NetworkRtpRequest>()
        every { fixture.player.currentServer } returns Optional.of(connection)
        every { connection.serverInfo } returns ServerInfo("survival", InetSocketAddress("127.0.0.1", 25565))
        every { connection.sendPluginMessage(RtpRequestManager.CHANNEL, any<ByteArray>()) } answers {
            received += NetworkRtpRequest.decode(secondArg())
            true
        }

        fixture.command.execute(fixture.input("BiOmEs"))
        fixture.command.execute(fixture.input("survival"))
        fixture.command.execute(fixture.input("vanilla"))
        fixture.command.execute(fixture.input())

        received.map { it.worldName } shouldBe listOf("survival", "survival", "vanilla", NetworkRtpRequest.CURRENT_WORLD)
        received.all { it.targetServer == "survival" && it.mode == NetworkRtpMode.REGULAR } shouldBe true
    }

    "explicit biomes overrides the cross-server default only for that request" {
        for ((alias, destination) in listOf("biomes" to "survival", null to "vanilla")) {
            val fixture = CommandFixture("vanilla", "survival", "mining")
            val transfer = mockk<ConnectionRequestBuilder>()
            every { fixture.player.currentServer } returns Optional.empty()
            every { fixture.player.createConnectionRequest(fixture.target) } returns transfer
            every { transfer.connect() } returns CompletableFuture()

            fixture.command.execute(if (alias == null) fixture.input() else fixture.input(alias))

            val pending = fixture.manager.pendingRequest(fixture.player.uniqueId)
            pending?.worldName shouldBe destination
            pending?.mode shouldBe NetworkRtpMode.REGULAR_AFTER_TRANSFER
        }
    }

    "a refused transfer clears the request without exposing the internal selector" {
        val fixture = CommandFixture("survival")
        val transfer = mockk<ConnectionRequestBuilder>()
        val result = mockk<ConnectionRequestBuilder.Result>()
        every { fixture.player.currentServer } returns Optional.empty()
        every { fixture.player.createConnectionRequest(fixture.target) } returns transfer
        every { transfer.connect() } returns CompletableFuture.completedFuture(result)
        every { result.isSuccessful } returns false
        every { result.status } returns ConnectionRequestBuilder.Status.CONNECTION_CANCELLED

        fixture.command.execute(fixture.input("biomes"))

        fixture.manager.pendingCount() shouldBe 0
        Utils.plain(fixture.messages.single()) shouldBe " Не удалось запустить RTP: переход отклонён"
    }
})

private class CommandFixture(vararg worlds: String) {
    val player = mockk<Player>()
    val proxy = mockk<ProxyServer>()
    val target = mockk<RegisteredServer>()
    val messages = mutableListOf<Component>()
    val manager: RtpRequestManager
    val command: RtpCommand

    init {
        val raw = Config(Files.createTempDirectory("proxy-rtp-command-"), "rtp.yml")
        raw.setStringList("allowed-worlds", worlds.toList())
        raw.setString("default-world", "vanilla")
        val config = ProxyRtpConfig(raw)
        manager = RtpRequestManager(proxy, config)
        command = RtpCommand(manager, config)
        every { player.uniqueId } returns UUID.randomUUID()
        every { player.username } returns "TestPlayer"
        every { player.sendMessage(any<Component>()) } answers { messages += firstArg<Component>() }
        every { proxy.getServer("survival") } returns Optional.of(target)
    }

    fun input(vararg args: String) = mockk<SimpleCommand.Invocation> {
        every { source() } returns player
        every { arguments() } returns arrayOf(*args)
    }
}

private fun Component.commands() =
    children().filter { it.clickEvent() != null }.map { child ->
        val command = Utils.plain(child)
        child.clickEvent() shouldBe ClickEvent.runCommand(command)
        command
    }
