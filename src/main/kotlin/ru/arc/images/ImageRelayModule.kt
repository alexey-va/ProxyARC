package ru.arc.images

import com.velocitypowered.api.event.PostOrder
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.PluginModule
import ru.arc.velocity.Velocity
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal val IMAGE_CHANNEL = MinecraftChannelIdentifier.from("arc:yamipa_image_v1")
private const val MAX_IMAGE = 5 * 1024 * 1024
private const val CHUNK = 28 * 1024

internal object ImageRelayModule : PluginModule {
    override val name = "YamipaImages"
    override val priority = 88
    private var listener: ImageRelayListener? = null

    override fun init() {
        val server = Velocity.requireProxyServer()
        val created = ImageRelayListener()
        server.channelRegistrar.register(IMAGE_CHANNEL)
        server.eventManager.register(Velocity.requirePlugin(), created)
        listener = created
    }

    override fun reload() = Unit

    override fun shutdown() {
        listener?.let {
            it.close()
            Velocity.proxyServer?.eventManager?.unregisterListener(Velocity.plugin, it)
            Velocity.proxyServer?.channelRegistrar?.unregister(IMAGE_CHANNEL)
        }
        listener = null
    }
}

/** Paper checks image quotas and decodes the result. The game client never supplies relay requests. */
internal class ImageRelayListener(
    private val fetch: (String, Int) -> ByteArray = PublicImageFetch::fetch,
) : AutoCloseable {
    private val workers = BoundedAsyncExecutor("yamipa-images", threads = 4, capacity = 4)
    private val busy = ConcurrentHashMap.newKeySet<UUID>()
    @Volatile private var closed = false

    @Subscribe(order = PostOrder.FIRST, async = false)
    fun onPluginMessage(event: PluginMessageEvent) {
        if (event.identifier != IMAGE_CHANNEL) return
        event.result = PluginMessageEvent.ForwardResult.handled()
        val source = event.source as? ServerConnection ?: return
        val player = source.player
        if (event.target !== player || source.serverInfo.name !in BACKENDS) return
        fun connected() = !closed && player.isActive && player.currentServer.orElse(null) === source
        if (!connected() || event.data.size !in 19..6162) return
        val input = DataInputStream(event.data.inputStream())
        val id = UUID(input.readLong(), input.readLong())
        val url = try { input.readUTF() } catch (_: IOException) { return }
        if (input.available() != 0 || url.length !in 1..2048) return
        fun header(size: Int, total: Int, offset: Int): ByteBuffer = ByteBuffer.allocate(24 + size)
            .putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).putInt(total).putInt(offset)
        fun reject() {
            if (connected()) source.sendPluginMessage(IMAGE_CHANNEL, header(0, -1, 0).array())
        }
        val uuid = player.uniqueId
        if (!player.hasPermission("yamipa.command.download") && !player.hasPermission("yamipa.download")) return reject()
        if (!busy.add(uuid)) return reject()
        val start = System.nanoTime()
        workers.submit {
            check(connected() && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2))
            val image = fetch(url, MAX_IMAGE)
            check(image.size in 1..MAX_IMAGE)
            for (offset in image.indices step CHUNK) {
                // Pace large transfers on the bounded relay worker, never on a game or network thread.
                if (offset > 0) Thread.sleep(10)
                check(connected() && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(14))
                val size = minOf(CHUNK, image.size - offset)
                val frame = header(size, image.size, offset).put(image, offset, size).array()
                check(source.sendPluginMessage(IMAGE_CHANNEL, frame))
            }
        }.whenComplete { _, failure ->
            busy.remove(uuid)
            if (failure != null) reject()
        }
    }

    override fun close() {
        closed = true
        workers.close()
    }

    private companion object {
        val BACKENDS = setOf("spawn", "survival")
    }
}
