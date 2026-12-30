package ru.arc.velocity

import com.velocitypowered.api.command.CommandSource
import com.velocitypowered.api.command.SimpleCommand
import com.velocitypowered.api.plugin.Plugin
import com.velocitypowered.api.proxy.ConsoleCommandSource
import com.velocitypowered.api.proxy.Player
import net.kyori.adventure.text.Component
import ru.arc.Utils
import ru.arc.ambient.AmbientBotsModule
import ru.arc.core.modules.ListenersModule
import ru.arc.core.modules.ProxyArcReload
import ru.arc.discord.DiscordVerificationAdminCommand
import ru.arc.ignore.ProxyIgnores
import ru.arc.metrics.ProxyPlayerTelemetryModule
import ru.arc.ops.ProxyRedisHealthBinding
import java.time.Duration
import java.util.concurrent.CompletableFuture

internal fun CommandSource.isProxyConsole(): Boolean =
    this is ConsoleCommandSource && this === Velocity.proxyServer?.consoleCommandSource

class ProxyARCCommand : SimpleCommand {
    private val discordAdmin = DiscordVerificationAdminCommand()

    override fun execute(invocation: SimpleCommand.Invocation) {
        val commandSource = invocation.source()
        val args = invocation.arguments()
        val action = args.firstOrNull()
        if (!allowed(commandSource, action)) {
            Velocity.sendMessageTo(commandSource, Utils.mm("<red>Недостаточно прав."))
            return
        }
        if (action == null || action.equals("admin", true) || action.equals("help", true)) {
            Velocity.sendMessageTo(commandSource, adminSummary(commandSource.isProxyConsole()))
            return
        }
        when {
            action.equals("debug", true) -> Velocity.sendMessageTo(commandSource, debugSnapshot())
            action.equals("reload", ignoreCase = true) -> {
                val result = ProxyArcReload.reloadSupported()
                val reloaded = result.reloaded.joinToString(", ")
                val failed = result.failed.joinToString(", ")
                val message =
                    if (result.failed.isEmpty()) {
                        "<green>Конфиги и модули перезагружены: $reloaded. " +
                            "Discord и Redis применятся после restart velocity."
                    } else {
                        "<yellow>Перезагружены: $reloaded. Не удалось: $failed. " +
                            "Discord и Redis применятся после restart velocity."
                    }
                Velocity.sendMessageTo(
                    commandSource,
                    Utils.mm(message),
                )
            }
            action.equals("restart", ignoreCase = true) -> handleRestart(commandSource, args)
            action.equals("discord", ignoreCase = true) -> discordAdmin.execute(commandSource, args.drop(1))
            action.equals("cleardiscord", ignoreCase = true) -> {
                if (args.size != 3) {
                    Velocity.sendMessageTo(commandSource, Utils.mm("Usage: /proxyarc cleardiscord <channelId> start/stop"))
                    return
                }
                val channelId = args[1]
                val action = args[2]
                val discordBot = Velocity.discordBot
                when {
                    action.equals("start", ignoreCase = true) ->
                        discordBot?.clearChat(channelId)
                    action.equals("stop", ignoreCase = true) ->
                        discordBot?.stopClearTask(channelId)
                    else ->
                        Velocity.sendMessageTo(commandSource, Utils.mm("Usage: /proxyarc cleardiscord <channelId> start/stop"))
                }
            }
            else -> Velocity.sendMessageTo(commandSource, Utils.mm("<gray>Список команд — <#92bed8>/proxyarc admin"))
        }
    }

