package ru.arc.velocity

import com.velocitypowered.api.event.Continuation
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.player.ServerPreConnectEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.server.RegisteredServer
import com.velocitypowered.api.proxy.server.ServerInfo
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import ru.arc.core.TestTaskScheduler
import ru.arc.redis.InMemoryRedis
import ru.arc.redis.RedisOperations
import ru.arc.velocity.IngressSessions.Companion.KEY
import ru.arc.velocity.IngressSessions.Companion.LEASE_MS
import ru.arc.velocity.IngressSessions.Companion.LOGIN_TIMEOUT_MS
import ru.arc.velocity.IngressSessions.Companion.RENEW_MS
import ru.arc.velocity.IngressSessions.Companion.SAFETY_MS
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class IngressSessionsTest : FreeSpec({
    val spawn = sessionBackend("spawn")
    val survival = sessionBackend("survival")
    val id = UUID.randomUUID()

    "two proxies racing for one UUID admit exactly one connection, even on different backends" {
        val redis = InMemoryRedis()
        val first = SessionNode(redis)
        val second = SessionNode(redis)
        val left = first.connect(sessionPlayer(id), spawn)
        val right = second.connect(sessionPlayer(id), survival)
        listOf(left, right).count { it.get(2, TimeUnit.SECONDS) } shouldBe 1
        redis.getHash(KEY).keys shouldBe setOf(id.toString())
        first.guard.close()
        second.guard.close()
        redis.getHash(KEY).size shouldBe 0
    }

    "pre-connect waits for confirmation, reuses the pending connection and preserves it across transfers" {
        val redis = ControlledLeases()
        val first = SessionNode(redis)
        val second = SessionNode(redis)
        val player = sessionPlayer(id)
        val held = redis.holdNextReply()
        val initial = first.connect(player, spawn)
        val retry = first.connect(player, survival)
        initial.isDone shouldBe false
        retry.isDone shouldBe false
        held.complete(Unit)
        initial.join() shouldBe true
        retry.join() shouldBe true
        val lease = redis.value
        first.connect(player, survival, spawn).join() shouldBe true
        redis.writes shouldBe 1
        redis.value shouldBe lease
        val duplicate = sessionPlayer(id)
        second.connect(duplicate, survival).join() shouldBe false
        verify(exactly = 1) { duplicate.disconnect(any<Component>()) }
        second.disconnect(duplicate)
        redis.value shouldBe lease
        first.disconnect(player)
        redis.value shouldBe null
        val next = sessionPlayer(id)
        first.connect(next, survival).join() shouldBe true
        val replacement = redis.value
        (replacement != lease) shouldBe true
        first.disconnect(player)
        redis.value shouldBe replacement
        first.guard.close()
        second.guard.close()
    }

    "expiry permits takeover after a crash and a late disconnect or renewal cannot remove the new lease" {
        val redis = ControlledLeases()
        val crashed = SessionNode(redis)
        val peer = SessionNode(redis)
        val previous = sessionPlayer(id)
        crashed.connect(previous, spawn).join() shouldBe true
        peer.advance(LEASE_MS - 1)
        peer.connect(sessionPlayer(id), survival).join() shouldBe false
        peer.advance(1)
        peer.connect(sessionPlayer(id), survival).join() shouldBe true
        val replacement = redis.value
        crashed.advance(RENEW_MS)
        verify(exactly = 1) { previous.disconnect(any<Component>()) }
        crashed.disconnect(previous)
        crashed.guard.close()
        redis.value shouldBe replacement
        peer.guard.close()
        redis.value shouldBe null
    }

    "renewal retries a transient outage and cuts off the old backend before another proxy can acquire" {
        val redis = ControlledLeases()
        val node = SessionNode(redis)
        val player = sessionPlayer(id)
        node.connect(player, spawn).join() shouldBe true
        val initial = redis.value
        redis.offline = true
        node.advance(RENEW_MS)
        redis.value shouldBe initial
        verify(exactly = 0) { player.disconnect(any<Component>()) }
        redis.offline = false
        node.advance(1_000)
        (redis.value != initial) shouldBe true
        node.connect(player, survival, spawn).join() shouldBe true
        redis.offline = true
        node.advance(LEASE_MS - SAFETY_MS)
        verify(exactly = 1) { player.disconnect(any<Component>()) }
        node.connect(sessionPlayer(id), survival).join() shouldBe false
        node.guard.close()
    }

    "a timed-out claim is denied, and a late successful acknowledgement releases only its own record" {
        val redis = ControlledLeases()
        val node = SessionNode(redis)
        val player = sessionPlayer(id)
        val held = redis.holdNextReply()
        val pending = node.connect(player, spawn)
        node.advance(LOGIN_TIMEOUT_MS)
        pending.join() shouldBe false
        verify(exactly = 1) { player.disconnect(any<Component>()) }
        held.complete(Unit)
        redis.value shouldBe null
        node.guard.close()
    }

    "a disconnect or shutdown during renewal cannot leave a late extension behind" {
        for (shutdown in listOf(false, true)) {
            val redis = ControlledLeases()
            val node = SessionNode(redis)
            val player = sessionPlayer(id)
            node.connect(player, spawn).join() shouldBe true
            val held = redis.holdNextReply()
            node.advance(RENEW_MS)
            if (shutdown) node.guard.close() else node.disconnect(player)
            held.complete(Unit)
            redis.value shouldBe null
            node.guard.close()
            node.scheduler.timerCount() shouldBe 0
            node.connect(sessionPlayer(id), spawn).join() shouldBe false
        }
    }

    "no Redis, corrupt records, failed reads and a pre-existing denial never grant admission" {
        val redis = ControlledLeases()
        for (store in listOf(null, redis.apply { value = "bad" }, ControlledLeases().apply { offline = true })) {
            val node = SessionNode(store)
            val denied = ServerPreConnectEvent(sessionPlayer(id), survival, null)
            denied.result = ServerPreConnectEvent.ServerResult.denied()
            node.guard.onPreConnect(denied) shouldBe null
            denied.result.isAllowed shouldBe false
            node.connect(sessionPlayer(id), spawn).join() shouldBe false
            node.guard.close()
        }
        redis.writes shouldBe 0
    }
})

