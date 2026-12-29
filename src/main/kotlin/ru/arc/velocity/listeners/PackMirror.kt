package ru.arc.velocity.listeners

import com.fasterxml.jackson.databind.ObjectMapper
import com.velocitypowered.api.proxy.ProxyServer
import org.slf4j.Logger
import ru.arc.config.ProxyConfigs
import ru.arc.core.ScheduledTask
import ru.arc.core.TaskScheduler
import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean

/** Bulk allocation data only. Player IPs never leave the proxy for country lookup. */
internal class UkraineNetworks private constructor(
    private val v4: TreeMap<BigInteger, BigInteger>,
    private val v6: TreeMap<BigInteger, BigInteger>,
    private val expires: Instant,
) {
    fun fresh(now: Instant) = now < expires

    fun contains(address: InetAddress, now: Instant): Boolean {
        if (now >= expires || address.isAnyLocalAddress || address.isLoopbackAddress ||
            address.isSiteLocalAddress || address.isLinkLocalAddress || address.isMulticastAddress) return false
        val ip = BigInteger(1, address.address)
        val ranges = if (address is Inet4Address) v4 else v6
        return ranges.floorEntry(ip)?.value?.let { ip <= it } == true
    }

    companion object {
        const val SOURCE = "https://stat.ripe.net/data/country-resource-list/data.json?resource=UA&v4_format=prefix"

        fun parse(bytes: ByteArray, now: Instant): UkraineNetworks {
            val root = ObjectMapper().readTree(bytes)
            require(root.path("status").asText() == "ok")
            val data = root.path("data")
            val date = LocalDateTime.parse(data.path("query_time").asText()).toInstant(ZoneOffset.UTC)
            val expires = date.plus(Duration.ofDays(7))
            require(date <= now && now < expires)
            fun ranges(key: String, bits: Int): TreeMap<BigInteger, BigInteger> {
                val list = data.path("resources").path(key)
                require(list.isArray && list.size() in 1..25000)
                val result = TreeMap<BigInteger, BigInteger>()
                for (value in list) {
                    val cidr = value.asText()
                    val address = InetAddress.ofLiteral(cidr.substringBefore('/')).address
                    val prefix = cidr.substringAfter('/').toInt()
                    require(address.size * 8 == bits && prefix in (if (bits == 32) 8 else 12)..bits)
                    val start = BigInteger(1, address)
                    val size = BigInteger.ONE.shiftLeft(bits - prefix)
                    require(start.mod(size) == BigInteger.ZERO)
                    val end = start + size - BigInteger.ONE
                    // Overlapping CIDRs nest. Keep the enclosing range regardless of input order.
                    if (result.floorEntry(start)?.value?.let { it >= end } == true) continue
                    result.subMap(start, true, end, true).clear()
                    result[start] = end
                }
                return result
            }
            return UkraineNetworks(ranges("ipv4", 32), ranges("ipv6", 128), expires)
        }
    }
}

internal data class PackResponse(val bytes: ByteArray, val verifiedFetch: Boolean = false)

/** The hash always comes from VRP. Only a verified proxy may serve a not-yet-warmed revision. */
internal class PackMirrorCatalog(val base: String) {
    private data class Snapshot(val ready: Map<String, String>, val expires: Instant, val verifiedFetch: Boolean)
    @Volatile private var snapshot: Snapshot? = null
    @Volatile private var networks: UkraineNetworks? = null
    private var nextNetworks = Instant.MIN

    init {
        val ip = InetAddress.ofLiteral(base.removePrefix("https://"))
        require(ip is Inet4Address && base == "https://" + ip.hostAddress &&
            !ip.isLoopbackAddress && !ip.isAnyLocalAddress && !ip.isSiteLocalAddress &&
            !ip.isLinkLocalAddress && !ip.isMulticastAddress)
    }

    fun target(address: InetAddress?, source: String, sha1: String, now: Instant): String? {
        val current = snapshot ?: return null
        if (now >= current.expires || address == null || !source.startsWith(ORIGIN)) return null
        val file = source.removePrefix(ORIGIN)
        val stored = current.ready[file] ?: return null
        if (stored != sha1 && (!current.verifiedFetch || !SHA1.matches(sha1))) return null
        if (networks?.contains(address, now) != true) return null
        return "$base/packs/$sha1/$file"
    }

    fun ready(now: Instant) = snapshot?.let { now < it.expires } == true && networks?.fresh(now) == true

