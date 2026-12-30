package ru.arc.velocity

import com.velocitypowered.api.command.CommandSource
import com.velocitypowered.api.command.SimpleCommand
import com.velocitypowered.api.plugin.Plugin
import com.velocitypowered.api.proxy.ConsoleCommandSource
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import ru.arc.core.TestTaskScheduler
import ru.arc.discord.DiscordBot
import ru.arc.discord.DiscordIdentityLookupResult
import ru.arc.discord.DiscordVerificationAdminGateway
import ru.arc.discord.verificationConfig
import ru.arc.ops.ProxyRedisHealthBinding
import ru.arc.redis.InMemoryRedis
import ru.arc.redis.RedisManager
import ru.arc.redis.RedisOperation
import ru.arc.redis.RedisOperationResult
import ru.arc.util.TextUtils
import ru.arc.xserver.PlayerListAnnouncer
import java.nio.file.Files
import java.util.UUID

class ProxyARCCommandTest : FreeSpec({
    val command = ProxyARCCommand()
    val console = mockk<ConsoleCommandSource>()
    val server = mockk<ProxyServer>()
    val messages = mutableListOf<String>()

    fun capture(sender: CommandSource, admin: Boolean) {
        if (sender is Player) every { sender.isActive } returns true
        every { sender.hasPermission("arc.admin") } returns admin
        every { sender.sendMessage(any<Component>()) } answers { messages += TextUtils.plain(firstArg<Component>()) }
    }

    beforeTest {
        messages.clear()
        capture(console, admin = false)
        every { server.consoleCommandSource } returns console
        every { server.playerCount } returns 17
        Velocity.proxyServer = server
    }

    afterTest {
        Velocity.proxyServer = null
        Velocity.redisManager = null
        Velocity.discordBot = null
        Velocity.proxyRestartService = null
        Velocity.playerListAnnouncer?.close()
        Velocity.playerListAnnouncer = null
        ProxyRedisHealthBinding.clear()
    }

    "only the actual local console can request diagnostics, regardless of permission, case or alias" {
        Velocity.redisManager = mockk() // A snapshot or an admin lookup here would fail.
        val sources = listOf(mockk<Player>(), mockk<Player>(), mockk<CommandSource>(), mockk<ConsoleCommandSource>())
        sources.forEachIndexed { index, sender ->
            capture(sender, admin = index != 0)
            for (route in listOf("proxyarc", "proxyarc:proxyarc")) {
                for (args in listOf(arrayOf("DeBuG"), arrayOf("debug", "extra"))) {
                    val invocation = request(sender, *args, alias = route)
                    command.hasPermission(invocation) shouldBe false
                    command.suggest(invocation) shouldBe emptyList()
                    command.suggestAsync(invocation).join() shouldBe emptyList()
                    command.execute(invocation)
                    messages.last() shouldBe "Недостаточно прав."
                }
            }
        }
    }

    "admin help, errors and completions hide diagnostics and ordinary players see no actions" {
        val sender = mockk<Player>()
        capture(sender, admin = false)
        for (args in listOf(emptyArray(), arrayOf("admin"), arrayOf("discord", "sync", "Player"))) {
            val invocation = request(sender, *args)
            command.hasPermission(invocation) shouldBe false
            command.suggest(invocation) shouldBe emptyList()
            command.execute(invocation)
            messages.last() shouldBe "Недостаточно прав."
        }
        capture(sender, admin = true)
        val roots = listOf("admin", "reload", "restart", "discord", "cleardiscord")
        command.suggest(request(sender)) shouldBe roots
        command.suggestAsync(request(sender, "")).join() shouldBe roots
        command.suggest(request(sender, "D")) shouldBe listOf("discord")
        command.suggest(request(sender, "de")) shouldBe emptyList()
        command.suggest(request(sender, "admin", "de")) shouldBe emptyList()
        command.suggest(request(sender, "discord", "s")) shouldBe listOf("status", "sync")
        command.suggest(request(sender, "discord", "unlink", "Player", "")) shouldBe listOf("confirm")
        command.suggest(request(sender, "restart", "-delay", "3")) shouldBe listOf("30s", "3m")
        command.suggest(request(sender, "cleardiscord", "123", "s")) shouldBe listOf("start", "stop")
        for (args in listOf(emptyArray(), arrayOf("ADMIN"), arrayOf("help"), arrayOf("admin", "debug"))) {
            val invocation = request(sender, *args)
            command.hasPermission(invocation) shouldBe true
            command.execute(invocation)
            messages.last() shouldContain "Игроков на прокси 17"
            messages.last() shouldContain "Боты выключены"
            messages.last() shouldContain "/proxyarc discord status"
            messages.last() shouldNotContain "/proxyarc restart"
            messages.last().lines().size shouldBe 4
        }
        command.execute(request(sender, "deb"))
        command.execute(request(sender, "cleardiscord"))
        messages.joinToString().lowercase() shouldNotContain "debug"
        messages.joinToString() shouldNotContain "ignore active="
    }

    "offline players and forwarded sources with permission get no admin summary or suggestions" {
        val inactive = mockk<Player>()
        for (sender in listOf(inactive, mockk<CommandSource>(), mockk<ConsoleCommandSource>())) {
            capture(sender, admin = true)
            if (sender === inactive) every { inactive.isActive } returns false
            for (args in listOf(emptyArray(), arrayOf("admin"), arrayOf("HELP"))) {
                val invocation = request(sender, *args)
                command.hasPermission(invocation) shouldBe false
                command.suggestAsync(invocation).join() shouldBe emptyList()
                command.execute(invocation)
                messages.last() shouldBe "Недостаточно прав."
            }
            command.suggest(request(sender, "adm")) shouldBe emptyList()
        }
    }

    "console reads published health through failure and recovery without changing the roster or restart" {
        val manager = mockk<RedisManager>(relaxed = true)
        every { manager.isConnected() } returns true
        every { manager.isSubscriptionActive() } returns true
        Velocity.redisManager = manager
        val sink = ProxyRedisHealthBinding.install(manager, null)
        val redis = InMemoryRedis()
        val playerId = UUID.randomUUID()
        Velocity.playerListAnnouncer = PlayerListAnnouncer(redis).apply { addPlayer(playerId, "SecretName", "spawn") }
        val clock = TestTaskScheduler()
        val restart = ProxyRestartService(clock, { 17 }, {}, {})
        Velocity.proxyRestartService = restart
        command.execute(request(console, "admin"))
        messages.last() shouldContain "/proxyarc restart -delay 30s"
        messages.last() shouldNotContain "/proxyarc restart cancel"
        command.execute(request(console, "restart", "-delay:10s"))
        val plan = checkNotNull(restart.pendingPlan())
        command.execute(request(console, "admin"))
        messages.last() shouldContain "идёт отсчёт"
        messages.last() shouldContain "/proxyarc restart cancel"
        messages.last() shouldNotContain "/proxyarc restart -delay"
        messages.last() shouldContain "/proxyarc debug"
        val invocation = request(console, "DeBuG")
        command.hasPermission(invocation) shouldBe true
        command.suggestAsync(invocation).join() shouldBe listOf("debug")
        val version = Velocity::class.java.getAnnotation(Plugin::class.java).version
        sink.onOperation(RedisOperation.PUBLISH, RedisOperationResult.FAILURE, 0)
        repeat(2) {
            command.execute(invocation)
            val report = messages.last()
            report shouldContain "ProxyARC=$version"
            report shouldContain "restart=pending scheduledDelaySeconds=10"
            report shouldContain "rosterLocal=1"
            report shouldContain "ignore active="
            report shouldContain "ambientBots=off invalidConfig=false"
            report shouldContain "operationsOk=false publishFresh=false failedOperation=publish"
            report shouldContain "telemetry=not_loaded"
            report shouldNotContain playerId.toString()
            report shouldNotContain "SecretName"
            restart.pendingPlan() shouldBe plan
        }
        sink.onOperation(RedisOperation.PUBLISH, RedisOperationResult.SUCCESS, 0)
        command.execute(invocation)
        messages.last() shouldContain "operationsOk=true publishFresh=true failedOperation=none"
        redis.getPublishedMessages().size shouldBe 0
        verify(exactly = 0) { manager.publish(any(), any()) }
        command.execute(request(console, "restart", "cancel"))
        restart.pendingPlan() shouldBe null
    }

    "Discord status keeps the explicit administrator permission and accepts local console without it" {
        val sender = mockk<Player>()
        val gateway = mockk<DiscordVerificationAdminGateway>()
        every { gateway.lookupIdentity("Player") } returns DiscordIdentityLookupResult.NotLinked
        val configured = verificationConfig(Files.createTempDirectory("proxyarc-command")).messages
        Velocity.discordBot = mockk<DiscordBot> {
            every { verificationMessages() } returns configured
            every { adminGateway() } returns gateway
        }
        capture(sender, admin = false)
        command.execute(request(sender, "discord", "status", "Player"))
        verify(exactly = 0) { gateway.lookupIdentity(any()) }
        capture(sender, admin = true)
        command.execute(request(sender, "discord", "status", "Player"))
        command.execute(request(console, "discord", "status", "Player"))
        verify(exactly = 2) { gateway.lookupIdentity("Player") }
        messages.last() shouldContain "Player"
    }
})

private fun request(sender: CommandSource, vararg args: String, alias: String = "proxyarc") =
    mockk<SimpleCommand.Invocation> {
        every { source() } returns sender
        every { arguments() } returns arrayOf(*args)
        every { alias() } returns alias
    }
