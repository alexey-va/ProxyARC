package ru.arc.ambient

import com.velocitypowered.api.event.player.ServerPostConnectEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.player.PlayerSettings
import com.velocitypowered.api.proxy.player.TabList
import com.velocitypowered.api.proxy.player.TabListEntry
import com.velocitypowered.api.proxy.server.ServerInfo
import com.velocitypowered.api.util.GameProfile
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import ru.arc.config.ProxyConfigs
import ru.arc.core.Tasks
import ru.arc.core.TestTaskScheduler
import ru.arc.events.ArcEventsChatIsolation
import ru.arc.util.TextUtils
import ru.arc.velocity.Velocity
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Optional
import java.util.UUID

class AmbientBotsTest : FreeSpec({
    "the actual TAB entry uses the rank badge below player teams and is removed on shutdown" {
        Fixture().use { f ->
            val viewer = f.join("spawn")
            val real = viewer.addReal("GuestPlayer")
            f.advance(1)
            verify(exactly = 1) { viewer.tab.buildEntry(f.bot.profile, f.bot.tabName, any(), 0, null, true, -8, any()) }
            f.bots.close()
            viewer.entries.keys shouldBe setOf(real)
            f.bots.listed.isEmpty() shouldBe true
            f.advance(180)
            viewer.messages.isEmpty() shouldBe true
        }
    }

    "muting skips both singles and scripted replies and leaves transfer repairs active" {
        for (settings in listOf(testSettings(testCharacter()), conversationSettings())) {
            Fixture(settings.copy(chatEnabled = false)).use { f ->
                val viewer = f.join("spawn")
                f.advance(90)
                viewer.entries.keys shouldBe settings.characters.map { it.id }.toSet()
                viewer.entries.clear()
                viewer.connect("survival")
                f.bots.refreshTab(viewer.player)
                viewer.entries.keys shouldBe settings.characters.map { it.id }.toSet()
                f.advance(120)
                viewer.messages.isEmpty() shouldBe true
                f.bots.diagnostics() shouldContain "chat=off"
                f.bots.diagnostics() shouldContain "deliveries=0 errors=0"
            }
        }
    }

    "a replacement runtime respects quiet time even when the first opening comes sooner" {
        Fixture(testSettings(testCharacter()).copy(quietSeconds = 90)).use { f ->
            val viewer = f.join("spawn")
            f.advance(61)
            viewer.messages.size shouldBe 0
            f.advance(60)
            viewer.messages.size shouldBe 1
        }
    }

    "the server list has the cast before anyone joins and the first viewer starts a fresh chat interval" {
        Fixture().use { f ->
            f.advance(116)
            f.bots.listed shouldBe listOf(f.bot)
            f.online.isEmpty() shouldBe true
            val viewer = f.join("spawn")
            f.advance(60)
            viewer.messages.size shouldBe 0
            viewer.entries.keys shouldBe setOf(f.bot.id)
            f.advance(5)
            viewer.messages.size shouldBe 1
            f.bots.close()
            f.bots.listed.isEmpty() shouldBe true
        }
    }

    "only eligible viewers see rows, messages go directly to chat, and real activity skips an entire turn" {
        Fixture().use { f ->
            val a = f.join("spawn")
            val b = f.join("survival")
            val other = f.join("parkour")
            f.advance(1)
            a.entries.keys shouldBe setOf(f.bot.id)
            b.entries.keys shouldBe setOf(f.bot.id)
            other.entries.isEmpty() shouldBe true
            f.advance(55)
            f.bots.noteChat()
            f.advance(5)
            a.messages.size shouldBe 0
            f.advance(60)
            a.messages.size shouldBe 1
            a.messages.single().startsWith("\uE514 \uE5A2 TestKedr ") shouldBe true
            b.messages shouldBe a.messages
            other.messages.size shouldBe 0
            f.online.size shouldBe 3
            verify(exactly = 1) { a.tab.addEntry(any()) }
            b.chatMode = PlayerSettings.ChatMode.COMMANDS_ONLY
            f.advance(60)
            a.messages.size shouldBe 2
            b.messages.size shouldBe 1
            b.entries.size shouldBe 1
        }
    }

    "a reply only reaches viewers who saw the preceding lines on this connection with both bots listed" {
        Fixture(conversationSettings()).use { f ->
            val viewer = f.join("spawn")
            val transfer = f.join("survival")
            val hidden = f.join("spawn")
            hidden.chatMode = PlayerSettings.ChatMode.HIDDEN
            val crowded = f.join("spawn")
            repeat(79) { crowded.addReal("real$it") }
            f.advance(61)
            viewer.messages shouldBe listOf("\uE514 \uE5A2 TestKedr начало")
            transfer.messages shouldBe viewer.messages
            f.bots.diagnostics() shouldContain "fullTabs=3 dialogues=1"
            val late = f.join("survival")
            transfer.connect("spawn")
            hidden.chatMode = PlayerSettings.ChatMode.SHOWN
            crowded.entries.clear()
            f.advance(45)
            viewer.messages shouldBe listOf(
                "\uE514 \uE5A2 TestKedr начало", "\uE514 \uE5A5 TestOak ответ", "\uE514 \uE5A2 TestKedr конец",
            )
            transfer.messages.size shouldBe 1
            listOf(hidden, crowded, late).forEach { it.messages.size shouldBe 0 }
        }
    }

    "consecutive replies preserve the exact configured wording for every viewer" {
        val settings = conversationSettings()
        val script = settings.dialogues.single().map { it.copy(text = "бля, ${it.text}") }
        Fixture(settings.copy(dialogues = listOf(script))).use { f ->
            val first = f.join("spawn")
            val second = f.join("survival")
            f.advance(105)
            first.messages shouldBe listOf(
                "\uE514 \uE5A2 TestKedr бля, начало",
                "\uE514 \uE5A5 TestOak бля, ответ",
                "\uE514 \uE5A2 TestKedr бля, конец",
            )
            second.messages shouldBe first.messages
        }
    }

    "real chat between lines cancels every remaining reply even after the quiet period" {
        Fixture(conversationSettings()).use { f ->
            val viewer = f.join("survival")
            f.advance(62)
            f.bots.noteChat()
            f.advance(45)
            viewer.messages shouldBe listOf("\uE514 \uE5A2 TestKedr начало")
        }
    }

    "post-connect restores just the arriving viewer before the next timer tick" {
        Fixture().use { f ->
            val first = f.join("spawn")
            val real = first.addReal("Alice")
            f.bots.refreshTab(first.player)
            first.entries.keys shouldBe setOf(real, f.bot.id)
            val second = f.join("survival")
            f.bots.refreshTab(second.player)
            f.advance(1)
            first.entries.remove(f.bot.id)
            first.connect("survival")
            f.bots.refreshTab(first.player)
            first.entries.keys shouldBe setOf(real, f.bot.id)
            f.bots.refreshTab(first.player)
            verify(exactly = 2) { first.tab.addEntry(any()) }
            verify(exactly = 1) { second.tab.addEntry(any()) }
            f.bots.diagnostics() shouldContain "fullTabs=2"
            first.connect("parkour")
            f.bots.refreshTab(first.player)
            first.entries.keys shouldBe setOf(real)
            first.connect("spawn")
            f.bots.refreshTab(first.player)
            first.entries.keys shouldBe setOf(real, f.bot.id)
            first.messages.isEmpty() shouldBe true
            f.clock.timerCount() shouldBe 1
        }
    }

    "a new backend reissues retained rows once and leaves replacement rows alone" {
        Fixture().use { f ->
            val viewer = f.join("spawn")
            f.advance(1)
            val previous = viewer.entries.getValue(f.bot.id)
            viewer.connect("survival")
            f.bots.refreshTab(viewer.player)
            (viewer.entries.getValue(f.bot.id) === previous) shouldBe false
            f.advance(5)
            verify(exactly = 2) { viewer.tab.addEntry(any()) }
            viewer.addReal("Replacement", f.bot.id)
            viewer.connect("spawn")
            f.bots.refreshTab(viewer.player)
            viewer.entries.getValue(f.bot.id).profile.name shouldBe "Replacement"
            verify(exactly = 1) { viewer.tab.removeEntry(f.bot.id) }
        }
    }

    "late callbacks, a real name collision and a stopped module cannot create stale rows" {
        Fixture().use { f ->
            val former = f.join("spawn")
            f.advance(1)
            val replacement = Viewer("GuestNew", "survival")
            every { replacement.player.uniqueId } returns former.player.uniqueId
            f.online[former.player.uniqueId] = replacement.player
            f.bots.refreshTab(replacement.player)
            former.entries.clear()
            f.bots.refreshTab(former.player)
            former.entries.isEmpty() shouldBe true
            replacement.entries.keys shouldBe setOf(f.bot.id)
            f.join("parkour", "testKEDR")
            replacement.connect("spawn")
            f.bots.refreshTab(replacement.player)
            replacement.entries.isEmpty() shouldBe true
            f.bots.close()
            f.bots.refreshTab(replacement.player)
            f.bots.listed.isEmpty() shouldBe true
            f.clock.timerCount() shouldBe 0
        }
    }

    "transfers, TAB refresh and closing remove only owned rows, never replacements" {
        Fixture().use { f ->
            val viewer = f.join("spawn")
            val real = viewer.addReal("Alice")
            f.advance(1)
            viewer.entries.size shouldBe 2
            viewer.entries.remove(f.bot.id)
            f.advance(5)
            viewer.entries.size shouldBe 2
            viewer.connect("parkour")
            f.advance(5)
            viewer.entries.keys shouldBe setOf(real)
            viewer.connect("survival")
            f.advance(5)
            viewer.entries.size shouldBe 2
            viewer.addReal("Replacement", f.bot.id)
            f.bots.close()
            viewer.entries.keys shouldBe setOf(real, f.bot.id)
            f.clock.timerCount() shouldBe 0
            f.advance(120)
            viewer.messages.size shouldBe 0
        }
    }

    "closing checks ownership again after a transient removal failure and keeps other viewers clean" {
        Fixture().use { f ->
            val viewer = f.join("spawn")
            val other = f.join("survival")
            f.advance(1)
            var attempts = 0
            every { viewer.tab.removeEntry(f.bot.id) } answers {
                if (++attempts == 1) throw IllegalStateException("TAB transition")
                Optional.ofNullable(viewer.entries.remove(f.bot.id))
            }
            f.bots.close()
            attempts shouldBe 2
            other.entries.isEmpty() shouldBe true
            viewer.entries.isEmpty() shouldBe true
            f.clock.timerCount() shouldBe 0
        }
    }

    "a persistent cleanup failure is reported, and a later close can finish without removing a replacement" {
        Fixture().use { f ->
            val viewer = f.join("spawn")
            val other = f.join("spawn")
            f.advance(1)
            every { viewer.tab.removeEntry(f.bot.id) } throws IllegalStateException("TAB down")
            shouldThrow<IllegalStateException> { f.bots.close() }
            f.bots.diagnostics() shouldContain "ambientBots=cleanup"
            f.clock.timerCount() shouldBe 0
            other.entries.isEmpty() shouldBe true
            viewer.addReal("NewOwner", f.bot.id)
            f.bots.close()
            viewer.entries.keys shouldBe setOf(f.bot.id)
            verify(exactly = 2) { viewer.tab.removeEntry(f.bot.id) }
        }
    }

    "a matching real nickname, a full tab or an isolated event preempts both speech and rows" {
        Fixture().use { f ->
            val viewer = f.join("spawn")
            f.advance(1)
            val player = f.join("parkour", "testKEDR")
            f.advance(60)
            viewer.entries.isEmpty() shouldBe true
            viewer.messages.size shouldBe 0
            f.online.remove(player.player.uniqueId)
            val remote = viewer.addReal("TestKedr")
            f.advance(5)
            viewer.entries.keys shouldBe setOf(remote)
            viewer.entries.clear()
            repeat(80) { viewer.addReal("real$it") }
            f.advance(60)
            viewer.entries.size shouldBe 80
            viewer.messages.size shouldBe 0
            viewer.entries.clear()
            f.advance(5)
            viewer.entries.size shouldBe 1
            val isolation = mockk<ArcEventsChatIsolation>()
            every { isolation.isIsolated(viewer.player) } returns true
            Velocity.eventsChatIsolation = isolation
            f.advance(60)
            viewer.entries.isEmpty() shouldBe true
            viewer.messages.size shouldBe 0
        }
    }

    "a broken tab cannot take down other viewers and recovers on the next refresh" {
        Fixture().use { f ->
            val broken = f.join("spawn")
            val good = f.join("spawn")
            every { broken.tab.entries } throws IllegalStateException("tab unavailable")
            f.advance(1)
            f.advance(60)
            good.messages.size shouldBe 1
            broken.messages.isEmpty() shouldBe true
            f.bots.diagnostics() shouldContain "errors=13"
            every { broken.tab.entries } answers { broken.entries.values }
            f.advance(60)
            broken.messages.size shouldBe 1
            good.messages.size shouldBe 2
        }
    }

    "runtime reload starts from off, replaces a single timer, and fails closed on a malformed interval" {
        val root = Files.createTempDirectory("ambient-reload")
        val previousRoot = Velocity.dataFolder
        val previousProxy = Velocity.proxyServer
        val server = mockk<ProxyServer>()
        val clock = TestTaskScheduler()
        val viewer = Viewer("Guest", "spawn")
        every { server.allPlayers } returns listOf(viewer.player)
        every { server.getPlayer(viewer.player.uniqueId) } returns Optional.of(viewer.player)
        Tasks.withScheduler(clock) {
            try {
                Velocity.dataFolder = root
                Velocity.proxyServer = server
                AmbientBotsModule.init()
                AmbientBotsModule.onServerPostConnect(ServerPostConnectEvent(viewer.player, null))
                viewer.entries.isEmpty() shouldBe true
                clock.timerCount() shouldBe 0
                val config = ProxyConfigs.module(root, "ambient-bots.yml")
                config.setBoolean("enabled", true)
                config.setBoolean("chat-enabled", true)
                AmbientBotsModule.reload()
                AmbientBotsModule.diagnostics() shouldContain "chat=on"
                AmbientBotsModule.onServerPostConnect(ServerPostConnectEvent(viewer.player, null))
                (viewer.entries.size in 2..4) shouldBe true
                val joined = viewer.entries.keys.toSet()
                viewer.entries.clear()
                viewer.connect("survival")
                AmbientBotsModule.onServerPostConnect(ServerPostConnectEvent(viewer.player, mockk()))
                viewer.entries.keys shouldBe joined
                AmbientBotsModule.diagnostics() shouldContain "postConnectTabs=2"
                clock.advanceMs(1000)
                (viewer.entries.size in 2..4) shouldBe true
                config.setBoolean("chat-enabled", false)
                AmbientBotsModule.reload()
                AmbientBotsModule.diagnostics() shouldContain "chat=off"
                clock.timerCount() shouldBe 1
                clock.advanceMs(1000)
                (viewer.entries.size in 2..4) shouldBe true
                config.setStructured("chat-minutes", listOf(0, 0))
                shouldThrow<IllegalArgumentException> { AmbientBotsModule.reload() }
                AmbientBotsModule.diagnostics() shouldContain "off invalidConfig=true"
                viewer.entries.size shouldBe 0
                clock.timerCount() shouldBe 0
                config.setBoolean("enabled", false)
                AmbientBotsModule.reload()
                AmbientBotsModule.diagnostics() shouldContain "off invalidConfig=false"
            } finally {
                AmbientBotsModule.shutdown()
                Velocity.proxyServer = previousProxy
                Velocity.dataFolder = previousRoot
                root.toFile().deleteRecursively()
            }
        }
    }
})

