package ru.arc.ambient

import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.player.PlayerSettings
import com.velocitypowered.api.proxy.player.TabListEntry
import org.slf4j.LoggerFactory
import ru.arc.config.ProxyConfigs
import ru.arc.core.PluginModule
import ru.arc.core.ScheduledTask
import ru.arc.core.TaskScheduler
import ru.arc.core.Tasks
import ru.arc.ignore.ProxyIgnores
import ru.arc.velocity.Velocity
import java.util.UUID

internal object AmbientBotsModule : PluginModule {
    override val name = "AmbientBots"
    override val priority = 92
    @Volatile private var runtime: AmbientBots? = null
    @Volatile private var invalid = false

    override fun init() {
        try {
            reload()
        } catch (failure: IllegalArgumentException) {
            // Keep the module reloadable after an operator corrects the catalog.
            Velocity.requireLogger().warn("Ambient bots disabled. Check modules/ambient-bots.yml", failure)
        }
    }

    @Synchronized
    override fun reload() {
        shutdown()
        invalid = true
        val settings = AmbientSettings.read(ProxyConfigs.module("ambient-bots.yml"))
        if (settings != null) {
            runtime = AmbientBots(Velocity.requireProxyServer(), settings).also { it.start(Tasks.scheduler) }
        }
        invalid = false
    }

    @Synchronized
    override fun shutdown() {
        runtime?.close()
        runtime = null
        invalid = false
    }

    fun noteChat() = runtime?.noteChat()
    fun status() = runtime?.status() ?: if (invalid) "ошибка" else "выключены"
    fun diagnostics() = runtime?.diagnostics() ?: "ambientBots=off invalidConfig=$invalid"
}

