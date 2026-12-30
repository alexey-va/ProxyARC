package ru.arc.ignore

import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.messages.ChannelMessageSource
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier
import com.velocitypowered.api.proxy.player.TabList
import com.velocitypowered.api.proxy.player.TabListEntry
import com.velocitypowered.api.proxy.server.ServerInfo
import com.velocitypowered.api.util.GameProfile
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import ru.arc.core.TestTaskScheduler
import ru.arc.velocity.Velocity
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.util.Optional
import java.util.UUID

class ProxyIgnoresTest : StringSpec({
    "version one has big-endian UUIDs and independent chat and TAB bits" {
        val viewer = UUID.randomUUID()
        val chat = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff")
        val tab = UUID.fromString("ffeeddcc-bbaa-9988-7766-554433221100")
        val both = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef")
        val frame = ("01" + "00112233445566778899aabbccddeeff01" +
            "ffeeddccbbaa9988776655443322110002" + "0123456789abcdef0123456789abcdef03").hexToByteArray()
        val snapshot = checkNotNull(ProxyIgnores.decode(frame, viewer))
        snapshot.chat shouldBe setOf(chat, both)
        snapshot.tab shouldBe setOf(tab, both)
        ProxyIgnores.decode(byteArrayOf(1), viewer)?.chat shouldBe emptySet()
        ProxyIgnores.decode(byteArrayOf(1), viewer)?.tab shouldBe emptySet()
    }

    "a malformed or ambiguous frame never clears or partially replaces the last accepted snapshot" {
        Fixture().use { f ->
            f.send(f.authorId to 1)
            val other = UUID.randomUUID()
            val invalid = listOf(
                byteArrayOf(), byteArrayOf(2), frame(other to 1).dropLast(1).toByteArray(),
                frame(other to 1) + 1.toByte(), frame(f.viewer.uniqueId to 3),
                frame(other to 1, other to 2), frame(other to 1, f.authorId to 0),
                frame(other to 4), frame(other to 255), frame(ALL to 1), frame(ALL to 2),
                frame(ALL to 3, other to 1), frame(other to 2, ALL to 3),
                ByteArray(1_048_578).apply { this[0] = 1 },
            )
            invalid.forEach { payload ->
                f.event(payload).result.isAllowed shouldBe false
                ProxyIgnores.ignores(f.viewer, f.authorId) shouldBe true
                ProxyIgnores.ignores(f.viewer, other) shouldBe false
                f.clock.timerCount() shouldBe 0
            }
            ProxyIgnores.diagnostics() shouldContain "rejected=${invalid.size} "
        }
    }

    "the current backend must own the live carrier and all other ignore messages are consumed" {
        Fixture().use { f ->
            val payload = frame(f.authorId to 3)
            f.event(payload, channel = MinecraftChannelIdentifier.from("other:message")).result.isAllowed shouldBe true
            f.event(payload, source = f.viewer).result.isAllowed shouldBe false
            f.event(payload, target = f.author).result.isAllowed shouldBe false
            val old = f.connection
            f.connect("other")
            f.event(payload).result.isAllowed shouldBe false
            f.connect("spawn")
            f.event(payload, source = old).result.isAllowed shouldBe false
            every { f.viewer.isActive } returns false
            f.event(payload)
            every { f.viewer.isActive } returns true
            f.online.remove(f.viewer.uniqueId)
            f.event(payload)
            ProxyIgnores.ignores(f.viewer, f.authorId) shouldBe false
            f.clock.timerCount() shouldBe 0
        }
    }

    "chat is one-way, leaves system messages alone and needs no TAB work" {
        Fixture().use { f ->
            val chat = Component.text("hello")
            val system = Component.text("maintenance")
            val players = listOf(f.viewer, f.author)
            f.send(f.authorId to 1)
            Velocity.sendMessageToPlayers(players, f.authorId) { chat } shouldBe 1
            verify(exactly = 0) { f.viewer.sendMessage(chat) }
            verify(exactly = 1) { f.author.sendMessage(chat) }
            Velocity.sendMessageToPlayers(players, f.viewer.uniqueId) { chat } shouldBe 2
            Velocity.sendMessageToPlayers(players, system) shouldBe 2
            verify(exactly = 1) { f.viewer.sendMessage(system) }
            verify(exactly = 0) { f.viewer.tabList }
            f.clock.timerCount() shouldBe 0
            f.send()
            Velocity.sendMessageToPlayers(players, f.authorId) { chat } shouldBe 2
            ProxyIgnores.diagnostics() shouldContain "viewers=0 "
        }
    }

    "TAB-only, both and chat-only replace each other without duplicate writes or idle timers" {
        Fixture().use { f ->
            val entry = f.add(f.authorId)
            f.send(f.authorId to 2)
            entry.isListed shouldBe false
            ProxyIgnores.diagnostics() shouldContain "viewers=1 chat=0 tab=1 unlisted=1 "
            ProxyIgnores.ignores(f.viewer, f.authorId) shouldBe false
            f.send(f.authorId to 3)
            ProxyIgnores.ignores(f.viewer, f.authorId) shouldBe true
            f.clock.tick(15)
            ProxyIgnores.diagnostics() shouldContain "viewers=1 chat=1 tab=1 unlisted=1 "
            verify(exactly = 1) { entry.setListed(false) }
            f.clock.timerCount() shouldBe 1
            f.send(f.authorId to 1)
            entry.isListed shouldBe true
            ProxyIgnores.diagnostics() shouldContain "viewers=1 chat=1 tab=0 unlisted=0 "
            ProxyIgnores.ignores(f.viewer, f.authorId) shouldBe true
            f.clock.timerCount() shouldBe 0
        }
    }

    "ignore all excludes the viewer and synthetic profiles and never claims an already unlisted entry" {
        Fixture().use { f ->
            val self = f.add(f.viewer.uniqueId)
            val synthetic = f.add(UUID.randomUUID())
            val vanished = f.add(f.authorId, listed = false)
            val visible = f.add(f.player().uniqueId)
            f.send(ALL to 3)
            ProxyIgnores.ignoresEveryone(f.viewer) shouldBe true
            visible.isListed shouldBe false
            ProxyIgnores.ignores(f.viewer, f.viewer.uniqueId) shouldBe false
            ProxyIgnores.ignores(f.viewer, UUID.randomUUID()) shouldBe true
            f.send()
            ProxyIgnores.ignoresEveryone(f.viewer) shouldBe false
            visible.isListed shouldBe true
            verify(exactly = 0) { self.setListed(any()) }
            verify(exactly = 0) { synthetic.setListed(any()) }
            verify(exactly = 0) { vanished.setListed(any()) }
        }
    }

    "late, relisted and replaced TAB profiles are hidden again and a vanished profile is never resurrected" {
        Fixture().use { f ->
            f.send(f.authorId to 2)
            val initial = f.add(f.authorId)
            f.clock.tick(5)
            initial.isListed shouldBe false
            initial.setListed(true)
            f.clock.tick(5)
            initial.isListed shouldBe false
            val replacement = f.add(f.authorId)
            f.clock.tick(5)
            replacement.isListed shouldBe false
            f.entries.remove(f.authorId)
            f.send()
            verify(exactly = 0) { replacement.setListed(true) }
            verify(exactly = 0) { f.tab.addEntry(any()) }
            verify(exactly = 0) { f.tab.removeEntry(any()) }

            f.send(f.authorId to 2)
            val remote = f.add(f.authorId)
            f.clock.tick(5)
            remote.isListed shouldBe false
            val vanished = f.add(f.authorId, listed = false)
            f.send()
            verify(exactly = 0) { vanished.setListed(any()) }
            verify(exactly = 0) { remote.setListed(true) }
        }
    }

    "an explicit remote profile is filtered even when the offline target list exceeds local online count" {
        Fixture().use { f ->
            val remoteId = UUID.randomUUID()
            val remote = f.add(remoteId)
            f.send(UUID.randomUUID() to 2, remoteId to 2, UUID.randomUUID() to 2)
            remote.isListed shouldBe false
            ProxyIgnores.close()
            remote.isListed shouldBe true
            f.clock.timerCount() shouldBe 0
            f.event(frame(remoteId to 3)).result.isAllowed shouldBe false
            ProxyIgnores.ignores(f.viewer, remoteId) shouldBe false
        }
    }

    "a transfer preserves the last selection until the new backend sends its first snapshot" {
        Fixture().use { f ->
            val old = f.connection
            f.send(f.authorId to 1)
            f.connect("survival")
            f.event(frame(), source = old)
            ProxyIgnores.ignores(f.viewer, f.authorId) shouldBe true
            val entry = f.add(f.authorId)
            f.send(f.authorId to 2)
            ProxyIgnores.ignores(f.viewer, f.authorId) shouldBe false
            entry.isListed shouldBe false
            f.connect("parkour")
            f.send()
            entry.isListed shouldBe true
            f.clock.timerCount() shouldBe 0
        }
    }

    "a failed restore is retried and stops polling once only chat is ignored" {
        Fixture().use { f ->
            val entry = f.add(f.authorId)
            f.send(f.authorId to 3)
            every { f.tab.getEntry(f.authorId) } throws IllegalStateException("TAB reload") andThen Optional.of(entry)
            f.send(f.authorId to 1)
            ProxyIgnores.ignores(f.viewer, f.authorId) shouldBe true
            ProxyIgnores.diagnostics() shouldContain "errors=1"
            ProxyIgnores.diagnostics() shouldContain "tab=0 unlisted=1 "
            f.clock.timerCount() shouldBe 1
            f.clock.tick(5)
            entry.isListed shouldBe true
            ProxyIgnores.diagnostics() shouldContain "tab=0 unlisted=0 "
            f.clock.timerCount() shouldBe 0
        }
    }

    "a disappeared viewer is retired even when the disconnect event is late" {
        Fixture().use { f ->
            val entry = f.add(f.authorId)
            f.send(f.authorId to 3)
            f.online.remove(f.viewer.uniqueId)
            f.clock.tick(5)
            ProxyIgnores.diagnostics() shouldContain "viewers=0 chat=0 tab=0 unlisted=0 "
            ProxyIgnores.ignores(f.viewer, f.authorId) shouldBe false
            f.clock.timerCount() shouldBe 0
            verify(exactly = 0) { entry.setListed(true) }
        }
    }

    "a new login never inherits an old snapshot and late disconnect cannot retire its replacement" {
        Fixture().use { f ->
            f.send(f.authorId to 3)
            val previous = f.viewer
            val old = f.connection
            f.viewer = f.player(previous.uniqueId)
            f.connect("spawn")
            ProxyIgnores.ignores(f.viewer, f.authorId) shouldBe false
            f.send(f.authorId to 3)
            f.event(frame(), source = old, target = previous)
            f.quit(previous)
            ProxyIgnores.diagnostics() shouldContain "viewers=1 chat=1 tab=1 unlisted=0 "
            ProxyIgnores.ignores(f.viewer, f.authorId) shouldBe true
            f.quit(f.viewer)
            ProxyIgnores.diagnostics() shouldContain "viewers=0 chat=0 tab=0 unlisted=0 "
            ProxyIgnores.ignores(f.viewer, f.authorId) shouldBe false
            f.clock.timerCount() shouldBe 0
        }
    }

    "removing a viewer keeps the refresh alive for the remaining hidden profiles" {
        Fixture().use { f ->
            f.add(f.authorId)
            f.send(f.authorId to 3)
            val first = f.viewer
            f.viewer = f.player()
            f.connect("spawn")
            f.add(first.uniqueId)
            f.send(first.uniqueId to 2)
            ProxyIgnores.diagnostics() shouldContain "viewers=2 chat=1 tab=2 unlisted=2 "
            f.quit(first)
            ProxyIgnores.diagnostics() shouldContain "viewers=1 chat=0 tab=1 unlisted=1 "
            f.clock.timerCount() shouldBe 1
            f.send()
            f.clock.timerCount() shouldBe 0
            ProxyIgnores.diagnostics() shouldContain "viewers=0 chat=0 tab=0 unlisted=0 "
        }
    }
})

