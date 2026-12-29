package ru.arc.velocity.listeners

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.slf4j.Logger
import java.net.InetAddress
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

internal const val MIRROR_BASE = "https://192.0.2.10"
internal const val PACK_ROOT = "https://storage.yandexcloud.net/ruscraftinresources/"
internal val MIRROR_HASH = "45".repeat(20)
internal const val MIRROR_NAME = "RusCraftingResource.zip"
private val FILES = listOf("", "-1.21.11", "-26.1", "-26.2", "-26.3").map { "RusCraftingResource$it.zip" }
private val MANIFEST = FILES.joinToString("") { "$MIRROR_HASH 1234 $it\n" }
private val LOG = mockk<Logger>(relaxed = true)

private fun networks(now: Instant) = """{
    "status":"ok","data":{"query_time":"${LocalDateTime.ofInstant(now.minusSeconds(60), ZoneOffset.UTC)}",
    "resources":{"ipv4":["198.51.100.128/25","198.51.100.0/24","198.51.100.0/26"],"ipv6":["2001:db8:1::/48"]}}
}""".toByteArray()

internal fun readyMirror(now: Instant = Instant.now()) = PackMirrorCatalog(MIRROR_BASE).also { mirror ->
    mirror.refresh(now, { url, _ ->
        when (url) {
            UkraineNetworks.SOURCE -> PackResponse(networks(now))
            "$MIRROR_BASE/packs/manifest.txt" -> PackResponse(MANIFEST.toByteArray())
            else -> error("unexpected URL $url")
        }
    }, { 1234L }, LOG)
}

class PackMirrorTest : FreeSpec({
    val now = Instant.parse("2026-12-29T12:00:00Z")
    fun ip(value: String) = InetAddress.ofLiteral(value)
    val ua = ip("198.51.100.44")
    val source = PACK_ROOT + MIRROR_NAME

    "routes only exact, live versions on UA IPv4 and IPv6, including both ends of a range" {
        val catalog = readyMirror(now)
        for (addr in listOf("198.51.100.0", "198.51.100.255", "2001:db8:1::", "2001:db8:1:ffff:ffff:ffff:ffff:ffff")) {
            for (file in FILES) {
                catalog.target(ip(addr), PACK_ROOT + file, MIRROR_HASH, now) shouldBe
                    "$MIRROR_BASE/packs/$MIRROR_HASH/$file"
            }
        }
        for (other in listOf("198.51.99.255", "198.51.101.0", "2001:db8:2::", "127.0.0.1", "10.1.2.3")) {
            catalog.target(ip(other), source, MIRROR_HASH, now) shouldBe null
        }
        catalog.target(null, source, MIRROR_HASH, now) shouldBe null
        catalog.target(ua, source, "00".repeat(20), now) shouldBe null
        catalog.target(ua, "https://example.org/$MIRROR_NAME", MIRROR_HASH, now) shouldBe null
        catalog.target(ua, source + "?unexpected", MIRROR_HASH, now) shouldBe null
        catalog.target(ua, source, MIRROR_HASH, now.plusSeconds(90)) shouldBe null
    }

    "a trusted on-demand mirror serves a newly pinned hash while warming, never a stale or arbitrary URL" {
        val catalog = readyMirror(now)
        val newHash = "ab".repeat(20)
        val later = now.plusSeconds(30)
        catalog.target(ua, source, newHash, now) shouldBe null
        catalog.refresh(later, { _, _ -> PackResponse(MANIFEST.toByteArray(), true) }, { 1234L }, LOG)
        catalog.target(ua, source, newHash, later) shouldBe "$MIRROR_BASE/packs/$newHash/$MIRROR_NAME"
        catalog.target(ip("192.0.2.3"), source, newHash, later) shouldBe null
        catalog.target(ua, source, "../other", later) shouldBe null
        catalog.target(ua, source + "/other.zip", newHash, later) shouldBe null
        catalog.refresh(later, { _, _ -> PackResponse(MANIFEST.toByteArray()) }, { 1234L }, LOG)
        catalog.target(ua, source, newHash, later) shouldBe null
    }

    "a missing or malformed set or a failed HEAD disables routing immediately" {
        for (bad in listOf("", MANIFEST + MANIFEST, MANIFEST.replace("-26.3", "-26.1"),
                MANIFEST.replace("26.3", "../bad"), MANIFEST.replaceFirst("1234", "1235"))) {
            val catalog = readyMirror(now)
            shouldThrow<IllegalArgumentException> {
                catalog.refresh(now, { _, _ -> PackResponse(bad.toByteArray()) }, { 1234L }, LOG)
            }
            catalog.target(ua, source, MIRROR_HASH, now) shouldBe null
        }
        val catalog = readyMirror(now)
        shouldThrow<java.io.IOException> {
            catalog.refresh(now, { _, _ -> PackResponse(MANIFEST.toByteArray()) }, { throw java.io.IOException() }, LOG)
        }
        catalog.ready(now) shouldBe false
    }

    "bulk lookup is cached off the player path and stale allocations cannot route" {
        val catalog = readyMirror(now)
        var requests = 0
        fun refresh(time: Instant) {
            catalog.refresh(time, { url, _ ->
                if (url == UkraineNetworks.SOURCE) {
                    requests++
                    error("RIPE unavailable")
                }
                PackResponse(MANIFEST.toByteArray())
            }, { 1234L }, LOG)
        }
        refresh(now.plusSeconds(30))
        requests shouldBe 0
        refresh(now.plusSeconds(43200))
        requests shouldBe 1
        catalog.ready(now.plusSeconds(43200)) shouldBe true
        refresh(now.plusSeconds(604800))
        catalog.ready(now.plusSeconds(604800)) shouldBe false
        catalog.target(ua, source, MIRROR_HASH, now.plusSeconds(604800)) shouldBe null
        shouldThrow<IllegalArgumentException> {
            UkraineNetworks.parse(networks(now).decodeToString().replace("198.51.100.0/24", "0.0.0.0/0").toByteArray(), now)
        }
    }

    "invalid mirror destinations cannot turn refresh into an arbitrary URL fetch" {
        for (url in listOf("http://192.0.2.1", "https://localhost", "https://127.0.0.1", "https://10.0.0.1",
                "https://192.0.2.1:8080", "https://192.0.2.1/service")) {
            shouldThrow<IllegalArgumentException> { PackMirrorCatalog(url) }
        }
    }
})
