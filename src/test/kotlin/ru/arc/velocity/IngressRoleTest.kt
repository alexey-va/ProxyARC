package ru.arc.velocity

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import ru.arc.core.modules.ListenersModule
import ru.arc.core.modules.PlayerListModule
import ru.arc.core.modules.ProxyArcReload
import ru.arc.core.modules.RedisModule
import ru.arc.discord.DiscordModule
import ru.arc.ops.ProxyOpsHttpModule
import ru.arc.portal.PortalBridgeModule
import ru.arc.telegram.TelegramModule
import ru.ruscrafting.votes.velocity.ProxyVotesModule
import java.nio.file.Files

class IngressRoleTest : FreeSpec({
    "separate nodes retain gameplay and have only one set of external consumers" {
        listOf(DiscordModule, TelegramModule, PortalBridgeModule, ProxyVotesModule).forEach {
            IngressRole.includes(it, secondary = true) shouldBe false
            IngressRole.includes(it, secondary = false) shouldBe true
        }
        listOf(RedisModule, ListenersModule, PlayerListModule, ProxyOpsHttpModule).forEach {
            IngressRole.includes(it, secondary = true) shouldBe true
        }
        ProxyArcReload.moduleNames(secondary = true) shouldContainExactly
            listOf("Logging", "Network", "Metrics", "PlayerTelemetry", "JoinMessageCatalog", "ProxyOpsHttp", "AmbientBots")
    }

    "start reads the local role and rejects unrecognized roles" {
        val root = Files.createTempDirectory("ingress-role")
        try {
            val secondaryRoot = Files.createDirectories(root.resolve("second/modules"))
            Files.writeString(secondaryRoot.resolve("ingress.yml"), "role: secondary\n")
            IngressRole.load(secondaryRoot.parent)
            IngressRole.secondary shouldBe true
            IngressRole.parallel shouldBe true
            for ((i, yaml) in listOf("", "role: other", "roles: secondary", "role: [").withIndex()) {
                val dir = Files.createDirectories(root.resolve("invalid$i/modules"))
                Files.writeString(dir.resolve("ingress.yml"), yaml)
                shouldThrow<IllegalStateException> { IngressRole.load(dir.parent) }
                IngressRole.secondary shouldBe true
            }
            val primary = Files.createDirectories(root.resolve("first/modules"))
            Files.writeString(primary.resolve("ingress.yml"), "role: primary\n")
            IngressRole.load(primary.parent)
            IngressRole.secondary shouldBe false
            IngressRole.parallel shouldBe true
        } finally {
            IngressRole.load(root)
            root.toFile().deleteRecursively()
        }
        IngressRole.secondary shouldBe false
        IngressRole.parallel shouldBe false
    }
})