    /** Single async writer. Never called on the offer or status path. */
    fun refresh(now: Instant, read: (String, Long) -> PackResponse, size: (String) -> Long, log: Logger) {
        if (now >= nextNetworks) {
            nextNetworks = now.plus(Duration.ofMinutes(if (networks?.fresh(now) == true) 10 else 1))
            try {
                networks = UkraineNetworks.parse(read(UkraineNetworks.SOURCE, 1024 * 1024).bytes, now)
                nextNetworks = now.plus(Duration.ofHours(12))
            } catch (failure: Exception) {
                if (failure is InterruptedException) throw failure
                log.warn("Pack mirror network list unavailable ({}), keeping only unexpired data", failure.javaClass.simpleName)
            }
        }
        try {
            val manifest = read("$base/packs/manifest.txt", 4096)
            val text = manifest.bytes.toString(Charsets.US_ASCII)
            val rows = text.removeSuffix("\n").lines()
            require(rows.size == FILES.size)
            val checked = mutableMapOf<String, String>()
            for (line in rows) {
                val fields = line.split(' ')
                require(fields.size == 3)
                val (sha1, length, file) = fields
                require(file in FILES && SHA1.matches(sha1) && checked.put(file, sha1) == null)
                val bytes = length.toLong()
                require(bytes in 1..134217728L && size("$base/packs/$sha1/$file") == bytes)
            }
            snapshot = Snapshot(checked, now.plusSeconds(90), manifest.verifiedFetch)
        } catch (failure: Exception) {
            snapshot = null
            throw failure
        }
    }

    private companion object {
        const val ORIGIN = "https://storage.yandexcloud.net/ruscraftinresources/"
        val SHA1 = Regex("[0-9a-f]{40}")
        val FILES = setOf("", "-1.21.11", "-26.1", "-26.2", "-26.3").map { "RusCraftingResource$it.zip" }.toSet()
    }
}

internal class PackMirror private constructor(
    private val catalog: PackMirrorCatalog,
    private val hook: VelocityPackMirrorHook,
    private val log: Logger,
) : AutoCloseable {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build()
    private val refreshing = AtomicBoolean()
    private var task: ScheduledTask? = null
    private var reported: Boolean? = null

    private fun request(url: String) = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(4))
    private fun read(url: String, limit: Long): PackResponse {
        val request = request(url).GET()
        if (url == UkraineNetworks.SOURCE) request.timeout(Duration.ofSeconds(12))
        val response = http.send(request.build(), BodyHandlers.limiting(BodyHandlers.ofByteArray(), limit))
        check(response.statusCode() == 200)
        return PackResponse(response.body(), response.headers().firstValue("X-RC-Pack-Fetch").orElse("") == "verified")
    }

    private fun size(url: String): Long {
        val response = http.send(request(url).HEAD().build(), BodyHandlers.discarding())
        check(response.statusCode() == 200)
        return response.headers().firstValueAsLong("Content-Length").orElse(-1)
    }

    private fun refresh() {
        if (!refreshing.compareAndSet(false, true)) return
        try {
            catalog.refresh(Instant.now(), ::read, ::size, log)
            val ready = catalog.ready(Instant.now())
            if (reported != ready) log.info("Classic pack mirror ready={} country=UA", ready)
            reported = ready
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (failure: Exception) {
            if (reported != false) log.warn("Pack mirror check failed ({}), using original URLs", failure.javaClass.simpleName)
            reported = false
        } finally {
            refreshing.set(false)
        }
    }

    fun ready() = catalog.ready(Instant.now())

    override fun close() {
        task?.cancel()
        hook.close()
        http.shutdownNow()
    }

    companion object {
        fun start(server: ProxyServer, plugin: Any, required: RequiredResourcePackListener, scheduler: TaskScheduler, log: Logger): PackMirror? {
            try {
                val config = ProxyConfigs.module("pack-mirror.yml")
                if (!config.bool("enabled", false)) return null
                val catalog = PackMirrorCatalog(requireNotNull(config.stringOrNull("base-url")))
                val hook = VelocityPackMirrorHook(server, plugin, log) { player, id, url, hash ->
                    required.mirrorOffer(player, id, url.substringBefore('#'), hash, catalog)
                }
                if (!hook.install()) return null
                val mirror = PackMirror(catalog, hook, log)
                try {
                    mirror.task = scheduler.runTimerAsync(1L, 600L, Runnable(mirror::refresh))
                    return mirror
                } catch (failure: Exception) {
                    mirror.close()
                    throw failure
                }
            } catch (failure: Exception) {
                log.warn("Cannot start pack mirror ({}), using original URLs", failure.javaClass.simpleName)
                return null
            }
        }
    }
}