private val ALL = UUID(-1L, -1L)

private fun frame(vararg targets: Pair<UUID, Int>): ByteArray = ByteArrayOutputStream().also { bytes ->
    DataOutputStream(bytes).use { output ->
        output.writeByte(1)
        for ((target, mask) in targets) {
            output.writeLong(target.mostSignificantBits)
            output.writeLong(target.leastSignificantBits)
            output.writeByte(mask)
        }
    }
}.toByteArray()

private class Fixture : AutoCloseable {
    val clock = TestTaskScheduler()
    val tab = mockk<TabList>()
    val entries = mutableMapOf<UUID, TabListEntry>()
    val online = mutableMapOf<UUID, Player>()
    var viewer = player()
    val author = player()
    val authorId = author.uniqueId
    lateinit var connection: ServerConnection

    init {
        val proxy = mockk<ProxyServer>()
        every { proxy.getPlayer(any<UUID>()) } answers { Optional.ofNullable(online[firstArg<UUID>()]) }
        every { proxy.allPlayers } answers { online.values }
        every { proxy.playerCount } answers { online.size }
        every { tab.getEntry(any()) } answers { Optional.ofNullable(entries[firstArg<UUID>()]) }
        every { tab.entries } answers { entries.values }
        connect("spawn")
        ProxyIgnores.start(proxy, clock)
    }