private class Fixture(settings: AmbientSettings = testSettings(testCharacter())) : AutoCloseable {
    private val proxy = mockk<ProxyServer>()
    val clock = TestTaskScheduler()
    val bot = settings.characters.first()
    val online = mutableMapOf<UUID, Player>()
    private var now = 0L
    private val oldIsolation = Velocity.eventsChatIsolation
    val bots = AmbientBots(proxy, settings) { now }

    init {
        every { proxy.getPlayer(any<UUID>()) } answers { Optional.ofNullable(online[firstArg<UUID>()]) }
        every { proxy.allPlayers } answers { online.values }
        bots.start(clock)
    }

    fun join(server: String, name: String = "Guest${online.size}") = Viewer(name, server).also {
        online[it.player.uniqueId] = it.player
    }

    fun advance(seconds: Int) {
        repeat(seconds) {
            now++
            clock.advanceMs(1000)
        }
    }

    override fun close() {
        bots.close()
        Velocity.eventsChatIsolation = oldIsolation
    }
}

private class Viewer(name: String, backend: String) {
    val player = mockk<Player>()
    val tab = mockk<TabList>()
    val entries = mutableMapOf<UUID, TabListEntry>()
    val messages = mutableListOf<String>()
    var chatMode = PlayerSettings.ChatMode.SHOWN