    private fun adminSummary(console: Boolean): Component {
        val restart = Velocity.proxyRestartService
        val pending = restart?.pendingPlan()
        val restartStatus = when {
            restart == null -> "недоступен"
            pending != null -> "идёт отсчёт"
            else -> "не назначен"
        }
        val redis = Velocity.redisManager
        val redisStatus = when {
            redis == null -> "не запущен"
            !redis.isConnected() -> "не подключён"
            !redis.isSubscriptionActive() -> "без подписки"
            else -> "подключён"
        }
        return Utils.mm(buildString {
            append("<#92bed8>ProxyARC <gray>· Игроков на прокси <white>${Velocity.proxyServer?.playerCount ?: "—"}")
            append(" <gray>· Боты <white>${AmbientBotsModule.status()}")
            append("\n<gray>Redis <white>$redisStatus <gray>· Перезапуск <white>$restartStatus")
            ListenersModule.mirrorReady()?.let {
                append("\n<gray>Зеркало пака <white>" + if (it) "доступно" else "используется основная ссылка")
            }
            append("\n  <#92bed8>/proxyarc reload <gray>— обновить настройки")
            if (pending != null) append("\n  <#92bed8>/proxyarc restart cancel <gray>— отменить отсчёт")
            else if (restart != null) append("\n  <#92bed8>/proxyarc restart -delay 30s <gray>— перезапуск")
            append("\n  <#92bed8>/proxyarc discord status [ник] <gray>— привязка")
            if (console) append("\n  <#92bed8>/proxyarc debug <gray>— диагностика")
        })
    }

    private fun debugSnapshot(): Component = Component.text(buildString {
        val version = Velocity::class.java.getAnnotation(Plugin::class.java).version
        val restart = Velocity.proxyRestartService
        val pending = restart?.pendingPlan()
        appendLine("ProxyARC=$version role=${IngressRole.role} online=${Velocity.proxyServer?.playerCount ?: "unknown"} " +
            "shuttingDown=${Velocity.isShuttingDown.get()}")
        appendLine(when {
            restart == null -> "restart=unavailable"
            pending == null -> "restart=idle"
            else -> "restart=pending scheduledDelaySeconds=${pending.delay.seconds}"
        })
        appendLine(Velocity.playerListAnnouncer?.diagnostics() ?: "roster=unavailable")
        appendLine(ProxyIgnores.diagnostics())
        appendLine(AmbientBotsModule.diagnostics())
        appendLine("packMirrorReady=${ListenersModule.mirrorReady() ?: "disabled"}")
        appendLine(ProxyRedisHealthBinding.diagnostics(Velocity.redisManager))
        if (IngressRole.secondary) {
            appendLine("integrations=primary_only")
        } else {
            val discord = Velocity.discordBot?.healthDependencies()
            appendLine(when {
                discord == null -> "discord=not_loaded"
                discord.isEmpty() -> "discord=disabled"
                else -> "discordGateway=${discord["discord_gateway"]} restOk=${discord["discord_rest"]} " +
                    "restFresh=${discord["discord_rest_fresh"]}"
            })
            appendLine("telegramReady=${Velocity.telegramBot?.isReady() ?: "not_loaded"} " +
                "portalInFlight=${Velocity.portalBridge?.inFlightCount() ?: "not_loaded"}")
        }
        val health = ProxyPlayerTelemetryModule.storageHealth()
        if (health == null) append("telemetry=not_loaded")
        else append("telemetryStarted=${health.started} accepting=${health.accepting} sqlReady=${health.sqlReady} " +
            "saturated=${health.saturated} queued=${health.queuedEvents} durable=${health.durableEvents} " +
            "retries=${health.retriesSinceStart} dropped=${health.droppedEventsSinceStart} " +
            "corrupt=${health.corruptRecords} coverageGap=${health.coverageGapFrom != null}")
    })

