package ru.arc.velocity.listeners

import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent
import com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent.Status
import com.velocitypowered.api.event.player.ServerPostConnectEvent
import com.velocitypowered.api.network.ProtocolVersion
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier
import com.velocitypowered.api.proxy.player.ResourcePackInfo
import com.velocitypowered.api.proxy.player.ResourcePackInfo.Origin
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.slf4j.Logger
import ru.arc.core.TestTaskScheduler
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.Optional
import java.util.UUID

class RequiredResourcePackListenerTest : FreeSpec({
    lateinit var root: Path
    beforeSpec {
        root = Files.createTempDirectory("proxy-required-pack")
        val directory = Files.createDirectory(root.resolve("velocityresourcepacks"))
        Files.writeString(directory.resolve("config.yml"), """
            global:
              pack: classic
              send-delay: 20
            packs:
              classic:
                restricted: false
                variants:
                - version: '778'
                  uuid: $UNIVERSAL
                  url: $UNIVERSAL_URL
                - version: '777'
                  uuid: $NATIVE
                  url: $NATIVE_URL
                  hash: '$LOBBY_HASH'
                - version: '776'
                  uuid: $PACK_26_2
                  url: https://example.org/26.2.zip
                - version: '775'
                  uuid: $PACK_26_1
                  url: https://example.org/26.1.zip
                - version: '774'
                  uuid: $PACK_1_21_11
                  url: https://example.org/1.21.11.zip
                - version: '0'
                  uuid: $UNIVERSAL
                  url: $UNIVERSAL_URL
        """.trimIndent())
    }
    afterSpec { root.toFile().deleteRecursively() }

    "only a matching successful offer exits limbo, with full grace after a slow backend join" {
        val test = PackTest(root)
        val player = test.player()
        val pack = test.lobby(player)
        test.status(player, Status.ACCEPTED, info = pack)
        repeat(4) { test.advance(10_000) }
        test.advance(8_000)
        test.pulses shouldBe 4
        test.status(player, Status.DOWNLOADED, info = pack)
        test.status(player, Status.SUCCESSFUL, info = null)
        test.status(player, Status.SUCCESSFUL, id = UUID.randomUUID(), info = pack)
        val unrelated = offer(NATIVE)
        every { unrelated.hash } returns ByteArray(20)
        test.status(player, Status.SUCCESSFUL, info = unrelated)
        test.entries shouldBe 0
        test.listener.admitted(player) shouldBe false
        test.status(player, Status.SUCCESSFUL, info = pack)
        test.status(player, Status.SUCCESSFUL, info = pack)
        test.listener.abortLobby(player)
        test.entries shouldBe 1
        test.listener.admitted(player) shouldBe true
        test.advance(12_000)
        test.pulses shouldBe 4
        test.scheduler.pendingCount() shouldBe 0
        val spawn = GuardBackend(player)
        test.connect(player)
        test.advance(4_000)
        spawn.query(test)
        spawn.application() shouldBe (60 to false)
        test.advance(1_000)
        spawn.query(test)
        spawn.application() shouldBe (40 to false)
        test.advance(3_000)
        val parkour = GuardBackend(player)
        test.transfer(player)
        parkour.query(test)
        parkour.application() shouldBe (0 to false)
        parkour.move(test)
        parkour.query(test)
        parkour.statuses().last() shouldBe 3
        verify(exactly = 1) { player.sendResourcePackOffer(any()) }
        test.kicks.size shouldBe 0
    }

    "decline, load failure, timeout, lost lobby and shutdown never continue the login queue" {
        for (reason in listOf("decline", "failure", "timeout", "lost", "shutdown")) {
            val test = PackTest(root)
            val player = test.player()
            val pack = test.lobby(player)
            when (reason) {
                "decline" -> test.status(player, Status.DECLINED, info = pack)
                "failure" -> test.status(player, Status.FAILED_DOWNLOAD, info = pack)
                "timeout" -> test.advance(60_001)
                "lost" -> test.listener.abortLobby(player)
                "shutdown" -> test.listener.close()
            }
            test.status(player, Status.SUCCESSFUL, info = pack)
            test.entries shouldBe 0
            test.listener.admitted(player) shouldBe false
            test.kicks.size shouldBe 1
            test.scheduler.pendingCount() shouldBe 0
        }
    }

    "a reconnect with the same UUID must complete its own lobby" {
        val test = PackTest(root)
        val first = test.player()
        val original = test.lobby(first)
        val next = test.player(id = first.uniqueId)
        val second = test.lobby(next)
        test.listener.onDisconnect(DisconnectEvent(first, DisconnectEvent.LoginStatus.CANCELLED_BY_USER_BEFORE_COMPLETE))
        test.status(first, Status.SUCCESSFUL, info = original)
        test.entries shouldBe 0
        test.listener.admitted(next) shouldBe false
        test.status(next, Status.SUCCESSFUL, info = second)
        test.entries shouldBe 1
        test.listener.admitted(next) shouldBe true
    }

    "guard reports the loading and applied transitions only to the backend that subscribed" {
        val test = PackTest(root)
        val player = test.player()
        val spawn = GuardBackend(player)
        // A request can beat the first post-connect event. It must not be queued for a later visit.
        spawn.query(test)
        test.connect(player)
        spawn.replies.size shouldBe 0
        spawn.query(test)
        val first = offer(NATIVE)
        test.status(player, Status.ACCEPTED, info = first)
        test.status(player, Status.DOWNLOADED, info = first)
        test.advance(10_000)
        test.status(player, Status.SUCCESSFUL, info = first)
        test.status(player, Status.SUCCESSFUL, info = first)
        test.status(player, Status.DOWNLOADED, info = first)
        spawn.statuses() shouldBe listOf(1, 1, 2)
        spawn.application() shouldBe (60 to false)

        spawn.move(test)
        test.advance(3_000)
        spawn.query(test)
        spawn.statuses().last() shouldBe 3
        val survival = GuardBackend(player)
        test.transfer(player)
        survival.query(test)
        survival.statuses() shouldBe listOf(3)
        val reload = offer(NATIVE)
        test.status(player, Status.ACCEPTED, info = reload)
        test.status(player, Status.SUCCESSFUL, info = reload)
        survival.statuses() shouldBe listOf(3, 1, 2)
        survival.application() shouldBe (60 to false)
        spawn.statuses() shouldBe listOf(1, 1, 2, 3)
    }

    "transfer keeps the original grace deadline and waits for movement even after 3000 ms" {
        val test = PackTest(root)
        val player = test.player()
        test.connect(player)
        test.status(player, Status.SUCCESSFUL)
        test.advance(2_999)
        val recent = GuardBackend(player)
        recent.query(test)
        recent.statuses() shouldBe listOf(2)
        recent.application() shouldBe (1 to false)
        test.advance(1)
        val next = GuardBackend(player)
        test.transfer(player)
        next.query(test)
        next.statuses() shouldBe listOf(2)
        next.application() shouldBe (0 to false)
        test.advance(90_000)
        next.query(test)
        next.application() shouldBe (0 to false)
        next.move(test)
        next.statuses() shouldBe listOf(2, 2)
        next.query(test)
        next.statuses().last() shouldBe 3
    }

    "movement survives a transfer and remaining ticks round up without restarting the grace window" {
        val test = PackTest(root)
        val player = test.player()
        val spawn = GuardBackend(player)
        test.connect(player)
        spawn.query(test)
        test.status(player, Status.SUCCESSFUL)
        spawn.move(test)
        test.advance(49)
        spawn.query(test)
        spawn.application() shouldBe (60 to true)
        test.advance(1)
        val next = GuardBackend(player)
        test.transfer(player)
        next.query(test)
        next.application() shouldBe (59 to true)
        test.advance(2_949)
        next.query(test)
        next.application() shouldBe (1 to true)
        test.advance(1)
        next.query(test)
        next.statuses() shouldBe listOf(2, 2, 3)
    }

    "an explicit action ends grace immediately across a switch and only for the current offer" {
        val test = PackTest(root)
        val player = test.player()
        val pack = test.lobby(player)
        test.status(player, Status.SUCCESSFUL, info = pack)
        val spawn = GuardBackend(player)
        test.connect(player)
        spawn.query(test)
        spawn.application() shouldBe (60 to false)
        spawn.release(test)
        spawn.move(test)
        test.status(player, Status.SUCCESSFUL, info = pack)
        spawn.statuses() shouldBe listOf(2)
        test.advance(50)
        val next = GuardBackend(player)
        test.transfer(player)
        next.query(test)
        next.statuses() shouldBe listOf(3)

        val reload = offer(NATIVE)
        test.status(player, Status.ACCEPTED, info = reload)
        test.status(player, Status.SUCCESSFUL, info = reload)
        next.statuses() shouldBe listOf(3, 1, 2)
        next.application() shouldBe (60 to false)
        next.release(test)
        next.query(test)
        next.statuses().last() shouldBe 3
    }

    "release requires an applied pack, a current subscription and a matching server frame" {
        val test = PackTest(root)
        val player = test.player()
        val spawn = GuardBackend(player)
        test.connect(player)
        spawn.query(test)
        spawn.release(test)
        test.status(player, Status.SUCCESSFUL)
        spawn.application() shouldBe (60 to false)

        val current = GuardBackend(player)
        test.transfer(player)
        current.release(test)
        current.query(test)
        spawn.release(test)
        current.release(test, spawn.nonce)
        current.query(test, frame(5, current.nonce).copyOf(18))
        current.query(test, frame(5, current.nonce), test.player(id = player.uniqueId))
        val forged = PluginMessageEvent(player, current.connection, PACK_GUARD_CHANNEL, frame(5, current.nonce))
        test.listener.onPluginMessage(forged)
        forged.result.isAllowed shouldBe false
        current.query(test)
        current.application() shouldBe (60 to false)
        test.advance(3_000)
        current.query(test)
        current.application() shouldBe (0 to false)
        current.release(test)
        current.query(test)
        current.statuses().last() shouldBe 3
    }

    "a first query after three seconds on a connection from an older backend needs no new movement" {
        val test = PackTest(root)
        val player = test.player()
        test.connect(player)
        test.status(player, Status.SUCCESSFUL)
        test.advance(3_000)
        val next = GuardBackend(player)
        test.transfer(player)
        next.query(test)
        next.query(test)
        next.statuses() shouldBe listOf(3, 3)
    }

    "only motion from the subscribed backend and current nonce after success counts" {
        val test = PackTest(root)
        val player = test.player()
        val spawn = GuardBackend(player)
        test.connect(player)
        spawn.query(test)
        spawn.move(test)
        val next = GuardBackend(player)
        test.transfer(player)
        test.status(player, Status.SUCCESSFUL)
        next.move(test)
        next.query(test)
        spawn.move(test)
        next.move(test, spawn.nonce)
        val forged = PluginMessageEvent(player, next.connection, PACK_GUARD_CHANNEL, frame(4, next.nonce))
        test.listener.onPluginMessage(forged)
        forged.result.isAllowed shouldBe false
        next.statuses() shouldBe listOf(2)
        test.advance(3_000)
        next.query(test)
        next.application() shouldBe (0 to false)
        next.move(test)
        next.query(test)
        next.statuses() shouldBe listOf(2, 2, 3)
    }

    "guard consumes client frames and rejects stale connections, mismatched targets and invalid requests" {
        val test = PackTest(root)
        val player = test.player()
        val other = test.player(id = player.uniqueId)
        val old = GuardBackend(player)
        test.connect(player)
        test.connect(other)
        old.query(test)
        val current = GuardBackend(player)
        val forged = PluginMessageEvent(player, current.connection, PACK_GUARD_CHANNEL, frame(2, current.nonce))
        test.listener.onPluginMessage(forged)
        forged.result.isAllowed shouldBe false
        old.query(test).result.isAllowed shouldBe false
        current.query(test, target = other).result.isAllowed shouldBe false
        current.query(test, bytes = ByteArray(16)).result.isAllowed shouldBe false
        current.query(test, bytes = ByteArray(18)).result.isAllowed shouldBe false
        current.query(test, bytes = frame(3, current.nonce)).result.isAllowed shouldBe false
        test.status(player, Status.ACCEPTED)
        old.statuses() shouldBe listOf(1)
        current.replies.size shouldBe 0
        current.query(test)
        test.listener.onDisconnect(DisconnectEvent(player, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
        current.query(test)
        test.status(player, Status.SUCCESSFUL)
        current.statuses() shouldBe listOf(1)
    }

    "switching while applying keeps the timer and sends completion only to the new nonce" {
        val test = PackTest(root)
        val player = test.player()
        val spawn = GuardBackend(player)
        test.connect(player)
        spawn.query(test)
        test.status(player, Status.DOWNLOADED)
        val next = GuardBackend(player)
        test.transfer(player)
        next.query(test)
        spawn.query(test)
        test.advance(179_999)
        test.status(player, Status.SUCCESSFUL)
        test.advance(1)
        test.kicks.size shouldBe 0
        spawn.statuses() shouldBe listOf(1, 1)
        next.statuses() shouldBe listOf(1, 2)
    }

    "no timeout in Limbo, one minute from the first backend even when switching servers" {
        val test = PackTest(root)
        val player = test.player()
        every { player.currentServer } returns Optional.empty()
        test.connect(player)
        test.advance(240_000)
        test.scheduler.pendingCount() shouldBe 0
        every { player.currentServer } returns Optional.of(mockk<ServerConnection>())
        test.connect(player)
        test.advance(59_999)
        test.transfer(player)
        test.kicks.size shouldBe 0
        test.advance(1)
        test.onlyKick() shouldContain "Время ожидания"
    }

    "the first real acceptance extends the deadline once and downloaded alone never authorizes play" {
        for (first in listOf(Status.ACCEPTED, Status.DOWNLOADED)) {
            val test = PackTest(root)
            val player = test.player()
            test.connect(player)
            test.advance(59_999)
            test.status(player, first)
            test.advance(170_000)
            test.status(player, Status.ACCEPTED)
            test.status(player, Status.DOWNLOADED)
            test.transfer(player)
            test.advance(9_999)
            test.kicks.size shouldBe 0
            test.advance(1)
            test.status(player, Status.SUCCESSFUL)
            test.onlyKick() shouldContain "Время ожидания"
        }
    }

    "only the protocol variant sent by this proxy can satisfy the requirement" {
        val routes = mapOf(
            763 to UNIVERSAL, 773 to UNIVERSAL, 774 to PACK_1_21_11, 775 to PACK_26_1,
            776 to PACK_26_2, 777 to NATIVE, 778 to UNIVERSAL, 779 to UNIVERSAL,
        )
        for ((protocol, expected) in routes) {
            val test = PackTest(root)
            val player = test.player(protocol)
            val other = if (protocol == 777) UNIVERSAL else NATIVE
            test.connect(player)
            test.status(player, Status.SUCCESSFUL, other, offer(other))
            test.status(player, Status.SUCCESSFUL, expected, null)
            test.status(player, Status.SUCCESSFUL, other, offer(expected))
            test.status(player, Status.SUCCESSFUL, expected, offer(other))
            test.status(player, Status.SUCCESSFUL, expected, offer(expected, Origin.DOWNSTREAM_SERVER))
            test.status(player, Status.SUCCESSFUL, expected, offer(expected, url = "https://example.org/other.zip"))
            test.status(player, Status.DECLINED, other, offer(other))
            test.scheduler.pendingCount() shouldBe 1
            test.status(player, Status.SUCCESSFUL, if (protocol == 763) null else expected, offer(expected))
            test.scheduler.pendingCount() shouldBe 0
            test.transfer(player)
            test.advance(240_000)
            test.kicks.size shouldBe 0
        }
    }

    "VRP generatehashes serializes release names and omits the default route's version" {
        val saved = Files.createDirectory(root.resolve("saved"))
        val dir = Files.createDirectory(saved.resolve("velocityresourcepacks"))
        val original = Files.readString(root.resolve("velocityresourcepacks/config.yml"))
        val rewritten = original.replace(Regex("version: '0'\\s+uuid:"), "uuid:")
            .replace("version: '778'", "version: '26.4'")
            .replace("version: '777'", "version: '26.3'")
            .replace("version: '776'", "version: '26.2'")
            .replace("version: '775'", "version: '26.1'")
            .replace("version: '774'", "version: '1.21.11'")
        Files.writeString(dir.resolve("config.yml"), rewritten)
        val test = PackTest(saved)
        for ((protocol, expected) in mapOf(
            763 to UNIVERSAL, 774 to PACK_1_21_11, 775 to PACK_26_1, 776 to PACK_26_2,
            777 to NATIVE, 778 to UNIVERSAL, 779 to UNIVERSAL,
        )) {
            val player = test.player(protocol)
            test.connect(player)
            test.scheduler.pendingCount() shouldBe 1
            test.status(player, Status.SUCCESSFUL, if (protocol == 763) null else expected, offer(expected))
            test.scheduler.pendingCount() shouldBe 0
        }
        test.kicks.size shouldBe 0
    }

    "a pre-UUID client can accept and finish the universal offer without a downloaded status" {
        val test = PackTest(root)
        val player = test.player(763)
        val pack = offer(UNIVERSAL)
        test.connect(player)
        test.status(player, Status.ACCEPTED, null, pack)
        test.advance(120_000)
        test.status(player, Status.SUCCESSFUL, null, pack)
        test.advance(180_000)
        test.scheduler.pendingCount() shouldBe 0
        test.kicks.size shouldBe 0
    }

    "decline or terminal failure disconnects exactly once with the relevant recovery instructions" {
        for (status in listOf(Status.DECLINED, Status.FAILED_DOWNLOAD, Status.INVALID_URL, Status.FAILED_RELOAD, Status.DISCARDED)) {
            val test = PackTest(root)
            val player = test.player()
            test.connect(player)
            test.status(player, status)
            test.onlyKick() shouldContain if (status == Status.DECLINED) "Настроить" else "Перезапустите Minecraft"
            test.status(player, Status.SUCCESSFUL)
            test.status(player, status)
            test.advance(240_000)
            test.kicks.size shouldBe 1
            test.scheduler.pendingCount() shouldBe 0
        }
    }

    "another offer of the required pack still enforces a decline after successful play" {
        val test = PackTest(root)
        val player = test.player()
        val pack = offer(NATIVE)
        test.connect(player)
        test.status(player, Status.SUCCESSFUL, info = pack)
        test.status(player, Status.DOWNLOADED, info = pack)
        test.scheduler.pendingCount() shouldBe 0
        test.transfer(player)
        test.status(player, Status.DECLINED)
        test.onlyKick() shouldContain "Сетевая игра → RusCrafting → Настроить"
        test.onlyKick() shouldContain "Наборы ресурсов: Включены → Готово"
    }

    "a delayed timer cannot lose a successful load or allow a success past the deadline" {
        val queued = mutableListOf<Runnable>()
        val test = PackTest(root, TestTaskScheduler { queued += it })
        val player = test.player()
        test.connect(player)
        test.scheduler.advanceMs(60_000)
        test.status(player, Status.ACCEPTED)
        queued.removeFirst().run()
        test.advance(179_999)
        test.status(player, Status.SUCCESSFUL)
        test.advance(1)
        test.kicks.size shouldBe 0

        val second = test.player()
        test.connect(second)
        test.advance(60_000)
        test.status(second, Status.SUCCESSFUL)
        test.onlyKick() shouldContain "Время ожидания"
        queued.removeFirst().run()
        test.kicks.size shouldBe 1
    }

    "disconnect and shutdown discard timers and status events for the exact connection" {
        val test = PackTest(root)
        val id = UUID.randomUUID()
        val old = test.player(id = id)
        val current = test.player(id = id)
        test.connect(old)
        test.connect(current)
        test.listener.onDisconnect(DisconnectEvent(old, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
        test.status(old, Status.SUCCESSFUL)
        test.status(old, Status.DECLINED)
        test.advance(60_000)
        verify(exactly = 1) { current.disconnect(any()) }
        verify(exactly = 0) { old.disconnect(any()) }
        test.connect(test.player())
        test.listener.close()
        test.connect(test.player())
        test.scheduler.pendingCount() shouldBe 0
        test.advance(240_000)
        test.kicks.size shouldBe 1
    }

    "only this connection's offered mirror hash and URL satisfy the mandatory pack" {
        val dir = mirrorRoot(root, "match")
        val test = PackTest(dir)
        val catalog = readyMirror()
        val player = test.player(763)
        val second = test.player(763)
        every { player.remoteAddress } returns java.net.InetSocketAddress("198.51.100.22", 44000)
        every { second.remoteAddress } returns java.net.InetSocketAddress("192.0.2.22", 44000)
        val source = PACK_ROOT + MIRROR_NAME
        fun select(who: Player) = test.listener.mirrorOffer(who, UNIVERSAL, source, MIRROR_HASH, catalog)
        select(player) shouldBe null
        test.connect(player)
        test.connect(second)
        select(second) shouldBe null
        test.listener.mirrorOffer(player, NATIVE, source, MIRROR_HASH, catalog) shouldBe null
        test.listener.mirrorOffer(player, UNIVERSAL, source, "12".repeat(20), catalog) shouldBe null
        val url = checkNotNull(select(player))
        val info = offer(UNIVERSAL, url = url)
        every { info.hash } returns ByteArray(20)
        test.status(player, Status.SUCCESSFUL, null, info)
        test.scheduler.pendingCount() shouldBe 2
        every { info.hash } returns java.util.HexFormat.of().parseHex(MIRROR_HASH)
        test.status(second, Status.SUCCESSFUL, null, info)
        test.status(player, Status.SUCCESSFUL, null, offer(UNIVERSAL, url = "$url.evil"))
        test.scheduler.pendingCount() shouldBe 2
        test.status(player, Status.ACCEPTED, null, info)
        test.status(player, Status.SUCCESSFUL, null, info)
        test.scheduler.pendingCount() shouldBe 1
        test.status(second, Status.SUCCESSFUL, null, offer(UNIVERSAL, url = source))
        test.advance(240000)
        test.kicks.size shouldBe 0
    }

    "failed mirror download retries the original once, unless the player already left" {
        for (leave in listOf(false, true)) {
            val test = PackTest(mirrorRoot(root, "retry-$leave"))
            val player = test.player(773)
            every { player.remoteAddress } returns java.net.InetSocketAddress("198.51.100.22", 44000)
            test.connect(player)
            val source = PACK_ROOT + MIRROR_NAME
            val url = checkNotNull(test.listener.mirrorOffer(player, UNIVERSAL, source, MIRROR_HASH, readyMirror()))
            val mirror = offer(UNIVERSAL, url = url)
            val original = offer(UNIVERSAL, url = source)
            val builder = mockk<ResourcePackInfo.Builder>()
            val bytes = java.util.HexFormat.of().parseHex(MIRROR_HASH)
            every { mirror.hash } returns bytes
            every { mirror.asBuilder("$source#hash=$MIRROR_HASH") } returns builder
            every { builder.setId(UNIVERSAL) } returns builder
            every { builder.setHash(match { it.contentEquals(bytes) }) } returns builder
            every { builder.build() } returns original
            every { player.sendResourcePackOffer(original) } just Runs
            test.status(player, Status.FAILED_DOWNLOAD, UNIVERSAL, mirror)
            test.status(player, Status.FAILED_DOWNLOAD, UNIVERSAL, mirror)
            if (leave) test.listener.onDisconnect(DisconnectEvent(player, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
            test.advance(100)
            verify(exactly = if (leave) 0 else 1) { player.sendResourcePackOffer(original) }
            test.kicks.size shouldBe 0
            if (!leave) {
                test.listener.mirrorOffer(player, UNIVERSAL, source, MIRROR_HASH, readyMirror()) shouldBe null
                test.status(player, Status.FAILED_DOWNLOAD, UNIVERSAL, original)
                test.onlyKick() shouldContain "Не удалось"
            }
        }
    }

    "missing sender configuration blocks play without creating or changing another plugin's files" {
        val missing = root.resolve("missing")
        val test = PackTest(missing)
        test.connect(test.player())
        test.onlyKick() shouldContain "временно недоступен"
        test.scheduler.pendingCount() shouldBe 0
        Files.exists(missing) shouldBe false
    }
})

private val UNIVERSAL = UUID.fromString("7446dc76-c037-3b02-abe2-984b0d43d997")
private val NATIVE = UUID.fromString("06586677-a429-383f-a6b1-19b297e3430d")
private val PACK_26_2 = UUID.fromString("33c15f13-f9ae-3a6f-8478-8bdd8ecd5f28")
private val PACK_26_1 = UUID.fromString("f80e10a9-f2ce-345c-9784-b986e94546c1")
private val PACK_1_21_11 = UUID.fromString("5917c28f-63fa-34f2-b59f-af8544a8a1df")
private const val UNIVERSAL_URL = "https://example.org/universal.zip"
private const val NATIVE_URL = "https://example.org/native.zip"

private fun offer(
    pack: UUID,
    origin: Origin = Origin.PLUGIN_ON_PROXY,
    url: String = when (pack) {
        NATIVE -> NATIVE_URL
        PACK_26_2 -> "https://example.org/26.2.zip"
        PACK_26_1 -> "https://example.org/26.1.zip"
        PACK_1_21_11 -> "https://example.org/1.21.11.zip"
        else -> UNIVERSAL_URL
    },
): ResourcePackInfo = mockk {
    every { id } returns pack
    every { originalOrigin } returns origin
    every { this@mockk.url } returns "$url#hash=18cbdc3a4758453a1782152d7b57460a3c6bfe04"
}

private fun frame(status: Byte, nonce: UUID): ByteArray = ByteBuffer.allocate(17)
    .put(status).putLong(nonce.mostSignificantBits).putLong(nonce.leastSignificantBits).array()

private class GuardBackend(val player: Player) {
    val nonce = UUID.randomUUID()
    val replies = mutableListOf<ByteArray>()
    val connection = mockk<ServerConnection>()
    private val channel = MinecraftChannelIdentifier.from("arc:pack_guard")

    init {
        every { player.currentServer } returns Optional.of(connection)
        every { connection.player } returns player
        every { connection.sendPluginMessage(channel, any<ByteArray>()) } answers { replies.add(secondArg()) }
    }

    fun query(test: PackTest, bytes: ByteArray = frame(0, nonce), target: Player = player) =
        PluginMessageEvent(connection, target, channel, bytes).also(test.listener::onPluginMessage)

    fun move(test: PackTest, id: UUID = nonce) = query(test, bytes = frame(4, id))
    fun release(test: PackTest, id: UUID = nonce) = query(test, bytes = frame(5, id))

    fun application(): Pair<Int, Boolean> {
        val data = replies.last()
        data.size shouldBe 19
        data[0].toInt() shouldBe 2
        (data[18].toInt() in 0..1) shouldBe true
        return data[17].toInt() to (data[18] == 1.toByte())
    }

    fun statuses(): List<Int> = replies.map { data ->
        data.size shouldBe if (data[0] == 2.toByte()) 19 else 17
        data.take(17) shouldBe frame(data[0], nonce).toList()
        data[0].toInt()
    }
}

private const val LOBBY_HASH = "18cbdc3a4758453a1782152d7b57460a3c6bfe04"

private class PackTest(root: Path, val scheduler: TestTaskScheduler = TestTaskScheduler()) {
    private var now = 0L
    val listener = RequiredResourcePackListener(root.resolve("proxyarc"), scheduler, mockk<Logger>(relaxed = true)) { now }
    val kicks = mutableListOf<Component>()
    var entries = 0
    var pulses = 0

    fun lobby(player: Player): ResourcePackInfo {
        val server = mockk<ProxyServer>()
        val builder = mockk<ResourcePackInfo.Builder>()
        val info = offer(NATIVE)
        val bytes = java.util.HexFormat.of().parseHex(LOBBY_HASH)
        every { info.hash } returns bytes
        every { player.currentServer } returns Optional.empty()
        every { server.createResourcePackBuilder("$NATIVE_URL#hash=$LOBBY_HASH") } returns builder
        every { builder.setId(NATIVE) } returns builder
        every { builder.setHash(match { it.contentEquals(bytes) }) } returns builder
        every { builder.build() } returns info
        every { player.sendResourcePackOffer(info) } just Runs
        listener.offerInLobby(player, server, { pulses++ }) { entries++ }
        verify(exactly = 1) { player.sendResourcePackOffer(info) }
        return info
    }

    fun player(protocol: Int = 777, id: UUID = UUID.randomUUID()): Player {
        val version = mockk<ProtocolVersion> { every { this@mockk.protocol } returns protocol }
        val backend = mockk<ServerConnection>()
        return mockk {
            every { uniqueId } returns id
            every { isActive } returns true
            every { protocolVersion } returns version
            every { currentServer } returns Optional.of(backend)
            every { disconnect(capture(kicks)) } just Runs
        }
    }

    fun connect(player: Player) = listener.onConnected(ServerPostConnectEvent(player, null))
    fun transfer(player: Player) = listener.onConnected(ServerPostConnectEvent(player, mockk()))
    fun status(player: Player, status: Status, id: UUID? = NATIVE, info: ResourcePackInfo? = offer(NATIVE)) =
        listener.onStatus(PlayerResourcePackStatusEvent(player, id, status, info))

    fun advance(millis: Long) {
        now += millis
        scheduler.advanceMs(millis)
    }

    fun onlyKick(): String = PlainTextComponentSerializer.plainText().serialize(kicks.single())
}

private fun mirrorRoot(root: Path, key: String): Path {
    val directory = Files.createDirectories(root.resolve(key).resolve("velocityresourcepacks"))
    val config = Files.readString(root.resolve("velocityresourcepacks/config.yml"))
    Files.writeString(directory.resolve("config.yml"), config.replace(UNIVERSAL_URL, PACK_ROOT + MIRROR_NAME))
    return directory.parent
}