private fun sessionPlayer(id: UUID): Player = mockk(relaxed = true) {
    every { uniqueId } returns id
    every { isActive } returns true
}

private fun sessionBackend(name: String): RegisteredServer = mockk {
    every { serverInfo } returns ServerInfo(name, InetSocketAddress("127.0.0.1", 25565))
}

private class SessionNode(redis: RedisOperations?) {
    private var now = 1_800_000_000_000L
    val scheduler = TestTaskScheduler()
    val guard = IngressSessions(redis, scheduler, { now }, { now })

    fun advance(millis: Long) {
        now += millis
        scheduler.advanceMs(millis)
    }

    fun connect(player: Player, target: RegisteredServer, previous: RegisteredServer? = null): CompletableFuture<Boolean> {
        val event = ServerPreConnectEvent(player, target, previous)
        val result = CompletableFuture<Boolean>()
        checkNotNull(guard.onPreConnect(event)).execute(object : Continuation {
            override fun resume() { result.complete(event.result.isAllowed) }
            override fun resumeWithException(exception: Throwable) { result.completeExceptionally(exception) }
        })
        return result
    }

    fun disconnect(player: Player) {
        guard.onDisconnect(DisconnectEvent(player, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
    }
}

/** A write can be committed on the server while its reply is still in flight. */
private class ControlledLeases : RedisOperations by InMemoryRedis() {
    var value: String? = null
    var offline = false
    var writes = 0
    private var hold: CompletableFuture<Unit>? = null

    fun holdNextReply() = CompletableFuture<Unit>().also { hold = it }

    override fun loadMapEntries(key: String, vararg mapKeys: String): CompletableFuture<List<String?>> =
        if (offline) CompletableFuture.failedFuture(IllegalStateException("offline"))
        else CompletableFuture.completedFuture(listOf(value))

    override fun compareAndSetMapEntry(
        key: String, mapKey: String, expectedValue: String?, replacementValue: String?,
    ): CompletableFuture<Boolean> {
        if (offline) return CompletableFuture.failedFuture(IllegalStateException("offline"))
        val matches = value == expectedValue
        if (matches) {
            value = replacementValue
            writes++
        }
        val reply = hold ?: CompletableFuture.completedFuture(Unit)
        hold = null
        return reply.thenApply { matches }
    }
}
