package ru.arc.portal

import org.slf4j.LoggerFactory
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.PluginModule
import ru.arc.velocity.Velocity
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object PortalBridgeModule : PluginModule {
    override val name: String = "PortalBridge"
    override val priority: Int = 86

    private var tasks: LifecycleTaskScope? = null
    private val skinWorkerBusy = AtomicBoolean(false)

    override fun init() {
        shutdown()
        val config = PortalBridgeConfig.load()
        if (!config.enabled) {
            log.info("Portal bridge is disabled")
            return
        }
        try {
            val service = PortalBridgeService(config, Velocity.requireLogger())
            val outboundDelivery =
                PortalOutboundChatDelivery(
                    PortalOutboundChatFormatter(
                        config.outboundMinecraftFormat,
                        config.outboundExternalFormat,
                    ),
                )
            val scope = LifecycleTaskScope()
            Velocity.portalBridge = service
            tasks = scope
            scope.runTimerAsync(0, config.presenceIntervalTicks) {
                val players =
                    Velocity.requireProxyServer().allPlayers.map { player ->
                        PortalPresencePlayer(
                            minecraftUuid = player.uniqueId,
                            minecraftName = player.username,
                            server = player.currentServer.map { it.serverInfo.name }.orElse(null),
                        )
                    }
                service.publishPresence(System.currentTimeMillis(), players)
            }
            scope.runTimerAsync(0, config.identityIntervalTicks) {
                val capturedAt = System.currentTimeMillis()
                Velocity.discordBot?.identitySnapshot()?.let { links ->
                    service.publishIdentitySnapshot(
                        PortalIdentityProvider.DISCORD,
                        capturedAt,
                        links.map { link ->
                            PortalExternalIdentity(
                                providerUserId = link.discordUserId,
                                minecraftUuid = link.playerUuid,
                                minecraftName = link.playerName,
                                linkedAt = link.linkedAt,
                                updatedAt = link.updatedAt,
                            )
                        },
                    )
                }
                Velocity.telegramBot?.identitySnapshot()?.let { links ->
                    service.publishIdentitySnapshot(
                        PortalIdentityProvider.TELEGRAM,
                        capturedAt,
                        links.map { link ->
                            PortalExternalIdentity(
                                providerUserId = link.telegramUserId.toString(),
                                minecraftUuid = link.playerUuid,
                                minecraftName = link.playerName,
                                linkedAt = link.linkedAt,
                                updatedAt = link.updatedAt,
                            )
                        },
                    )
                }
            }
            scope.runTimerAsync(0, config.outboundPollIntervalTicks) {
                service.pollOutboundChat(outboundDelivery::deliver)
            }
            if (config.skinsEnabled) scheduleSkinOutbox(scope, service)
            log.info(
                "Portal bridge ready presenceTicks={} identityTicks={} outboundPollTicks={}",
                config.presenceIntervalTicks,
                config.identityIntervalTicks,
                config.outboundPollIntervalTicks,
            )
        } catch (error: Exception) {
            shutdown()
            log.error("Portal bridge failed to initialize", error)
        }
    }

    override fun reload() = init()

    override fun shutdown() {
        tasks?.close()
        tasks = null
        Velocity.portalBridge?.close()
        Velocity.portalBridge = null
    }

    private fun scheduleSkinOutbox(scope: LifecycleTaskScope, service: PortalBridgeService) {
        val proxy = Velocity.requireProxyServer()
        if (proxy.pluginManager.getPlugin("skinsrestorer").isEmpty || !hasSkinsRestorerApi()) {
            log.warn("Portal skin delivery is unavailable because the SkinsRestorer API is missing")
            return
        }
        val delivery = SkinsRestorerPortalSkins(
            logger = log,
            authorize = { uuid, permissions ->
                Velocity.luckpermsHook?.hasPermissions(uuid, permissions)?.get(5, TimeUnit.SECONDS)
            },
            onlinePlayer = { uuid -> proxy.getPlayer(uuid).orElse(null) },
        )
        val token = scope.token()
        val outbox = PortalSkinOutbox(service, log, skinWorkerBusy, { scope.isCurrent(token) }, delivery::deliver)
        if (scope.runTimerAsync(token, 0, 100, outbox::poll) != null) {
            log.info("Portal skin delivery ready")
        }
    }

    private fun hasSkinsRestorerApi(): Boolean = try {
        Class.forName("net.skinsrestorer.api.SkinsRestorerProvider", false, javaClass.classLoader)
        true
    } catch (_: ClassNotFoundException) {
        false
    } catch (_: LinkageError) {
        false
    }

    private val log = LoggerFactory.getLogger(PortalBridgeModule::class.java)
}
