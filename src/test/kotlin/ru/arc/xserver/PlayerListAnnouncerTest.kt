package ru.arc.xserver

import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import ru.arc.redis.InMemoryRedis
import ru.arc.redis.ServerIdentity
import ru.arc.xserver.PlayerListAnnouncer.Companion.SECONDARY_CHANNEL
import ru.arc.xserver.PlayerListAnnouncer.Companion.TTL_MS
import java.util.UUID
import java.util.concurrent.TimeUnit

class PlayerListAnnouncerTest : FreeSpec({
    "update refreshes both username and server for an existing uuid" {
        val redis = InMemoryRedis()
        val announcer = PlayerListAnnouncer(redis, "players")
        val uuid = UUID.randomUUID()
        announcer.addPlayer(uuid, "OldName", "lobby")

        announcer.updatePlayer(uuid, "NewName", "survival")

        announcer.serverForUsername("OldName") shouldBe null
        announcer.serverForUsername("newname") shouldBe "survival"
    }

    "heartbeat reuses the same payload and still publishes joins, moves and the empty list" {
        val redis = InMemoryRedis()
        val announcer = PlayerListAnnouncer(redis, "players")
        val uuid = UUID.randomUUID()
        announcer.addPlayer(uuid, "Alex", "spawn")
        announcer.announce()
        announcer.updatePlayer(uuid, "Alex", "spawn")
        announcer.announce()
        announcer.updatePlayer(uuid, "Alex", "survival")
        announcer.announce()
        announcer.removePlayer(uuid)
        announcer.announce()
        announcer.announce()

        val payloads = redis.getPublishedMessages().map { it.message }
        payloads.size shouldBe 5
        (payloads[0] === payloads[1]) shouldBe true
        (payloads[2] == payloads[0]) shouldBe false
        (payloads[2].contains("survival")) shouldBe true
        payloads[3] shouldBe "[]"
        (payloads[3] === payloads[4]) shouldBe true
    }

    "announce publishes a stable snapshot" {
        val redis = InMemoryRedis()
        val announcer = PlayerListAnnouncer(redis, "players")
        val uuid = UUID.randomUUID()
        announcer.addPlayer(uuid, "Alex", "survival")

        announcer.announce()

        val payload = redis.getPublishedMessages().single().message
        val type = object : TypeToken<List<PlayerListAnnouncer.PlayerData>>() {}.type
        val players: List<PlayerListAnnouncer.PlayerData> = com.google.gson.Gson().fromJson(payload, type)
        players.single().username shouldBe "Alex"
        players.single().server shouldBe "survival"
    }

    "only the primary publishes the combined array in the existing Paper format" {
        val pair = DualIngress()
        val local = UUID.randomUUID()
        val other = UUID.randomUUID()
        pair.primary.addPlayer(local, "Alex", "spawn")
        pair.secondary.addPlayer(other, "Sam", "survival")
        pair.secondary.announce()

        pair.redis.getPublishedMessages().single().channel shouldBe SECONDARY_CHANNEL
        val players = JsonParser.parseString(pair.paperPayload()).asJsonArray
        players.size() shouldBe 2
        players.map { it.asJsonObject["uuid"].asString }.toSet() shouldBe setOf(local.toString(), other.toString())
        players.forEach { it.asJsonObject.keySet() shouldBe setOf("username", "server", "uuid", "joinTime") }
        pair.primary.serverForUsername("sAM") shouldBe "survival"
        pair.secondary.serverForUsername("Alex") shouldBe null

        val previous = pair.primary.snapshot()
        pair.secondary.updatePlayer(other, "NewSam", "spawn")
        pair.secondary.announce()
        pair.primary.serverForUsername("Sam") shouldBe null
        pair.primary.serverForUsername("newsam") shouldBe "spawn"
        previous.single { it.uuid == other }.server shouldBe "survival"
        pair.primary.removeAllPlayers()
        pair.primary.snapshot().single().uuid shouldBe other
    }

    "the local UUID wins a handover and the hidden name cannot route a request" {
        val pair = DualIngress()
        val id = UUID.randomUUID()
        pair.secondary.addPlayer(id, "Previous", "spawn")
        pair.secondary.announce()
        pair.primary.addPlayer(id, "Current", "survival")
        pair.primary.snapshot().single().username shouldBe "Current"
        pair.primary.serverForUsername("previous") shouldBe null
        pair.primary.serverForUsername("Current") shouldBe "survival"
        pair.primary.removePlayer(id)
        pair.primary.serverForUsername("Previous") shouldBe "spawn"
        pair.primary.snapshot().single().uuid shouldBe id
    }

    "an unchanged heartbeat refreshes expiry without rebuilding JSON and a crash expires even a cached roster" {
        val pair = DualIngress()
        pair.primary.addPlayer(UUID.randomUUID(), "Local", "spawn")
        pair.secondary.addPlayer(UUID.randomUUID(), "Remote", "survival")
        pair.secondary.announce()
        val initial = pair.paperPayload()
        pair.advance(TTL_MS - 1)
        pair.secondary.announce()
        pair.advance(TTL_MS - 1)
        (pair.paperPayload() === initial) shouldBe true
        pair.primary.serverForUsername("Remote") shouldBe "survival"
        pair.advance(1)
        val before = pair.redis.getPublishedMessages().size
        repeat(2) {
            pair.primary.diagnostics() shouldBe "rosterLocal=1 remoteCached=1 secondaryFrame=expired frameAgeMs=$TTL_MS"
        }
        pair.redis.getPublishedMessages().size shouldBe before
        val expired = JsonParser.parseString(pair.paperPayload()).asJsonArray
        expired.single().asJsonObject["username"].asString shouldBe "Local"
        pair.primary.serverForUsername("Remote") shouldBe null

        pair.secondary.announce()
        pair.primary.snapshot().size shouldBe 2
        pair.advance(TTL_MS)
        pair.primary.serverForUsername("Remote") shouldBe null
    }

    "an explicit empty roster or graceful shutdown clears immediately and a delayed heartbeat cannot revive it" {
        val pair = DualIngress()
        val id = UUID.randomUUID()
        pair.secondary.addPlayer(id, "Remote", "")
        pair.secondary.announce()
        val early = pair.redis.getPublishedMessages().single().message
        pair.primary.serverForUsername("Remote") shouldBe ""
        pair.secondary.removePlayer(id)
        pair.secondary.announce()
        pair.redis.simulateExternalMessage(SECONDARY_CHANNEL, early, "proxy")
        pair.paperPayload() shouldBe "[]"

        pair.secondary.addPlayer(id, "Remote", "spawn")
        pair.secondary.announce()
        pair.primary.snapshot().size shouldBe 1
        pair.secondary.close()
        pair.primary.snapshot().size shouldBe 0
        val count = pair.redis.getPublishedMessages().size
        pair.secondary.close()
        pair.secondary.announce()
        pair.redis.getPublishedMessages().size shouldBe count
    }

    "bad, stale, future or wrong-origin snapshots cannot replace the last valid roster or prolong its TTL" {
        val pair = DualIngress()
        pair.secondary.addPlayer(UUID.randomUUID(), "Remote", "spawn")
        pair.secondary.announce()
        val original = pair.redis.getPublishedMessages().single().message
        pair.advance(TTL_MS - 1)
        val empty = """{"sentAt":${pair.now},"players":[]}"""
        val malformed = original.replace("Remote", "invalid name").replace("1700000000000", pair.now.toString())
        pair.redis.simulateExternalMessage(SECONDARY_CHANNEL, empty, "spawn")
        pair.redis.simulateExternalMessage(SECONDARY_CHANNEL, malformed, "proxy")
        pair.redis.simulateExternalMessage(SECONDARY_CHANNEL, "{", "proxy")
        pair.redis.simulateExternalMessage(SECONDARY_CHANNEL, """{"sentAt":${pair.now + TTL_MS + 1},"players":[]}""", "proxy")
        pair.redis.simulateExternalMessage(SECONDARY_CHANNEL, original, "proxy")
        pair.primary.serverForUsername("Remote") shouldBe "spawn"
        pair.advance(1)
        pair.primary.snapshot().size shouldBe 0
        pair.advance(10_000)
        pair.redis.simulateExternalMessage(SECONDARY_CHANNEL, original.replace("1700000000000", "1700000000001"), "proxy")
        pair.primary.snapshot().size shouldBe 0
        pair.secondary.announce()
        pair.primary.serverForUsername("Remote") shouldBe "spawn"
    }
})

private class DualIngress {
    val redis = InMemoryRedis(ServerIdentity { "proxy" })
    var now = 1_700_000_000_000L
        private set
    private var nanos = 0L
    val primary = PlayerListAnnouncer(redis, clockMillis = { now }, nanoTime = { nanos })
    val secondary = PlayerListAnnouncer(redis, secondary = true, clockMillis = { now }, nanoTime = { nanos })

    fun advance(millis: Long) {
        now += millis
        nanos += TimeUnit.MILLISECONDS.toNanos(millis)
    }

    fun paperPayload(): String {
        primary.announce()
        val last = redis.getPublishedMessages().last()
        last.channel shouldBe "arc.proxy_player_list"
        return last.message
    }
}
