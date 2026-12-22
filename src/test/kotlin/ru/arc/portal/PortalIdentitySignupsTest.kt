package ru.arc.portal

import com.google.gson.JsonParser
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.slf4j.Logger
import ru.arc.Common
import ru.arc.discord.DiscordChallengeCompletionResult
import ru.arc.discord.DiscordChallengeIssueResult
import ru.arc.discord.DiscordIdentityService
import ru.arc.discord.DiscordIdentityStore
import ru.arc.discord.DiscordUnlinkResult
import ru.arc.discord.StoredDiscordIdentityLink
import ru.arc.discord.verificationConfig
import ru.arc.portal.PortalIdentityProvider.DISCORD
import ru.arc.portal.PortalIdentityProvider.TELEGRAM
import ru.arc.telegram.StoredTelegramIdentityAudit
import ru.arc.telegram.TelegramChallengeCompletionResult
import ru.arc.telegram.TelegramChallengeIssueResult
import ru.arc.telegram.TelegramIdentityService
import ru.arc.telegram.TelegramIdentityStore
import ru.arc.telegram.TelegramUnlinkResult
import ru.arc.telegram.TestTelegramConfig
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.UUID
import java.util.concurrent.CompletableFuture

class PortalIdentitySignupsTest : FreeSpec({
    // Cross-check LimboAuth's exact-case registration UUID independently of the Kotlin decoder.
    val uuid = UUID.fromString("b3e937df-924c-3fae-8fef-c6b86f0b5411")
    val discord = PortalExternalIdentity("900000000000000001", uuid, "NewPlayer", 1_000L, 1_500L)
    val telegram = discord.copy(providerUserId = "123456789")
    val otherUuid = UUID.fromString("761ba009-14be-3766-a1c0-4a87a961857c")

    fun body(vararg rows: PortalExternalIdentity) = Common.gson.toJson(mapOf("applied" to true, "signups" to rows))

    "old and stale snapshots do not offer imports and wire types are strict" {
        decodePortalSignups(DISCORD, """{"applied":true}""") shouldBe null
        decodePortalSignups(DISCORD, body(discord).replace("true", "false")) shouldBe null
        decodePortalSignups(DISCORD, body(discord), 1_500L) shouldBe listOf(discord)
        decodePortalSignups(TELEGRAM, body(telegram), 1_500L) shouldBe listOf(telegram)
        listOf(
            body(telegram),
            body(discord.copy(providerUserId = "00000000000000001")),
            body(discord.copy(providerUserId = "18446744073709551616")),
            body(discord.copy(minecraftUuid = otherUuid)),
            body(discord.copy(minecraftName = "newplayer")),
            body(discord.copy(minecraftName = ".Player")),
            body(discord.copy(linkedAt = 0)),
            body(discord.copy(updatedAt = 999)),
            body(discord.copy(updatedAt = 1_501)),
            body(discord).replace("true", "\"true\""),
            body(discord).replace("1000", "\"1000\""),
            body(discord).replace("\"900000000000000001\"", "900000000000000001"),
            body(discord).replace("\"applied\":true", "\"applied\":false,\"applied\":true"),
            body(discord, discord.copy(providerUserId = "900000000000000002")),
            body(discord, discord.copy(minecraftUuid = otherUuid, minecraftName = "OtherPlayer")),
            body(discord) + " ".repeat(MAX_SIGNUP_RESPONSE_BYTES),
        ).forEach { invalid -> shouldThrowAny { decodePortalSignups(DISCORD, invalid, 1_500L) } }
        listOf("0", "-1", "001", "900000000000000001", "12a", "123456789012345678901").forEach { invalid ->
            shouldThrowAny { decodePortalSignups(TELEGRAM, body(telegram.copy(providerUserId = invalid))) }
        }
        val rows = (1..33).map { index ->
            val name = "Player$index"
            val id = UUID.nameUUIDFromBytes("OfflinePlayer:$name".toByteArray())
            PortalExternalIdentity(index.toString(), id, name, 1, 1)
        }
        decodePortalSignups(TELEGRAM, body(*rows.take(32).toTypedArray()))?.size shouldBe 32
        shouldThrowAny { decodePortalSignups(TELEGRAM, body(*rows.toTypedArray())) }
    }

    "authenticated handoff writes the real Telegram store once, publishes the pair and respects immediate unlink" {
        val root = Files.createTempDirectory("portal-telegram")
        val path = root.resolve("data/telegram-identities.json")
        Files.createDirectories(path.parent)
        Files.writeString(path, """{"schemaVersion":1,"links":[],"challenges":[],"rates":[],"audit":[]}""")
        fun open() = TelegramIdentityService(TelegramIdentityStore(root), TestTelegramConfig(identityEnabled = true), { 2_000L })
        val config = TestPortalBridgeConfig()
        val requests = mutableListOf<String>()
        var response = body(telegram)
        val bridge = PortalBridgeService(
            config, mockk<Logger>(relaxed = true),
            responseTransport = PortalHttpResponseTransport { endpoint, token, timeout, maxBytes, json ->
                endpoint.toString() shouldBe config.baseUrl + "/api/v1/integrations/identities"
                token shouldBe config.bridgeToken
                timeout shouldBe config.requestTimeoutMillis
                maxBytes shouldBe MAX_SIGNUP_RESPONSE_BYTES
                requests += requireNotNull(json)
                CompletableFuture.completedFuture(PortalHttpResponse(201, response))
            },
        )
        fun sync(service: TelegramIdentityService) {
            val snapshot = requireNotNull(service.portalSnapshot())
            bridge.publishIdentitySnapshot(
                TELEGRAM, 2_000L + requests.size, snapshot, service::importPortalSignups,
            ) shouldBe true
            bridge.inFlightCount() shouldBe 0
        }

        sync(open())
        val firstRequest = JsonParser.parseString(requests.single()).asJsonObject
        firstRequest["provider"].asString shouldBe "telegram"
        firstRequest["capturedAt"].asLong shouldBe 2_000L
        firstRequest["acceptSignups"].asBoolean shouldBe true
        firstRequest["identities"].asJsonArray.size() shouldBe 0
        firstRequest.has("signupRevocations") shouldBe false
        val restored = open()
        val link = requireNotNull(restored.findByPlayerUuid(uuid))
        link.telegramUserId shouldBe 123456789L
        link.telegramUsername shouldBe null
        link.playerName shouldBe "NewPlayer"
        link.linkedAt shouldBe telegram.linkedAt
        link.updatedAt shouldBe telegram.updatedAt
        Files.setLastModifiedTime(path, FileTime.fromMillis(1_000))
        sync(restored)
        Files.getLastModifiedTime(path) shouldBe FileTime.fromMillis(1_000)
        JsonParser.parseString(requests.last()).asJsonObject["identities"].asJsonArray.single() shouldBe
            Common.gson.toJsonTree(telegram)

        restored.unlinkByTelegram(link.telegramUserId) shouldBe TelegramUnlinkResult.Unlinked(link)
        // The next successful exchange can be delayed beyond the entire normal audit retention window.
        TelegramIdentityStore(root).mutate { state ->
            state.audit = MutableList(2_000) { StoredTelegramIdentityAudit(2_100L + it, "challenge", "issued") }
        }
        sync(open())
        open().findByPlayerUuid(uuid) shouldBe null
        val lastRequest = JsonParser.parseString(requests.last()).asJsonObject
        lastRequest["identities"].asJsonArray.size() shouldBe 0
        lastRequest["signupRevocations"].asJsonArray.single() shouldBe
            Common.gson.toJsonTree(PortalSignupReceipt(telegram.providerUserId, uuid.toString(), 2_000L))
        response = """{"applied":false}"""
        sync(open())
        response = """{"applied":true}"""
        sync(open())
        open().portalSnapshot()?.signupRevocations?.size shouldBe 1
        response = body()
        sync(open())
        open().portalSnapshot()?.receipts shouldBe emptyList()
        sync(open())
        JsonParser.parseString(requests.last()).asJsonObject.has("signupRevocations") shouldBe false
    }

    "Discord never transfers either side, overwrites a case collision or revives an unlinked signup" {
        val root = Files.createTempDirectory("portal-discord")
        val path = root.resolve("data/discord-identities.json")
        val config = verificationConfig(root)
        Files.createDirectories(path.parent)
        Files.writeString(path, """{"schemaVersion":1,"links":[],"challenges":[],"issueRates":[],"attemptRates":[],"audit":[]}""")
        fun open() = DiscordIdentityService(DiscordIdentityStore(path), config, clock = { 2_000L })
        fun batch(row: PortalExternalIdentity) = PortalSignupBatch(listOf(row))
        val service = open()
        val issued = service.issueLinkChallenge(otherUuid, "OtherPlayer") as DiscordChallengeIssueResult.Issued
        val otherId = "900000000000000002"
        val existing = service.completeChallenge(issued.code, otherId) as DiscordChallengeCompletionResult.Linked
        val other = discord.copy(providerUserId = otherId, minecraftUuid = otherUuid, minecraftName = "OtherPlayer")
        val alternate = discord.copy(
            minecraftUuid = UUID.fromString("cca8e789-506c-32b3-b1a6-886d1281c544"),
            minecraftName = "newplayer",
            providerUserId = "900000000000000003",
        )
        service.importPortalSignups(batch(discord.copy(providerUserId = otherId))) shouldBe PortalSignupResult(0, 1, true)
        service.importPortalSignups(batch(other.copy(providerUserId = discord.providerUserId))) shouldBe PortalSignupResult(0, 1, true)
        service.findByPlayerUuid(otherUuid) shouldBe existing.link
        val rejected = requireNotNull(service.portalSnapshot()).signupRevocations
        rejected.size shouldBe 2
        service.importPortalSignups(PortalSignupBatch(listOf(discord), rejected)) shouldBe PortalSignupResult(1, 0, true)
        val restored = open()
        restored.importPortalSignups(batch(alternate)) shouldBe PortalSignupResult(0, 1, true)
        val nameConflict = PortalSignupReceipt(alternate.providerUserId, alternate.minecraftUuid.toString(), 2_000L)
        open().portalSnapshot()?.signupRevocations shouldBe listOf(nameConflict)
        restored.importPortalSignups(batch(alternate)) shouldBe PortalSignupResult(0, 1)
        restored.importPortalSignups(batch(discord.copy(updatedAt = 1_999L))) shouldBe PortalSignupResult(0, 0)
        restored.portalSnapshot()?.identities?.last() shouldBe discord
        val link = requireNotNull(restored.findByDiscordUserId(discord.providerUserId))
        restored.completeUnlink(uuid, discord.providerUserId) shouldBe DiscordUnlinkResult.Unlinked(link)
        restored.completeUnlink(otherUuid, otherId) shouldBe DiscordUnlinkResult.Unlinked(existing.link)
        val restarted = open()
        restarted.importPortalSignups(batch(discord)) shouldBe PortalSignupResult(0, 1)
        restarted.allLinks() shouldBe emptyList()
        restarted.portalSnapshot()?.signupRevocations shouldBe
            listOf(PortalSignupReceipt(discord.providerUserId, uuid.toString(), 2_000L), nameConflict)
    }

    "a manual Telegram link already unlinked before the first offer sends the audit time even after rotation" {
        val root = Files.createTempDirectory("portal-manual-telegram")
        var now = 2_000L
        fun open() = TelegramIdentityService(TelegramIdentityStore(root), TestTelegramConfig(identityEnabled = true), { now })
        val service = open()
        val code = (service.issueChallenge(uuid, telegram.minecraftName) as TelegramChallengeIssueResult.Issued).code
        service.completeChallenge(code, telegram.providerUserId.toLong(), null, "Manual") as TelegramChallengeCompletionResult.Linked
        now = 2_345L
        service.unlinkByPlayer(uuid) as TelegramUnlinkResult.Unlinked
        now = 8_000L
        val offer = PortalSignupBatch(listOf(telegram))
        service.importPortalSignups(offer) shouldBe PortalSignupResult(0, 1, true)
        TelegramIdentityStore(root).mutate { state ->
            state.audit = MutableList(2_000) { StoredTelegramIdentityAudit(9_000L + it, "challenge", "issued") }
        }
        val restarted = open()
        restarted.importPortalSignups(offer) shouldBe PortalSignupResult(0, 1)
        restarted.findByPlayerUuid(uuid) shouldBe null
        val sent = requireNotNull(restarted.portalSnapshot())
        sent.signupRevocations shouldBe listOf(PortalSignupReceipt(telegram.providerUserId, uuid.toString(), 2_345L))
        restarted.importPortalSignups(PortalSignupBatch(emptyList(), sent.receipts)) shouldBe PortalSignupResult(0, 0, true)
        open().portalSnapshot()?.signupRevocations shouldBe emptyList()
    }

    "a matching manual Discord link is tracked until confirmation without replacing the manual link" {
        val root = Files.createTempDirectory("portal-manual-discord")
        val path = root.resolve("data/discord-identities.json")
        val config = verificationConfig(root)
        fun open() = DiscordIdentityService(DiscordIdentityStore(path), config, clock = { 2_000L })
        val service = open()
        val code = (service.issueLinkChallenge(uuid, discord.minecraftName) as DiscordChallengeIssueResult.Issued).code
        val link = (service.completeChallenge(code, discord.providerUserId) as DiscordChallengeCompletionResult.Linked).link
        val offer = PortalSignupBatch(listOf(discord))
        service.importPortalSignups(offer) shouldBe PortalSignupResult(0, 0, true)
        val restored = open()
        restored.portalSnapshot()?.receipts shouldBe listOf(PortalSignupReceipt(discord.providerUserId, uuid.toString()))
        restored.findByPlayerUuid(uuid) shouldBe link
        restored.importPortalSignups(offer) shouldBe PortalSignupResult(0, 0)
        restored.completeUnlink(uuid, discord.providerUserId) shouldBe DiscordUnlinkResult.Unlinked(link)
        open().portalSnapshot()?.signupRevocations shouldBe listOf(PortalSignupReceipt(discord.providerUserId, uuid.toString(), 2_000L))
    }

    "Discord leaves overflow pending until a complete snapshot has room again" {
        val root = Files.createTempDirectory("portal-discord-capacity")
        val store = DiscordIdentityStore(root.resolve("data/discord-identities.json"))
        store.mutate { state ->
            repeat(9_999) { index ->
                state.links += StoredDiscordIdentityLink(
                    UUID(0L, index.toLong()).toString(), "Player$index", (800000000000000000L + index).toString(), 1L, 1L,
                )
            }
        }
        val service = DiscordIdentityService(store, verificationConfig(root), clock = { 2_000L })
        val next = discord.copy(providerUserId = "900000000000000002", minecraftUuid = otherUuid, minecraftName = "OtherPlayer")
        service.importPortalSignups(PortalSignupBatch(listOf(discord, next))) shouldBe
            PortalSignupResult(1, 0, deferred = 1)
        val full = requireNotNull(service.portalSnapshot())
        full.identities.size shouldBe 10_000
        full.receipts shouldBe listOf(PortalSignupReceipt(discord.providerUserId, uuid.toString()))
        service.importPortalSignups(PortalSignupBatch(listOf(next), full.receipts)) shouldBe
            PortalSignupResult(0, 0, changed = true, deferred = 1)
        service.portalSnapshot()?.receipts shouldBe emptyList()
        service.findByPlayerUuid(otherUuid) shouldBe null
        service.completeUnlink(UUID(0L, 1L), "800000000000000001") as DiscordUnlinkResult.Unlinked
        service.importPortalSignups(PortalSignupBatch(listOf(next)))?.added shouldBe 1
        service.portalSnapshot()?.identities?.size shouldBe 10_000
    }

    "an applied mirror retires the receipt and later ordinary unlink remains authoritative" {
        val root = Files.createTempDirectory("portal-confirm")
        val service = TelegramIdentityService(TelegramIdentityStore(root), TestTelegramConfig(identityEnabled = true), { 2_000L })
        val replay = PortalSignupBatch(listOf(telegram))
        service.importPortalSignups(replay) shouldBe PortalSignupResult(1, 0)
        val sent = requireNotNull(service.portalSnapshot())
        sent.identities shouldBe listOf(telegram)
        service.importPortalSignups(PortalSignupBatch(emptyList(), sent.receipts)) shouldBe PortalSignupResult(0, 0, true)
        service.portalSnapshot()?.receipts shouldBe emptyList()
        service.unlinkByPlayer(uuid) as TelegramUnlinkResult.Unlinked
        service.portalSnapshot()?.signupRevocations shouldBe emptyList()
        service.importPortalSignups(replay) shouldBe PortalSignupResult(0, 1, true)
        service.portalSnapshot()?.signupRevocations shouldBe listOf(PortalSignupReceipt(telegram.providerUserId, uuid.toString(), 2_000L))
    }

    "failed persistence exposes neither a link nor a receipt and the next delivery retries" {
        val root = Files.createTempDirectory("portal-write-failure")
        val path = root.resolve("data/discord-identities.json")
        val service = DiscordIdentityService(DiscordIdentityStore(path), verificationConfig(root), clock = { 2_000L })
        val batch = PortalSignupBatch(listOf(discord))
        Files.createDirectory(path)
        service.importPortalSignups(batch) shouldBe null
        service.portalSnapshot() shouldBe PortalIdentitySnapshot(emptyList())
        Files.delete(path)
        service.importPortalSignups(batch) shouldBe PortalSignupResult(1, 0)
        service.portalSnapshot()?.identities shouldBe listOf(discord)
    }

    "one in-flight exchange per provider, independent replies, failure release and no late import on close" {
        var pending = CompletableFuture<PortalHttpResponse>()
        val bridge = PortalBridgeService(
            TestPortalBridgeConfig(maxInFlight = 2), mockk<Logger>(relaxed = true),
            responseTransport = PortalHttpResponseTransport { _, _, _, _, _ -> pending },
        )
        val delivered = mutableListOf<PortalExternalIdentity>()
        fun sync(provider: PortalIdentityProvider) = bridge.publishIdentitySnapshot(provider, 2_000L, PortalIdentitySnapshot(emptyList())) {
            delivered.addAll(it.signups)
            PortalSignupResult(it.signups.size, 0)
        }

        sync(DISCORD) shouldBe true
        sync(DISCORD) shouldBe false
        val first = pending
        pending = CompletableFuture()
        sync(TELEGRAM) shouldBe true
        bridge.inFlightCount() shouldBe 2
        pending.complete(PortalHttpResponse(201, body(telegram)))
        first.complete(PortalHttpResponse(503, body(discord)))
        delivered shouldBe listOf(telegram)
        bridge.inFlightCount() shouldBe 0
        pending = CompletableFuture.failedFuture(IllegalStateException("test"))
        sync(DISCORD) shouldBe true
        pending = CompletableFuture()
        sync(DISCORD) shouldBe true
        bridge.close()
        pending.complete(PortalHttpResponse(201, body(discord)))
        delivered shouldBe listOf(telegram)
        bridge.inFlightCount() shouldBe 0
        sync(DISCORD) shouldBe false
    }
})