    fun player(id: UUID = UUID.randomUUID()): Player {
        val player = mockk<Player>(relaxed = true)
        every { player.uniqueId } returns id
        every { player.isActive } returns true
        every { player.tabList } returns tab
        online[id] = player
        return player
    }

    fun connect(name: String) {
        connection = mockk()
        every { connection.player } returns viewer
        every { connection.serverInfo } returns ServerInfo(name, InetSocketAddress("127.0.0.1", 25565))
        every { viewer.currentServer } returns Optional.of(connection)
    }

    fun add(id: UUID, listed: Boolean = true): TabListEntry {
        val entry = mockk<TabListEntry>()
        var visible = listed
        every { entry.profile } returns GameProfile(id, "Profile", emptyList())
        every { entry.isListed } answers { visible }
        every { entry.setListed(any()) } answers {
            visible = firstArg()
            entry
        }
        entries[id] = entry
        return entry
    }

    fun send(vararg targets: Pair<UUID, Int>) = event(frame(*targets))

    fun event(
        payload: ByteArray,
        source: ChannelMessageSource = connection,
        target: Player = viewer,
        channel: MinecraftChannelIdentifier = ProxyIgnores.channel,
    ): PluginMessageEvent = PluginMessageEvent(source, target, channel, payload).also(ProxyIgnores::onPluginMessage)

    fun quit(player: Player) {
        val event = mockk<DisconnectEvent>()
        every { event.player } returns player
        ProxyIgnores.onDisconnect(event)
    }

    override fun close() = ProxyIgnores.close()
}
