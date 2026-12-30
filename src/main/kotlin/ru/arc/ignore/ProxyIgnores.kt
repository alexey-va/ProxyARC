package ru.arc.ignore

import com.velocitypowered.api.event.PostOrder
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier
import com.velocitypowered.api.proxy.player.TabListEntry
import org.slf4j.LoggerFactory
import ru.arc.core.ScheduledTask
import ru.arc.core.TaskScheduler
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Paper is the writer. Retain the last accepted snapshot through a backend switch, never a new login. */
internal object ProxyIgnores : AutoCloseable {
    val channel = MinecraftChannelIdentifier.from("arc:ignore")
    private val sources = setOf("spawn", "survival", "parkour")
    private val all = UUID(-1L, -1L)
    private const val CHAT = 1
    private const val TAB = 2
    private const val BOTH = CHAT or TAB
    private const val RECORD_BYTES = 17
    private val log = LoggerFactory.getLogger(ProxyIgnores::class.java)
    private val sessions = ConcurrentHashMap<UUID, Session>()
    private var proxy: ProxyServer? = null
    private var scheduler: TaskScheduler? = null
    private var refresh: ScheduledTask? = null
    private var chatViewers = 0
    private var tabViewers = 0
    private var unlistedEntries = 0L
    private var errors = 0L
    private var rejected = 0L

    internal class Snapshot(val chat: Set<UUID> = emptySet(), val tab: Set<UUID> = emptySet())

    private class Session(val player: Player) {
        @Volatile var targets = Snapshot()
        val unlisted = mutableMapOf<UUID, TabListEntry>()
        val needsTab get() = targets.tab.isNotEmpty() || unlisted.isNotEmpty()
        val idle get() = targets.chat.isEmpty() && !needsTab
    }

    @Synchronized
    fun start(server: ProxyServer, tasks: TaskScheduler) {
        check(proxy == null)
        proxy = server
        scheduler = tasks
        errors = 0
        rejected = 0
    }

    // The wildcard is accepted only as a combined chat and TAB mask.
    fun ignoresEveryone(viewer: Player): Boolean = ignores(viewer, all)

    fun ignores(viewer: Player, senderId: UUID): Boolean {
        val session = sessions[viewer.uniqueId] ?: return false
        if (session.player !== viewer || viewer.uniqueId == senderId) return false
        val targets = session.targets.chat
        return senderId in targets || all in targets
    }

    @Subscribe(order = PostOrder.FIRST, async = false)
    @Synchronized
    fun onPluginMessage(event: PluginMessageEvent) {
        if (event.identifier != channel) return
        event.result = PluginMessageEvent.ForwardResult.handled()
        val server = proxy ?: return
        val source = event.source as? ServerConnection ?: return
        val viewer = event.target as? Player ?: return
        if (source.player !== viewer || !viewer.isActive || viewer.currentServer.orElse(null) !== source ||
            server.getPlayer(viewer.uniqueId).orElse(null) !== viewer || source.serverInfo.name !in sources
        ) return
        val targets = decode(event.data, viewer.uniqueId) ?: run {
            rejected++
            return
        }
        val previous = sessions[viewer.uniqueId]
        if (previous != null) count(previous, -1)
        val session = previous?.takeIf { it.player === viewer } ?: Session(viewer)
        session.targets = targets
        sessions[viewer.uniqueId] = session
        if (session.needsTab) reconcile(server, session)
        if (session.idle) sessions.remove(viewer.uniqueId) else count(session, 1)
        updateTimer()
    }

    // Only the backend connection identifies the viewer. Reject incomplete frames as a whole.
    internal fun decode(data: ByteArray, viewer: UUID): Snapshot? {
        if (data.isEmpty() || data.size > 1_048_576 || data[0] != 1.toByte() || (data.size - 1) % RECORD_BYTES != 0) return null
        val bytes = ByteBuffer.wrap(data, 1, data.size - 1)
        val chat = mutableSetOf<UUID>()
        val tab = mutableSetOf<UUID>()
        while (bytes.hasRemaining()) {
            val id = UUID(bytes.long, bytes.long)
            val mask = bytes.get().toInt()
            if (id == viewer || id in chat || id in tab || mask !in CHAT..BOTH) return null
            if (id == all && (mask != BOTH || data.size != 1 + RECORD_BYTES)) return null
            if (mask and CHAT != 0) chat.add(id)
            if (mask and TAB != 0) tab.add(id)
        }
        return Snapshot(chat, tab)
    }

