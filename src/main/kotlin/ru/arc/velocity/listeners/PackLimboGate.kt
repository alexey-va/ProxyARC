package ru.arc.velocity.listeners

import com.velocitypowered.api.event.PostOrder
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent.Status
import com.velocitypowered.api.event.player.ServerPreConnectEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import net.elytrium.limboapi.api.Limbo
import net.elytrium.limboapi.api.LimboFactory
import net.elytrium.limboapi.api.LimboSessionHandler
import net.elytrium.limboapi.api.event.LoginLimboRegisterEvent
import net.elytrium.limboapi.api.player.LimboPlayer
import net.kyori.adventure.text.Component
import org.slf4j.Logger
import ru.arc.metrics.ProxyPlayerTelemetryModule
import java.util.UUID

/** The login queue owns the destination. Returning to it preserves auth and normal routing. */
internal class PackLimboGate(
    private val server: ProxyServer,
    factory: LimboFactory,
    private val packs: RequiredResourcePackListener,
    private val log: Logger,
) : AutoCloseable {
    private val responses = LimboPackResponses()
    private val world = PackLobbyScene.create(factory).setReadTimeout(190_000)
    @Volatile private var closed = false

    // Filter registers FIRST, authentication at NORMAL. Queue a separate room even for a resumed login.
    @Subscribe(order = PostOrder.LAST, async = false)
    fun register(event: LoginLimboRegisterEvent) {
        val player = event.player
        event.addOnJoinCallback {
            if (!player.isActive) return@addOnJoinCallback
            if (closed) return@addOnJoinCallback player.disconnect(UNAVAILABLE)
            try {
                world.spawnPlayer(player, Session(player))
            } catch (failure: Exception) {
                fail(player, failure)
            }
        }
    }

    @Subscribe(order = PostOrder.FIRST, async = false)
    fun beforeConnect(event: ServerPreConnectEvent) {
        if (event.previousServer != null || packs.admitted(event.player)) return
        event.result = ServerPreConnectEvent.ServerResult.denied()
        if (event.player.isActive) event.player.disconnect(UNAVAILABLE)
    }

    private inner class Session(private val player: Player) : LimboSessionHandler {
        override fun onSpawn(limbo: Limbo, limboPlayer: LimboPlayer) {
            if (closed) return player.disconnect(UNAVAILABLE)
            try {
                PackLobbyScene.show(player)
                ProxyPlayerTelemetryModule.packLobby(player)
                packs.offerInLobby(player, server, { limboPlayer.setWorldTime(PackLobbyScene.NIGHT) }) {
                    if (closed) player.disconnect(UNAVAILABLE) else limboPlayer.disconnect()
                }
            } catch (failure: Exception) {
                fail(player, failure)
            }
        }

        override fun onGeneric(packet: Any) {
            if (closed || !responses.accepts(packet)) return
            try {
                responses.forward(player, packet)
            } catch (failure: Exception) {
                fail(player, failure)
            }
        }

        override fun onDisconnect() = packs.abortLobby(player)
    }

    private fun fail(player: Player, failure: Exception) {
        log.warn("Classic pack lobby failed ({})", failure.javaClass.simpleName)
        if (player.isActive) player.disconnect(UNAVAILABLE)
    }

    override fun close() {
        closed = true
        world.dispose()
    }

    companion object {
        private val UNAVAILABLE = Component.text("Не удалось подготовить мир. Зайдите снова.")

        fun install(server: ProxyServer, plugin: Any, packs: RequiredResourcePackListener, log: Logger): AutoCloseable? {
            val source = LimboPackSource(server, plugin, log)
            var gate: PackLimboGate? = null
            try {
                val factory = server.pluginManager.getPlugin("limboapi").orElseThrow().instance.orElseThrow() as LimboFactory
                val lobby = PackLimboGate(server, factory, packs, log)
                gate = lobby
                check(source.install()) { "VRP pack catalogue unavailable" }
                packs.useSource(source)
                server.eventManager.register(plugin, lobby)
                log.info("Classic pack lobby ready before backend login")
                return AutoCloseable {
                    server.eventManager.unregisterListener(plugin, lobby)
                    source.close()
                    lobby.close()
                }
            } catch (failure: Exception) {
                log.error("Classic pack lobby unavailable, retaining normal pack delivery", failure)
            } catch (failure: LinkageError) {
                log.error("Incompatible LimboAPI, retaining normal pack delivery", failure)
            }
            source.close()
            gate?.close()
            return null
        }
    }
}

/**
 * LimboAPI replaces Velocity's play handler. It delivers ResourcePackResponsePacket only to
 * onGeneric. Use the same handler as Velocity's config phase so only outstanding, real offers
 * acquire a status, the applied set stays current, and other observers see the original event.
 * Resolve the runtime-only methods once, before taking over the global pack.
 */
private class LimboPackResponses {
    private val packet = Class.forName("com.velocitypowered.proxy.protocol.packet.ResourcePackResponsePacket")
    private val id = packet.getMethod("getId")
    private val hash = packet.getMethod("getHash")
    private val status = packet.getMethod("getStatus")
    private val handler = Class.forName("com.velocitypowered.proxy.connection.client.ConnectedPlayer")
        .getMethod("resourcePackHandler")
    private val bundle = Class.forName("com.velocitypowered.proxy.connection.player.resourcepack.ResourcePackResponseBundle")
        .getConstructor(UUID::class.java, String::class.java, Status::class.java)
    private val handle = handler.returnType.getMethod("onResourcePackResponse", bundle.declaringClass)

    fun accepts(value: Any) = packet.isInstance(value)

    fun forward(player: Player, value: Any) {
        val response = bundle.newInstance(id.invoke(value), hash.invoke(value), status.invoke(value))
        handle.invoke(handler.invoke(player), response)
    }
}
