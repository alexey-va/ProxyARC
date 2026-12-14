package ru.arc.xserver

import com.google.gson.reflect.TypeToken
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import ru.arc.redis.InMemoryRedis
import java.util.UUID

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
})
