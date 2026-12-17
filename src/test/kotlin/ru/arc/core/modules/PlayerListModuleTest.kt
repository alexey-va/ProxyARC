package ru.arc.core.modules

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import ru.arc.redis.InMemoryRedis
import ru.arc.redis.ServerIdentity
import ru.arc.velocity.Velocity
import ru.arc.xserver.PlayerListAnnouncer.Companion.SECONDARY_CHANNEL

class PlayerListModuleTest : FreeSpec({
    afterTest {
        PlayerListModule.shutdown()
    }

    "only the primary owns a single secondary subscription through reload and shutdown" {
        val redis = InMemoryRedis(ServerIdentity { "proxy" })
        PlayerListModule.start(redis, secondary = false)
        val primary = checkNotNull(Velocity.playerListAnnouncer)
        PlayerListModule.start(redis, secondary = false)
        PlayerListModule.reload()
        (Velocity.playerListAnnouncer === primary) shouldBe true
        redis.listenerCount(SECONDARY_CHANNEL) shouldBe 1

        PlayerListModule.shutdown()
        PlayerListModule.shutdown()
        Velocity.playerListAnnouncer shouldBe null
        redis.listenerCount(SECONDARY_CHANNEL) shouldBe 0
        primary.announce()
        redis.getPublishedMessages().size shouldBe 0

        PlayerListModule.start(redis, secondary = true)
        redis.listenerCount(SECONDARY_CHANNEL) shouldBe 0
        checkNotNull(Velocity.playerListAnnouncer).announce()
        PlayerListModule.shutdown()
        redis.getPublishedMessages().map { it.channel } shouldBe listOf(SECONDARY_CHANNEL, SECONDARY_CHANNEL)
    }
})