    init {
        every { player.isActive } returns true
        every { player.username } returns name
        every { player.uniqueId } returns UUID.randomUUID()
        every { player.playerSettings.chatMode } answers { chatMode }
        every { player.tabList } returns tab
        every { player.sendMessage(any<Component>()) } answers { messages.add(TextUtils.plain(firstArg<Component>())) }
        every { tab.entries } answers { entries.values }
        every { tab.getEntry(any()) } answers { Optional.ofNullable(entries[firstArg<UUID>()]) }
        every { tab.containsEntry(any()) } answers { firstArg<UUID>() in entries }
        every { tab.removeEntry(any()) } answers { Optional.ofNullable(entries.remove(firstArg<UUID>())) }
        every { tab.buildEntry(any(), any(), any(), any(), null, true, any(), any()) } answers { entry(firstArg()) }
        every { tab.addEntry(any()) } answers {
            val row = firstArg<TabListEntry>()
            check(entries.putIfAbsent(row.profile.id, row) == null)
        }
        connect(backend)
    }

    fun connect(server: String) {
        val connection = mockk<ServerConnection>()
        every { connection.serverInfo } returns ServerInfo(server, InetSocketAddress("127.0.0.1", 25565))
        every { player.currentServer } returns Optional.of(connection)
    }

    private fun entry(profile: GameProfile): TabListEntry {
        val row = mockk<TabListEntry>()
        every { row.profile } returns profile
        every { row.isListed } returns true
        return row
    }

    fun addReal(name: String, id: UUID = UUID.randomUUID()): UUID {
        entries[id] = entry(GameProfile(id, name, emptyList()))
        return id
    }
}
