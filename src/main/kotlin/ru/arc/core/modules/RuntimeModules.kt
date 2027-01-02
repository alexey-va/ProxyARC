package ru.arc.core.modules

import ru.arc.ambient.AmbientBotsModule
import ru.arc.ambient.AmbientPing
import ru.arc.ambient.AmbientTabOnline
import ru.arc.ambient.displayOnline
import ru.arc.core.PluginModule
import ru.arc.core.ScheduledTask
import ru.arc.core.Tasks
import ru.arc.core.repeating
import ru.arc.events.ArcEventsChatConfig
import ru.arc.events.ArcEventsChatIsolation
import ru.arc.ignore.ProxyIgnores
import ru.arc.join.JoinAnnouncementConfig
import ru.arc.join.JoinAnnouncementService
import ru.arc.join.RedisJoinMessageSource
import ru.arc.join.VelocityJoinAnnouncementSink
import ru.arc.join.VelocityProxyLifecycle
import ru.arc.pillory.PilloryStatusClient
import ru.arc.pillory.PilloryTransferGuard
import ru.arc.playerseat.SEAT_NAME_TAG_CHANNEL
import ru.arc.playerseat.SeatNameTagListener
import ru.arc.velocity.IngressRole
import ru.arc.velocity.IngressSessions
import ru.arc.velocity.Velocity
import ru.arc.velocity.listeners.ChatListener
import ru.arc.velocity.listeners.CommandVisibilityListener
import ru.arc.velocity.listeners.ConnectionDiagnosticsListener
import ru.arc.velocity.listeners.JoinListener
import ru.arc.velocity.listeners.PACK_GUARD_CHANNEL
import ru.arc.velocity.listeners.PackLimboGate
import ru.arc.velocity.listeners.PackMirror
import ru.arc.velocity.listeners.RequiredResourcePackListener
import ru.arc.velocity.listeners.RestartKickListener
import java.util.concurrent.atomic.AtomicInteger

// ==================== Priority 90-99: Runtime ====================

object ListenersModule : PluginModule {
    override val name = "Listeners"
    override val priority = 90

    private var eventsChatIsolation: ArcEventsChatIsolation? = null
    private var ingressSessions: IngressSessions? = null
    private var pillory: PilloryStatusClient? = null
    @Volatile private var mirror: PackMirror? = null
    fun mirrorReady() = mirror?.ready()
    private var requiredPack: RequiredResourcePackListener? = null
    private var packLobby: AutoCloseable? = null
    private var seatNameTags: AutoCloseable? = null
    private var tabOnline: AutoCloseable? = null
    private val registeredListeners = mutableListOf<Any>()

    override fun init() {
        val plugin = Velocity.requirePlugin()
        val server = Velocity.requireProxyServer()
        fun register(listener: Any) {
            server.eventManager.register(plugin, listener)
            registeredListeners += listener
        }
        if (IngressRole.parallel) {
            val sessions = IngressSessions(Velocity.redisManager, Tasks.scheduler)
            ingressSessions = sessions
            register(sessions)
        }
        ProxyIgnores.start(server, Tasks.scheduler)
        server.channelRegistrar.register(ProxyIgnores.channel)
        register(ProxyIgnores)
        Velocity.requireLogger().info("Ignore audience ready · {}", ProxyIgnores.diagnostics())
        val chatIsolation = ArcEventsChatIsolation(settings = ArcEventsChatConfig::load)
        server.channelRegistrar.register(ArcEventsChatIsolation.CHANNEL)
        register(chatIsolation)
        eventsChatIsolation = chatIsolation
        Velocity.eventsChatIsolation = chatIsolation
        Velocity.redisManager?.let { redis ->
            val client = PilloryStatusClient(redis)
            pillory = client
            register(PilloryTransferGuard(server, client::active))
        }
        val firstJoinData = checkNotNull(Velocity.firstJoinData) { "First-join data is not initialized" }
        val announcementService =
            JoinAnnouncementService(
                firstJoinData = firstJoinData,
                messageSource = RedisJoinMessageSource(),
                sink =
                    VelocityJoinAnnouncementSink(
                        proxyServer = server,
                        config = JoinAnnouncementConfig.load(Velocity.requireDataFolder()),
                        logger = Velocity.requireLogger(),
                    ),
                scheduler = Tasks.scheduler,
                lifecycle = VelocityProxyLifecycle,
            )
        register(JoinListener(announcementService))
        val packs = RequiredResourcePackListener(Velocity.requireDataFolder(), Tasks.scheduler, Velocity.requireLogger())
        requiredPack = packs
        server.channelRegistrar.register(PACK_GUARD_CHANNEL)
        register(packs)
        mirror = PackMirror.start(server, plugin, packs, Tasks.scheduler, Velocity.requireLogger())
        packs.catalog = mirror?.catalog
        if (server.pluginManager.isLoaded("limboapi") && server.pluginManager.isLoaded("velocityresourcepacks")) {
            packLobby = PackLimboGate.install(server, plugin, packs, Velocity.requireLogger())
        }
        register(ChatListener(firstJoinData))
        register(AmbientBotsModule)
        register(AmbientPing(AmbientBotsModule::listed))
        register(RestartKickListener())
        register(ConnectionDiagnosticsListener(Velocity.requireLogger(), Velocity.isShuttingDown::get))
        register(CommandVisibilityListener())
        if (server.pluginManager.isLoaded("tab")) {
            try {
                Class.forName("me.neznamy.tab.api.TabAPI", false, plugin.javaClass.classLoader)
                val seats = SeatNameTagListener(server, Tasks.scheduler)
                seatNameTags = seats
                server.channelRegistrar.register(SEAT_NAME_TAG_CHANNEL)
                register(seats)
                tabOnline = AmbientTabOnline(me.neznamy.tab.api.TabAPI.getInstance()) {
                    val connected = maxOf(server.playerCount, Velocity.playerListAnnouncer?.snapshot()?.size ?: 0)
                    displayOnline(connected, server.configuration.showMaxPlayers, AmbientBotsModule.listed().size)
                }
            } catch (missing: ClassNotFoundException) {
                Velocity.requireLogger().warn("TAB API is unavailable for nametags and online display", missing)
            } catch (unavailable: IllegalStateException) {
                Velocity.requireLogger().warn("Could not register the TAB online display", unavailable)
            }
        }
    }

