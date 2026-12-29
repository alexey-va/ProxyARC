package ru.arc.portal

import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.slf4j.Logger
import ru.arc.skins.WardrobeChanges
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO

class PortalSkinOutboxTest : FreeSpec({
    "modern and legacy PNGs use the expected model and byte-preserving padded Base64" {
        val png = testPng(64)
        val job = decodePortalSkinJobs(batch(Base64.getEncoder().encodeToString(png), "slim")).single()
        val upload = job.change as PortalSkinChange.Upload
        job.uuid shouldBe UUID.fromString(PLAYER)
        job.revision shouldBe UUID.fromString(REVISION)
        upload.model shouldBe PortalSkinModel.SLIM
        upload.png.contentEquals(png) shouldBe true

        val legacy = Base64.getEncoder().encodeToString(testPng(32))
        (decodePortalSkinJobs(batch(legacy, "classic")).single().change as PortalSkinChange.Upload).model shouldBe PortalSkinModel.CLASSIC
        decodePortalSkinJobs(batch(legacy, "slim")).single().change shouldBe PortalSkinChange.Invalid
        decodePortalSkinJobs(batch("YWJj", "classic")).single().change shouldBe PortalSkinChange.Invalid
        decodePortalSkinJobs(batch()).single().change shouldBe PortalSkinChange.Reset
    }

    "the wire rejects noncanonical identity and duplicated player or revision" {
        shouldThrow<IllegalArgumentException> {
            decodePortalSkinJobs(batch().replace(REVISION, REVISION.uppercase()))
        }
        val row = batch().substringAfter('[').substringBeforeLast(']')
        shouldThrow<IllegalArgumentException> {
            decodePortalSkinJobs("""{"skins":[$row,$row]}""")
        }
    }

    "a cabinet view and a game save coalesce and retries always read the latest selection" {
        val uuid = UUID.fromString(PLAYER)
        var clock = 12345L
        val changes = WardrobeChanges { clock }
        changes.saved(uuid)
        var refresh = true
        var cleared = false
        val bodies = mutableListOf<String>()
        val bridge = PortalBridgeService(
            config = TestPortalBridgeConfig(),
            logger = mockk<Logger>(relaxed = true),
            responseTransport = PortalHttpResponseTransport { _, _, _, _, _ ->
                val body = if (refresh) """{"skins":[], "refresh":["$PLAYER"]}""" else """{"skins":[]}"""
                refresh = false
                CompletableFuture.completedFuture(PortalHttpResponse(200, body))
            },
            transport = PortalHttpTransport { endpoint, token, body, _ ->
                endpoint.path shouldBe "/api/v1/integrations/skins/current"
                token shouldBe TestPortalBridgeConfig().bridgeToken
                bodies += body
                if (bodies.size == 2) changes.saved(uuid) // Another save during a successful POST.
                CompletableFuture.completedFuture(if (bodies.size == 1) 503 else 204)
            },
        )
        val outbox = PortalSkinOutbox(
            bridge, mockk<Logger>(relaxed = true), AtomicBoolean(), { true },
            { _, _, _ -> error("a preview must never deliver a job") },
            clock = { clock },
            selection = {
                if (cleared) PortalSkinSelection(it, "empty")
                else PortalSkinSelection(it, "wardrobe", PortalSkinTexture("b".repeat(63), PortalSkinModel.SLIM))
            },
            changes = changes,
        )
        outbox.poll()
        outbox.poll()
        bodies.size shouldBe 1
        val first = JsonParser.parseString(bodies.first()).asJsonObject.getAsJsonArray("selections").single().asJsonObject
        first.keySet() shouldBe setOf("source", "uuid", "textureHash", "model", "observedAt")
        first["source"].asString shouldBe "wardrobe"
        first["textureHash"].asString shouldBe "b".repeat(63)
        first["model"].asString shouldBe "slim"
        cleared = true
        clock += 30000L
        outbox.poll()
        changes.pending().size shouldBe 1
        val reset = JsonParser.parseString(bodies.last()).asJsonObject.getAsJsonArray("selections").single().asJsonObject
        reset.keySet() shouldBe setOf("source", "uuid", "observedAt")
        reset["source"].asString shouldBe "empty"
        outbox.poll()
        changes.pending().size shouldBe 0
        outbox.poll()
        bodies.size shouldBe 3
        refresh = true
        outbox.poll()
        bodies.size shouldBe 4
    }

    "startup retries unresolved profiles without interpreting an unavailable property as a reset" {
        var requests = 0
        var sent = 0
        val bridge = PortalBridgeService(
            config = TestPortalBridgeConfig(),
            logger = mockk<Logger>(relaxed = true),
            responseTransport = PortalHttpResponseTransport { endpoint, _, _, _, _ ->
                val body = if (endpoint.query == "refresh=recent") {
                    requests++
                    """{"skins":[], "refresh":["$PLAYER"]}"""
                } else """{"skins":[]}"""
                CompletableFuture.completedFuture(PortalHttpResponse(200, body))
            },
            transport = PortalHttpTransport { _, _, _, _ ->
                sent++
                CompletableFuture.completedFuture(204)
            },
        )
        val outbox = PortalSkinOutbox(bridge, mockk<Logger>(relaxed = true), AtomicBoolean(), { true },
            { _, _, _ -> error("no job") },
            selection = { if (requests < 2) null else PortalSkinSelection(it, "empty") },
            changes = WardrobeChanges(),
        )
        repeat(4) { outbox.poll() }
        requests shouldBe 2
        sent shouldBe 1
    }

    "a pending job retries its acknowledgement then reconciles the actual stored skin" {
        val uuid = UUID.fromString(PLAYER)
        val changes = WardrobeChanges()
        var clock = 10L
        var attempts = 0
        var writes = 0
        var reconciled = 0
        val service = PortalBridgeService(
            config = TestPortalBridgeConfig(),
            logger = mockk<Logger>(relaxed = true),
            transport = PortalHttpTransport { endpoint, _, _, _ ->
                if (endpoint.path.endsWith("/ack")) {
                    if (++attempts == 1) changes.saved(uuid)
                    CompletableFuture.completedFuture(if (attempts == 1) 503 else 204)
                } else {
                    reconciled++
                    CompletableFuture.completedFuture(204)
                }
            },
            responseTransport = PortalHttpResponseTransport { _, _, _, _, _ ->
                val response = batch().replaceFirst("{\"revision", "{\"queuedAt\":1,\"previousHash\":null,\"revision")
                CompletableFuture.completedFuture(PortalHttpResponse(200, response))
            },
        )
        val outbox = PortalSkinOutbox(service, mockk<Logger>(relaxed = true), AtomicBoolean(), { true },
            { job, _, _ ->
                job.queuedAt shouldBe 1L
                writes++
                PortalSkinAck(PortalSkinStatus.APPLIED)
            },
            clock = { clock }, selection = { PortalSkinSelection(it, "empty") }, changes = changes,
        )
        outbox.poll()
        changes.pending().size shouldBe 1
        clock += 30000
        outbox.poll()
        writes shouldBe 1
        reconciled shouldBe 2
        changes.pending().size shouldBe 0
    }

    "unresolvable profiles cannot starve the next player" {
        val changes = WardrobeChanges()
        repeat(12) { changes.saved(UUID.randomUUID()) }
        val good = UUID.randomUUID()
        changes.saved(good)
        repeat(3) { changes.pending().forEach { (uuid, change) -> changes.unavailable(uuid, change) } }
        changes.pending().keys shouldBe setOf(good)
    }

    "a lost acknowledgement retries the exact payload without repeating delivery" {
        var clock = 10000L
        var acknowledgements = 0
        var delivered = 0
        val checks = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        val service = PortalBridgeService(
            config = TestPortalBridgeConfig(),
            logger = mockk<Logger>(relaxed = true),
            transport = PortalHttpTransport { endpoint, token, body, _ ->
                endpoint.path shouldBe "$PATH/$REVISION/ack"
                token shouldBe TestPortalBridgeConfig().bridgeToken
                bodies += body
                acknowledgements++
                CompletableFuture.completedFuture(if (acknowledgements == 1) 503 else 204)
            },
            responseTransport = PortalHttpResponseTransport { endpoint, token, _, maxBytes, _ ->
                token shouldBe TestPortalBridgeConfig().bridgeToken
                checks += endpoint.path
                val initial = endpoint.path == PATH
                maxBytes shouldBe if (initial) MAX_SKIN_OUTBOX_RESPONSE_BYTES else 1024
                CompletableFuture.completedFuture(
                    if (initial) PortalHttpResponse(200, batch()) else PortalHttpResponse(204, ""),
                )
            },
        )
        val outbox = PortalSkinOutbox(
            bridge = service,
            logger = mockk<Logger>(relaxed = true),
            busy = AtomicBoolean(),
            isCurrent = { true },
            deliver = { _, _, pending ->
                pending() shouldBe true
                delivered++
                PortalSkinAck(PortalSkinStatus.APPLIED)
            },
            clock = { clock },
        )
        outbox.poll()
        outbox.poll()
        checks shouldBe listOf(PATH, "$PATH/$REVISION")
        delivered shouldBe 1
        acknowledgements shouldBe 1

        clock += 30000L
        outbox.poll()
        checks shouldBe listOf(PATH, "$PATH/$REVISION", PATH)
        delivered shouldBe 1
        acknowledgements shouldBe 2
        bodies.distinct().map { JsonParser.parseString(it).asJsonObject.keySet() } shouldBe listOf(setOf("status"))
        JsonParser.parseString(bodies[0]).asJsonObject["status"].asString shouldBe "applied"
    }

    "a superseded revision cannot write or acknowledge and another poll is allowed immediately" {
        var proofs = 0
        var writes = 0
        val service = PortalBridgeService(
            config = TestPortalBridgeConfig(),
            logger = mockk<Logger>(relaxed = true),
            transport = PortalHttpTransport { _, _, _, _ -> error("stale revision was acknowledged") },
            responseTransport = PortalHttpResponseTransport { endpoint, _, _, _, _ ->
                if (endpoint.path == PATH) {
                    CompletableFuture.completedFuture(PortalHttpResponse(200, batch()))
                } else {
                    proofs++
                    CompletableFuture.completedFuture(PortalHttpResponse(404, ""))
                }
            },
        )
        val outbox = PortalSkinOutbox(
            service,
            mockk<Logger>(relaxed = true),
            AtomicBoolean(),
            { true },
            { _, _, pending ->
                if (pending()) {
                    writes++
                    PortalSkinAck(PortalSkinStatus.APPLIED)
                } else {
                    null
                }
            },
        )
        outbox.poll()
        outbox.poll()
        proofs shouldBe 2
        writes shouldBe 0
    }
})

private const val PATH = "/api/v1/integrations/skins/outbox"
private const val PLAYER = "01234567-89ab-cdef-0123-456789abcdef"
private const val REVISION = "f0ab6167-8c0d-4fcb-b48f-0123456789ab"

private fun batch(encoded: String? = null, model: String? = null): String {
    val png = encoded?.let { JsonPrimitive(it).toString() } ?: "null"
    val variant = model?.let { JsonPrimitive(it).toString() } ?: "null"
    return """{"skins":[{"revision":"$REVISION","uuid":"$PLAYER","png":$png,"model":$variant}]}"""
}

private fun testPng(height: Int): ByteArray = ByteArrayOutputStream().use { output ->
    check(ImageIO.write(BufferedImage(64, height, BufferedImage.TYPE_INT_ARGB), "png", output))
    output.toByteArray()
}
