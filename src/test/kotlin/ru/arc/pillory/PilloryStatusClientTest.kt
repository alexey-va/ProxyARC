package ru.arc.pillory

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import ru.arc.core.TestTaskScheduler
import ru.arc.redis.InMemoryRedis
import ru.arc.redis.RedisOperations
import ru.arc.redis.network.RedisRequestTimeoutHandle
import ru.arc.redis.network.RedisRequestTimeoutScheduler
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class PilloryStatusClientTest : FreeSpec({
    val player = UUID.randomUUID()

    "only a matching ACTIVE response from Spawn can settle the current request" {
        val wire = TestWire()
        wire.client().use { client ->
            val result = client.active(player)
            val request = wire.sent()
            val id = UUID.fromString(request["id"].asString)
            request shouldBe JsonParser.parseString(
                """{"origin":"proxy","destination":"spawn","action":"ACTIVE","playerId":"$player",
                    "actor":"CONSOLE","language":"ru","args":[],"id":"$id","createdAt":1800000000000,
                    "available":true,"transfer":false,"message":""}""",
            )
            wire.reply(request, source = "survival")
            wire.reply(request) { addProperty("origin", "parkour") }
            wire.reply(request) { addProperty("destination", "survival") }
            wire.reply(request) { addProperty("action", "EXECUTE") }
            wire.reply(request) { addProperty("playerId", UUID.randomUUID().toString()) }
            wire.reply(request) { addProperty("replyTo", UUID.randomUUID().toString()) }
            wire.reply(request) { addProperty("id", id.toString()) }
            wire.reply(request) { addProperty("createdAt", wire.now - 1) }
            wire.reply(request) { addProperty("available", false) }
            wire.reply(request) { addProperty("transfer", "true") }
            result.isDone shouldBe false
            wire.reply(request)
            result.get(2, TimeUnit.SECONDS) shouldBe true

            val next = client.active(player)
            val fresh = wire.sent()
            wire.reply(request)
            next.isDone shouldBe false
            wire.reply(fresh) { addProperty("transfer", false) }
            next.get(2, TimeUnit.SECONDS) shouldBe false
        }
        wire.memory.listenerCount(CHANNEL) shouldBe 0
    }

    "unavailable, stale and abandoned requests cannot deny a transfer" {
        val wire = TestWire()
        val client = wire.client()
        client.use {
            val unavailable = client.active(player)
            wire.reply(wire.sent()) {
                addProperty("available", false)
                addProperty("transfer", false)
            }
            unavailable.get(2, TimeUnit.SECONDS) shouldBe null
            val stale = client.active(player)
            val request = wire.sent()
            wire.now += 1001
            wire.reply(request)
            stale.isDone shouldBe false
            client.close()
            stale.get(2, TimeUnit.SECONDS) shouldBe null
            client.active(player).get(2, TimeUnit.SECONDS) shouldBe null
        }
    }

    "a dropped ACTIVE request is retried once with a new id before the original deadline" {
        val wire = TestWire()
        wire.client().use { client ->
            val result = client.active(player)
            val first = wire.sent()
            wire.scheduler.tick(8)
            val retry = wire.sent()
            (retry["id"] == first["id"]) shouldBe false
            wire.reply(retry)
            result.get(2, TimeUnit.SECONDS) shouldBe true
            wire.reply(first) { addProperty("transfer", false) }
            result.getNow(false) shouldBe true
        }
    }

    "the one second deadline includes a blocked Redis publish and ignores late replies" {
        val wire = TestWire()
        val release = CountDownLatch(1)
        val caller = Thread.currentThread()
        wire.onPublish = { release.await(3, TimeUnit.SECONDS) }
        wire.client().use { client ->
            try {
                val answer = client.active(player)
                val request = wire.sent()
                (wire.publisher === caller) shouldBe false
                wire.scheduler.tick(19)
                answer.isDone shouldBe false
                wire.scheduler.tick()
                answer.get(2, TimeUnit.SECONDS) shouldBe null
                wire.reply(request)
                answer.getNow(true) shouldBe null
            } finally {
                release.countDown()
            }
        }
    }
})

private const val CHANNEL = "arc:pillory:v1"

private class TestWire(val memory: InMemoryRedis = InMemoryRedis()) : RedisOperations by memory {
    val scheduler = TestTaskScheduler()
    @Volatile var now = 1_800_000_000_000L
    var publisher: Thread? = null
    var onPublish: () -> Unit = {}
    private val requests = LinkedBlockingQueue<JsonObject>()

    fun client(): PilloryStatusClient {
        val timeouts = RedisRequestTimeoutScheduler { delay, action ->
            val task = scheduler.runLaterAsync(delay / 50, Runnable(action))
            RedisRequestTimeoutHandle(task::cancel)
        }
        return PilloryStatusClient(this, timeouts) { now }
    }

    override fun publish(channel: String, message: String) {
        check(channel == CHANNEL)
        publisher = Thread.currentThread()
        requests.add(JsonParser.parseString(message).asJsonObject)
        onPublish()
    }

    fun sent(): JsonObject = checkNotNull(requests.poll(2, TimeUnit.SECONDS))

    fun reply(request: JsonObject, source: String = "spawn", change: JsonObject.() -> Unit = {}) {
        val reply = request.deepCopy().apply {
            addProperty("origin", "spawn")
            addProperty("destination", "proxy")
            addProperty("replyTo", request["id"].asString)
            addProperty("id", UUID.randomUUID().toString())
            addProperty("transfer", true)
            change()
        }
        memory.simulateExternalMessage(CHANNEL, reply.toString(), source)
    }
}
