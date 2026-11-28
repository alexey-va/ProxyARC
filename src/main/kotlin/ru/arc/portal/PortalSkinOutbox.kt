package ru.arc.portal

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.slf4j.Logger
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

private const val MAX_SKIN_BYTES = 64 * 1024
private const val MAX_SKIN_BATCH = 4
private const val SKIN_RETRY_DELAY_MILLIS = 30_000L
private val PNG_SIGNATURE = 0x89504e470d0a1a0auL.toLong()
private const val PNG_IHDR = 0x49484452
internal const val MAX_SKIN_OUTBOX_RESPONSE_BYTES = 384 * 1024

internal enum class PortalSkinModel(val wireValue: String) {
    CLASSIC("classic"),
    SLIM("slim"),
}

internal sealed interface PortalSkinChange {
    data class Upload(val png: ByteArray, val model: PortalSkinModel) : PortalSkinChange
    data object Reset : PortalSkinChange
    data object Invalid : PortalSkinChange
}

internal data class PortalSkinJob(val revision: UUID, val uuid: UUID, val change: PortalSkinChange)

internal enum class PortalSkinStatus(val wireValue: String) {
    APPLIED("applied"),
    FORBIDDEN("forbidden"),
    CONFLICT("conflict"),
    FAILED("failed"),
}

internal data class PortalSkinTexture(val hash: String, val model: PortalSkinModel)

internal data class PortalSkinAck(val status: PortalSkinStatus, val texture: PortalSkinTexture? = null) {
    fun payload(): Map<String, String> = buildMap {
        put("status", status.wireValue)
        texture?.let {
            put("textureHash", it.hash)
            put("model", it.model.wireValue)
        }
    }
}

/** The storage selection observed before calling the signing service, retained through retries of this batch. */
internal class PortalSkinAttempt {
    var expectedSelection: String? = null
    var acknowledgement: PortalSkinAck? = null
}

/** Drains the website's bounded outbox on an async task, with one worker across proxy reloads. */
internal class PortalSkinOutbox(
    private val bridge: PortalBridgeService,
    private val logger: Logger,
    private val busy: AtomicBoolean,
    private val isCurrent: () -> Boolean,
    private val deliver: (PortalSkinJob, PortalSkinAttempt, () -> Boolean) -> PortalSkinAck?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val attempts = mutableMapOf<UUID, PortalSkinAttempt>()
    private var retryAfter = 0L

    fun poll() {
        if (!isCurrent() || !busy.compareAndSet(false, true)) return
        try {
            if (clock() < retryAfter) return
            val failure = try {
                drain()
            } catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                error.javaClass.simpleName
            } catch (error: LinkageError) {
                error.javaClass.simpleName
            }
            if (failure != null && isCurrent()) {
                retryAfter = clock() + SKIN_RETRY_DELAY_MILLIS
                logger.warn("Portal skin delivery pending reason={}", failure)
            }
        } finally {
            busy.set(false)
        }
    }

    private fun drain(): String? {
        val response = bridge.readSkinOutbox()
        if (response.statusCode != 200) return "outbox-http-${response.statusCode}"
        val jobs = decodePortalSkinJobs(response.body)
        attempts.keys.retainAll(jobs.mapTo(mutableSetOf()) { it.revision })
        var failure: String? = null
        for (job in jobs) {
            if (!isCurrent()) break
            try {
                failure = deliverAndAcknowledge(job) ?: failure
            } catch (error: Exception) {
                if (error is InterruptedException) throw error
                failure = error.javaClass.simpleName
            }
        }
        return failure
    }

    private fun deliverAndAcknowledge(job: PortalSkinJob): String? {
        val attempt = attempts.getOrPut(job.revision, ::PortalSkinAttempt)
        var superseded = false
        val outcome = attempt.acknowledgement ?: when (job.change) {
            PortalSkinChange.Invalid -> PortalSkinAck(PortalSkinStatus.FAILED)
            else -> deliver(job, attempt) {
                if (!isCurrent()) false else when (val status = bridge.readSkinOutbox(job.revision).statusCode) {
                    204 -> isCurrent()
                    404 -> {
                        superseded = true
                        false
                    }
                    else -> error("Unexpected skin outbox revision status $status")
                }
            }
        }
        if (superseded || !isCurrent()) return null
        if (outcome == null) return "delivery-unavailable"

        attempt.acknowledgement = outcome
        return when (val status = bridge.acknowledgeSkin(job.revision, outcome)) {
            in 200..299, 409 -> {
                attempts.remove(job.revision)
                null
            }
            else -> "ack-http-$status"
        }
    }
}

internal fun decodePortalSkinJobs(body: String): List<PortalSkinJob> {
    require(body.toByteArray(Charsets.UTF_8).size <= MAX_SKIN_OUTBOX_RESPONSE_BYTES)
    val jobs = JsonParser.parseString(body).asJsonObject.getAsJsonArray("skins")
    require(jobs.size() <= MAX_SKIN_BATCH)
    val revisions = mutableSetOf<UUID>()
    val players = mutableSetOf<UUID>()
    return jobs.map { element ->
        val row = element.asJsonObject
        val revision = row.string("revision").toCanonicalUuid()
        val uuid = row.string("uuid").toCanonicalUuid()
        require(revisions.add(revision) && players.add(uuid))
        PortalSkinJob(revision, uuid, decodeSkinChange(row))
    }
}

private fun decodeSkinChange(row: JsonObject): PortalSkinChange {
    val model = row["model"]
    val png = row["png"]
    if (model?.isJsonNull == true && png?.isJsonNull == true) return PortalSkinChange.Reset
    return try {
        val modelName = model.strictString()
        val variant = PortalSkinModel.entries.firstOrNull { it.wireValue == modelName } ?: return PortalSkinChange.Invalid
        val base64 = png.strictString()
        require(base64.length in 4..((MAX_SKIN_BYTES + 2) / 3 * 4))
        val bytes = Base64.getDecoder().decode(base64)
        require(bytes.size <= MAX_SKIN_BYTES && Base64.getEncoder().encodeToString(bytes) == base64)
        require(bytes.size >= 33)
        val header = ByteBuffer.wrap(bytes)
        require(header.long == PNG_SIGNATURE)
        require(header.int == 13 && header.int == PNG_IHDR)
        val width = header.int
        val height = header.int
        require(width == 64 && (height == 64 || height == 32 && variant == PortalSkinModel.CLASSIC))
        PortalSkinChange.Upload(bytes, variant)
    } catch (_: IllegalArgumentException) {
        PortalSkinChange.Invalid
    }
}

private fun JsonObject.string(name: String): String = this[name].strictString()

private fun JsonElement?.strictString(): String {
    require(this != null && isJsonPrimitive && asJsonPrimitive.isString)
    return asString
}

private fun String.toCanonicalUuid(): UUID = UUID.fromString(this).also { require(it.toString() == this) }