    @Subscribe
    @Synchronized
    fun onDisconnect(event: DisconnectEvent) {
        val viewer = event.player
        val session = sessions[viewer.uniqueId] ?: return
        if (session.player !== viewer) return
        sessions.remove(viewer.uniqueId)
        count(session, -1)
        updateTimer()
    }

    @Synchronized
    private fun refreshTab() {
        val server = proxy ?: return
        sessions.entries.removeIf { (id, session) ->
            if (!session.player.isActive || server.getPlayer(id).orElse(null) !== session.player) {
                count(session, -1)
                return@removeIf true
            }
            if (session.needsTab) {
                val before = session.unlisted.size
                reconcile(server, session)
                unlistedEntries += session.unlisted.size - before
            }
            session.idle
        }
        updateTimer()
    }

    // All session changes run under this object's lock. Timer decisions and diagnostics never rescan viewers.
    private fun count(session: Session, delta: Int) {
        if (session.targets.chat.isNotEmpty()) chatViewers += delta
        if (session.targets.tab.isNotEmpty()) tabViewers += delta
        unlistedEntries += delta.toLong() * session.unlisted.size
    }

    private fun updateTimer() {
        if (tabViewers == 0 && unlistedEntries == 0L) {
            refresh?.cancel()
            refresh = null
        } else if (refresh == null) {
            // TAB adds remote players again after transfers, vanish changes and reloads.
            refresh = checkNotNull(scheduler).runTimer(5L, 5L, Runnable(::refreshTab))
        }
    }

    /** Change only the public listed bit. Never recreate a profile removed by TAB, vanish or Paper. */
    private fun reconcile(server: ProxyServer, session: Session) {
        val viewer = session.player
        val targets = session.targets.tab
        try {
            val tab = viewer.tabList
            session.unlisted.entries.removeIf { (id, owned) ->
                val current = tab.getEntry(id).orElse(null)
                when {
                    current !== owned -> true
                    all in targets || id in targets -> false
                    else -> {
                        if (!owned.isListed) owned.setListed(true)
                        true
                    }
                }
            }
            fun hide(id: UUID) {
                if (id == viewer.uniqueId) return
                val entry = tab.getEntry(id).orElse(null) ?: return
                if (entry.isListed) {
                    entry.setListed(false)
                    session.unlisted[id] = entry
                }
            }
            when {
                all in targets -> server.allPlayers.forEach { hide(it.uniqueId) }
                // Explicit targets can have a global TAB profile without a local proxy connection.
                targets.size > server.playerCount -> tab.entries.forEach { if (it.profile.id in targets) hide(it.profile.id) }
                else -> targets.forEach(::hide)
            }
        } catch (failure: RuntimeException) {
            if (++errors == 1L) log.warn("Ignore TAB update unavailable", failure)
        }
    }

    @Synchronized
    fun diagnostics() = "ignore active=${proxy != null} viewers=${sessions.size} " +
        "chat=$chatViewers tab=$tabViewers unlisted=$unlistedEntries rejected=$rejected errors=$errors"

    @Synchronized
    override fun close() {
        val server = proxy ?: return
        proxy = null
        scheduler = null
        sessions.values.forEach { session ->
            session.targets = Snapshot()
            if (session.needsTab && session.player.isActive && server.getPlayer(session.player.uniqueId).orElse(null) === session.player) {
                reconcile(server, session)
            }
        }
        sessions.clear()
        chatViewers = 0
        tabViewers = 0
        unlistedEntries = 0L
        updateTimer()
    }
}
