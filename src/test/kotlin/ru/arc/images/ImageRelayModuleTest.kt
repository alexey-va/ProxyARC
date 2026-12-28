package ru.arc.images

import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ServerConnection
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Optional
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ImageRelayModuleTest : StringSpec({
    "only current authorized Paper connections can request bytes, framed to the original nonce" {
        val player = mockk<Player>()
        val server = mockk<ServerConnection>(relaxed = true)
        val replies = LinkedBlockingQueue<ByteArray>()
        val calls = AtomicInteger()
        val url = "https://example.org/a.png"
        val payload = ByteArrayOutputStream().also {
            DataOutputStream(it).apply { writeLong(1); writeLong(2); writeUTF(url) }
        }.toByteArray()
        every { player.uniqueId } returns UUID.randomUUID()
        every { player.isActive } returns true
        every { player.currentServer } returns Optional.of(server)
        every { player.hasPermission(any()) } returns false
        every { server.player } returns player
        every { server.serverInfo.name } returns "survival"
        every { server.sendPluginMessage(IMAGE_CHANNEL, any<ByteArray>()) } answers { replies.add(secondArg()) }
        val data = ByteArray(28673) { it.toByte() }
        ImageRelayListener { value, max ->
            check(value == url && max == 5242880)
            if (calls.incrementAndGet() == 1) throw IOException()
            data
        }.use { listener ->
            fun send(bytes: ByteArray = payload) =
                listener.onPluginMessage(PluginMessageEvent(server, player, IMAGE_CHANNEL, bytes))
            fun expect(total: Int, offset: Int, size: Int) {
                val packet = ByteBuffer.wrap(checkNotNull(replies.poll(5, TimeUnit.SECONDS)))
                packet.long shouldBe 1L
                packet.long shouldBe 2L
                packet.int shouldBe total
                packet.int shouldBe offset
                packet.remaining() shouldBe size
                repeat(size) { packet.get() shouldBe data[offset + it] }
            }
            val forged = PluginMessageEvent(player, server, IMAGE_CHANNEL, payload)
            listener.onPluginMessage(forged)
            forged.result.isAllowed shouldBe false
            every { player.currentServer } returns Optional.empty()
            send()
            every { player.currentServer } returns Optional.of(server)
            send(payload + 0.toByte())
            send()
            expect(-1, 0, 0)
            calls.get() shouldBe 0
            every { player.hasPermission("yamipa.command.download") } returns true
            send()
            expect(-1, 0, 0)
            send()
            expect(data.size, 0, 28672)
            expect(data.size, 28672, 1)
            calls.get() shouldBe 2
        }
    }
})