    override fun shutdown() {
        val server = Velocity.proxyServer
        eventsChatIsolation?.clear()
        registeredListeners.forEach { server?.eventManager?.unregisterListener(Velocity.plugin, it) }
        registeredListeners.clear()
        mirror?.close()
        mirror = null
        requiredPack?.close()
        requiredPack = null
        packLobby?.close()
        packLobby = null
        server?.channelRegistrar?.unregister(PACK_GUARD_CHANNEL)
        server?.channelRegistrar?.unregister(ProxyIgnores.channel)
        ProxyIgnores.close()
        ingressSessions?.close()
        ingressSessions = null
        pillory?.close()
        pillory = null
        seatNameTags?.let { seats ->
            server?.channelRegistrar?.unregister(SEAT_NAME_TAG_CHANNEL)
            seats.close()
        }
        seatNameTags = null
        tabOnline?.close()
        tabOnline = null
        server?.channelRegistrar?.unregister(ArcEventsChatIsolation.CHANNEL)
        eventsChatIsolation = null
        Velocity.eventsChatIsolation = null
    }

    /** Avoid duplicate Velocity event handler registration on reload. */
    override fun reload() {}
}

object ProxyTasksModule : PluginModule {
    override val name = "ProxyTasks"
    override val priority = 95

    private var playerListTask: ScheduledTask? = null
    private var redisPlayerListTask: ScheduledTask? = null
    private var playerActivityTask: ScheduledTask? = null
    private val counter = AtomicInteger(0)

    override fun init() {
        val server = Velocity.requireProxyServer()
        playerListTask =
            repeating(0, DISCORD_STATUS_FALLBACK_SECONDS * 20) {
                Velocity.discordBot?.refreshPlayerListFallback(DISCORD_STATUS_FALLBACK_SECONDS)
            }

        redisPlayerListTask =
            repeating(0, 20) {
                Velocity.playerListAnnouncer?.announce()
                if (counter.incrementAndGet() % 120 == 0) {
                    val players = server.allPlayers
                    Velocity.playerListAnnouncer?.removeAllPlayers()
                    players.forEach { player ->
                        Velocity.playerListAnnouncer?.addPlayer(
                            player.uniqueId,
                            player.username,
                            player.currentServer.map { it.serverInfo.name }.orElse(""),
                        )
                    }
                }
            }

        playerActivityTask =
            repeating(0, PLAYER_ACTIVITY_HEARTBEAT_TICKS) {
                Velocity.playerActivityTracker?.markSeenAll(server.allPlayers.map { it.uniqueId })
            }
    }

    override fun shutdown() {
        playerListTask?.cancel()
        redisPlayerListTask?.cancel()
        playerActivityTask?.cancel()
        playerListTask = null
        redisPlayerListTask = null
        playerActivityTask = null
        counter.set(0)
    }

    override fun reload() {
        shutdown()
        init()
    }

    private const val DISCORD_STATUS_FALLBACK_SECONDS = 60L
    private const val PLAYER_ACTIVITY_HEARTBEAT_TICKS = 6_000L
}