/** Timer and teardown share a lock. No synthetic Player, signed chat, network publication or persistence. */
internal class AmbientBots(
    private val proxy: ProxyServer,
    private val settings: AmbientSettings,
    private val nowSeconds: () -> Long = { System.nanoTime() / 1_000_000_000L },
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(AmbientBots::class.java)
    private val cast = AmbientCast(settings)
    private val viewers = mutableMapOf<UUID, Viewer>()
    private var task: ScheduledTask? = null
    @Volatile private var lastChat = nowSeconds()
    private var deliveries = 0L
    private var errors = 0L
    private var fullTabs = 0
    private var nextRarePrefix = Long.MIN_VALUE

    @Synchronized
    fun start(scheduler: TaskScheduler) {
        check(task == null)
        task = scheduler.runTimer(20, 100, Runnable(::refresh))
    }

    fun noteChat() {
        lastChat = nowSeconds()
    }

    private fun eligible(player: Player): Boolean =
        player.isActive && player.currentServer.orElse(null)?.serverInfo?.name?.lowercase() in settings.servers &&
            Velocity.eventsChatIsolation?.isIsolated(player) != true && !ProxyIgnores.ignoresEveryone(player)

    @Synchronized
    private fun refresh() {
        if (task == null) return
        fullTabs = 0
        val online = proxy.allPlayers
        viewers.entries.removeIf { (id, view) -> !view.player.isActive || proxy.getPlayer(id).orElse(null) !== view.player }
        val occupied = mutableSetOf<String>()
        for (player in online) {
            occupied.add(player.username.lowercase())
            safely {
                if (eligible(player)) {
                    viewers.getOrPut(player.uniqueId) { Viewer(player) }
                } else {
                    viewers[player.uniqueId]?.let { it.reconcile(emptyList()) }
                    viewers.remove(player.uniqueId)
                }
            }
        }
        if (viewers.isEmpty()) {
            cast.idle()
            return
        }

        Velocity.playerListAnnouncer?.snapshot()?.forEach { occupied.add(it.username.lowercase()) }
        val now = nowSeconds()
        val speech = cast.advance(now, occupied, lastChat)
        val message = speech?.line?.let { (speaker, text) ->
            val prefix = settings.rarePrefixes.firstOrNull { text.startsWith("$it ") }
            when {
                prefix == null -> speaker.message(text)
                now < nextRarePrefix -> speaker.message(text.removePrefix(prefix).trimStart())
                else -> {
                    nextRarePrefix = now + 3600
                    speaker.message(text)
                }
            }
        }
        for (view in viewers.values) safely {
            val player = view.player
            if (!eligible(player)) return@safely
            view.reconcile(cast.visible)
            if (cast.visible.isNotEmpty() && cast.visible.all(view::visible)) fullTabs++
            if (speech != null && message != null && view.canHear(speech) &&
                player.playerSettings.chatMode == PlayerSettings.ChatMode.SHOWN &&
                nowSeconds() - lastChat >= settings.quietSeconds
            ) {
                player.sendMessage(message)
                view.heard = speech
                deliveries++
            }
        }
    }

    private inline fun safely(action: () -> Unit): Boolean = try {
        action()
        true
    } catch (failure: RuntimeException) {
        if (++errors == 1L) log.warn("Ambient bot viewer update failed. Other viewers remain active", failure)
        false
    }

    @Synchronized
    fun status() = if (task == null) "сбой очистки" else "включены"

    @Synchronized
    fun diagnostics() = "ambientBots=${if (task == null) "cleanup" else "on"} " +
        "cast=${cast.visible.size} viewers=${viewers.size} deliveries=$deliveries errors=$errors " +
        "fullTabs=$fullTabs dialogues=${settings.dialogues.size} names=${cast.visible.joinToString(",") { it.name }}"

    @Synchronized
    override fun close() {
        task?.cancel()
        task = null
        cast.idle()
        // A transfer can invalidate TAB during removal. Re-read entry identity before a single retry.
        // On persistent failure, retain only unresolved viewers for the next administrative reload.
        repeat(2) {
            viewers.values.removeIf { view ->
                safely { if (view.player.isActive) view.reconcile(emptyList()) }
            }
            if (viewers.isEmpty()) return
        }
        error("Ambient bot TAB cleanup pending for ${viewers.size} viewers. Retry /proxyarc reload")
    }

    /** TAB can clear or replace entries on a transfer. Never remove another producer's entry. */
    private class Viewer(val player: Player) {
        private val owned = mutableMapOf<UUID, TabListEntry>()
        private var connection = player.currentServer.orElse(null)
        var heard: AmbientSpeech? = null

        fun visible(bot: AmbientBot): Boolean {
            val row = owned[bot.id] ?: return false
            return row.isListed && player.tabList.getEntry(bot.id).orElse(null) === row
        }

        fun canHear(speech: AmbientSpeech): Boolean =
            (speech.previous == null || heard === speech.previous) &&
                speech.lines.all { visible(it.speaker) && !ProxyIgnores.ignores(player, it.speaker.id) }

        fun reconcile(cast: List<AmbientBot>) {
            val current = player.currentServer.orElse(null)
            if (connection !== current) {
                connection = current
                heard = null
            }
            val tab = player.tabList
            val wanted = if (cast.isEmpty()) emptyList() else {
                // Leave vanilla's 80 displayed slots to players first, including remote TAB profiles.
                val entries = tab.entries
                val others = entries.filter { owned[it.profile.id] !== it && it.isListed }
                cast.filter { bot ->
                    others.none { it.profile.name.equals(bot.name, true) || it.profile.name.equals(bot.profile.name, true) }
                }.take((80 - others.size).coerceAtLeast(0))
            }
            var removalFailure: RuntimeException? = null
            owned.entries.removeIf { (id, entry) ->
                try {
                    when {
                        tab.getEntry(id).orElse(null) !== entry -> true
                        wanted.any { it.id == id } -> false
                        else -> {
                            tab.removeEntry(id)
                            true
                        }
                    }
                } catch (failure: RuntimeException) {
                    removalFailure = failure
                    false
                }
            }
            removalFailure?.let { throw it }
            for (bot in wanted) {
                if (bot.id in owned || tab.containsEntry(bot.id)) continue
                val entry = TabListEntry.builder().tabList(tab).profile(bot.profile)
                    .displayName(bot.tabName).gameMode(0).listed(true).build()
                owned[bot.id] = entry
                tab.addEntry(entry)
            }
        }
    }
}