    private fun handleRestart(
        source: CommandSource,
        args: Array<String>,
    ) {
        val service = Velocity.proxyRestartService
        if (service == null) {
            Velocity.sendMessageTo(source, Utils.mm("<red>PROXYARC_RESTART unavailable"))
            return
        }

        if (args.getOrNull(1).equals("cancel", ignoreCase = true)) {
            if (service.cancel("console")) {
                Velocity.sendMessageTo(source, Utils.mm("<yellow>PROXYARC_RESTART cancelled"))
            } else {
                Velocity.sendMessageTo(source, Utils.mm("<gray>PROXYARC_RESTART nothing-pending"))
            }
            return
        }

        val delay = parseRestartDelay(args)
        if (delay == null) {
            Velocity.sendMessageTo(source, Utils.mm("<red>Usage: /proxyarc restart [-delay 30s] | cancel"))
            return
        }

        when (val result = service.schedule(delay, "console")) {
            is ProxyRestartScheduleResult.Scheduled -> {
                val seconds = result.plan.delay.toSeconds()
                Velocity.sendMessageTo(
                    source,
                    Utils.mm(
                        "<green>PROXYARC_RESTART scheduled delay=${seconds}s players=${result.plan.playersAtSchedule}",
                    ),
                )
            }
            ProxyRestartScheduleResult.AlreadyPending ->
                Velocity.sendMessageTo(source, Utils.mm("<red>PROXYARC_RESTART already-pending"))
        }
    }

    private fun parseRestartDelay(args: Array<String>): Duration? {
        if (args.size == 1) return Duration.ofSeconds(DEFAULT_RESTART_DELAY_SECONDS)
        val tokens = args.drop(1)
        val raw =
            when {
                tokens.size == 2 && tokens[0].equals("-delay", ignoreCase = true) -> tokens[1]
                tokens.size == 1 && tokens[0].startsWith("-delay:", ignoreCase = true) ->
                    tokens[0].substringAfter(':')
                else -> return null
            }
        return ProxyRestartDuration.parse(raw)
    }

    override fun suggest(invocation: SimpleCommand.Invocation): List<String> {
        val args = invocation.arguments()
        if (!allowed(invocation.source(), args.firstOrNull())) return emptyList()
        // Velocity: tab on first arg often passes args.size 0 until a char is typed
        if (args.size <= 1) {
            val source = invocation.source()
            val roots = when {
                source.isProxyConsole() -> CONSOLE_SUGGESTIONS
                source is Player && source.isActive -> ROOT_SUGGESTIONS
                else -> emptyList()
            }
            val prefix = args.firstOrNull().orEmpty()
            return if (prefix.isEmpty()) roots else roots.filter { it.startsWith(prefix, ignoreCase = true) }
        }
        if (args[0].equals("restart", ignoreCase = true)) {
            return when (args.size) {
                2 -> listOf("cancel", "-delay", "-delay:30s").filter { it.startsWith(args[1], ignoreCase = true) }
                3 -> if (args[1].equals("-delay", ignoreCase = true)) RESTART_DELAYS.filter {
                    it.startsWith(args[2], ignoreCase = true)
                } else emptyList()
                else -> emptyList()
            }
        }
        if (args[0].equals("discord", ignoreCase = true)) {
            return discordAdmin.suggest(args.drop(1))
        }
        if (args[0].equals("cleardiscord", ignoreCase = true) && args.size == 3) {
            return listOf("start", "stop").filter { it.startsWith(args[2], ignoreCase = true) }
        }
        return emptyList()
    }

    override fun suggestAsync(invocation: SimpleCommand.Invocation): CompletableFuture<List<String>> =
        CompletableFuture.completedFuture(suggest(invocation))

    override fun hasPermission(invocation: SimpleCommand.Invocation): Boolean =
        allowed(invocation.source(), invocation.arguments().firstOrNull())

    private fun allowed(source: CommandSource, action: String?): Boolean {
        if (source.isProxyConsole()) return true
        if (action.equals("debug", true)) return false
        // Explicit legacy management actions retain their staff-bridge permission checks.
        if (action.isNullOrEmpty() || action.equals("admin", true) || action.equals("help", true)) {
            if (source !is Player || !source.isActive) return false
        }
        return source.hasPermission(DiscordVerificationAdminCommand.PERMISSION)
    }

    companion object {
        private const val DEFAULT_RESTART_DELAY_SECONDS = 30L
        private val ROOT_SUGGESTIONS = listOf("admin", "reload", "restart", "discord", "cleardiscord")
        private val CONSOLE_SUGGESTIONS = ROOT_SUGGESTIONS + "debug"
        private val RESTART_DELAYS = listOf("10s", "30s", "1m", "3m", "5m")
    }
}
