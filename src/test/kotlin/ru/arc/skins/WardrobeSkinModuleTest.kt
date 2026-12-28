package ru.arc.skins

import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ServerConnection
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Optional
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WardrobeSkinModuleTest : StringSpec({
    val nonce = UUID(1, 2)
    fun payload(action: String, value: String): ByteArray = ByteArrayOutputStream().also {
        DataOutputStream(it).apply { writeLong(1); writeLong(2); writeUTF(action); writeUTF(value) }
    }.toByteArray()

    "only exact preset IDs, nicks, direct public HTTPS PNGs and an empty clear value are admitted" {
        fun valid(action: String, value: String) = SkinRequest.decode(payload(action, value))!!.invalid() == null
        listOf("knight", "mc-cat", "old-wizard", "sandwich").forEach { valid("PRESET", it) shouldBe true }
        valid("PRESET", "sr-recommendation-knight") shouldBe false
        valid("PRESET", "rc-cabinet-1234") shouldBe false
        valid("NICKNAME", "Alex_23") shouldBe true
        valid("NICKNAME", "abc def") shouldBe false
        valid("CLEAR", "") shouldBe true
        valid("CLEAR", "anotherPlayer") shouldBe false
        valid("UPLOAD", "https://example.org/a.png?x=3") shouldBe true
        listOf("https://127.0.0.1/a.png", "http://example.org/a.png", "https://a.com@b.com/a.png",
            "https://example.org/a.gif", "https://localhost/a.png", "https://a.b/" + "x".repeat(512) + ".png"
        ).forEach { valid("UPLOAD", it) shouldBe false }
        SkinRequest.decode(payload("PRESET", "fox") + 0.toByte()) shouldBe null
        SkinRequest.decode(payload("UNKNOWN", "")) shouldBe null
        SkinRequest.decode(ByteArray(4096)) shouldBe null
    }

    "rejects client and stale connection, enforces permission, serializes and cools down per player" {
        val player = mockk<Player>()
        val connection = mockk<ServerConnection>(relaxed = true)
        val replies = LinkedBlockingQueue<ByteArray>()
        val changes = AtomicInteger()
        val request = SkinRequest(nonce, SkinAction.PRESET, "fox")
        val bytes = payload("PRESET", "fox")
        every { player.uniqueId } returns UUID.randomUUID()
        every { player.isActive } returns true
        every { player.currentServer } returns Optional.of(connection)
        every { player.hasPermission(any()) } returns true
        every { player.hasPermission("skinsrestorer.bypasscooldown") } returns false
        every { connection.player } returns player
        every { connection.serverInfo.name } returns "survival"
        every { connection.sendPluginMessage(CHANNEL, any<ByteArray>()) } answers { replies.add(secondArg()) }
        var now = 0L
        WardrobeSkinListener({ who, received, current ->
            check(who === player && received == request && current())
            changes.incrementAndGet()
            SkinResult.APPLIED
        }, { now }).use { listener ->
            fun send() = listener.onPluginMessage(PluginMessageEvent(connection, player, CHANNEL, bytes))
            fun expect(result: SkinResult) {
                replies.poll(5, TimeUnit.SECONDS)?.toList() shouldBe request.reply(result).toList()
            }
            val forged = PluginMessageEvent(player, connection, CHANNEL, bytes)
            listener.onPluginMessage(forged)
            forged.result.isAllowed shouldBe false
            every { player.currentServer } returns Optional.empty()
            send()
            every { player.currentServer } returns Optional.of(connection)
            every { player.hasPermission("skinsrestorer.command.set") } returns false
            send()
            expect(SkinResult.DENIED)
            every { player.hasPermission("skinsrestorer.command.set") } returns true
            send()
            expect(SkinResult.APPLIED)
            now = TimeUnit.SECONDS.toNanos(29)
            send()
            expect(SkinResult.COOLDOWN)
            now = TimeUnit.SECONDS.toNanos(30)
            send()
            expect(SkinResult.APPLIED)
            changes.get() shouldBe 2
        }
    }
})
