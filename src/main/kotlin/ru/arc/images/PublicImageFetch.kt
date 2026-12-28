package ru.arc.images

import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.net.UnknownHostException
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.SocketFactory

/** Blocking, worker-only. Callers must still validate and decode the untrusted image bytes. */
internal object PublicImageFetch {
    private val transport = ImageTransport(18888, Dns.SYSTEM::lookup)

    fun fetch(value: String, maxBytes: Int): ByteArray = transport.fetch(value, maxBytes)
}

internal class ImageTransport(
    proxyPort: Int,
    private val resolve: (String) -> List<InetAddress>,
    client: OkHttpClient = OkHttpClient(),
    private val timeoutMillis: Long = 9_000,
) {
    private val proxy = InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), proxyPort)
    private val http = client.newBuilder()
        // The socket itself speaks CONNECT. Never consult the JVM's proxy selector or SOCKS settings.
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(0, 1, TimeUnit.MINUTES))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    fun fetch(value: String, maxBytes: Int): ByteArray {
        require(maxBytes in 1..5 * 1024 * 1024)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val url = validateUrl(value)
        val tunnel = PinnedTunnel(proxy, url.host, resolvePublicAddress(url.host, deadline))
        val request = Request.Builder().url(url)
            .header("Accept", "image/png,image/jpeg")
            .header("Accept-Encoding", "identity")
            .build()
        val call = http.newBuilder().dns(tunnel).socketFactory(tunnel).build().newCall(request)
        call.timeout().deadlineNanoTime(deadline).throwIfReached()
        call.execute().use { response ->
            if (response.code != 200 || response.headers("Content-Encoding").any { !it.equals("identity", true) }) {
                throw IOException("Invalid image response")
            }
            val body = response.body
            if (body.contentLength() > maxBytes) throw IOException("Image too large")
            val bytes = body.byteStream().readNBytes(maxBytes + 1)
            if (bytes.size !in 1..maxBytes) throw IOException("Invalid image size")
            return bytes
        }
    }

    private fun validateUrl(value: String): HttpUrl {
        if (value.length !in 1..2048) throw IOException("Invalid image URL")
        val uri = try { URI(value) } catch (_: URISyntaxException) { throw IOException("Invalid image URL") }
        val authority = uri.rawAuthority ?: throw IOException("Invalid image URL")
        val url = value.toHttpUrlOrNull() ?: throw IOException("Invalid image URL")
        if (!url.isHttps || url.port != 443 || uri.rawFragment != null || '@' in authority ||
            url.username.isNotEmpty() || url.password.isNotEmpty() ||
            // OkHttp canonicalizes IPv4-mapped IPv6 literals to IPv4.
            (authority.startsWith('[') && ':' !in url.host)
        ) throw IOException("Invalid image URL")
        return url
    }

    private fun resolvePublicAddress(host: String, deadline: Long): InetAddress {
        // A system DNS lookup may outlive cancellation. Bound both the wait and physical lookups.
        val pending = try {
            lookups.submit<List<InetAddress>> { resolve(host).toList() }
        } catch (_: RejectedExecutionException) {
            throw IOException("Image resolver busy")
        }
        val answers = try {
            pending.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            throw SocketTimeoutException()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        } catch (failure: ExecutionException) {
            val cause = failure.cause
            if (cause is Error) throw cause
            throw UnknownHostException()
        } finally {
            pending.cancel(true)
        }
        if (answers.size !in 1..16 || !answers.all(::isPublic)) throw UnknownHostException()
        return answers.firstOrNull { it is Inet4Address } ?: answers.first()
    }

    private companion object {
        // No queue and no idle threads, including when Velocity unloads the plugin.
        val lookups = ThreadPoolExecutor(
            0, 4, 0, TimeUnit.SECONDS, SynchronousQueue(),
            Thread.ofVirtual().name("proxyarc-image-dns-", 0).factory(),
        )
    }
}

private fun isPublic(address: InetAddress): Boolean {
    val ip = address.address
    val a = ip[0].toInt() and 255
    val b = ip[1].toInt() and 255
    val c = ip[2].toInt() and 255
    val d = ip[3].toInt() and 255
    if (address is Inet4Address) return when (a) {
        0, 10, 127 -> false
        100 -> b !in 64..127
        168 -> !(b == 63 && c == 129 && d == 16)
        169 -> b != 254
        172 -> b !in 16..31
        192 -> !(b == 0 && (c == 0 || c == 2)) && b != 168 && !(b == 88 && c == 99)
        198 -> b != 18 && b != 19 && !(b == 51 && c == 100)
        203 -> !(b == 0 && c == 113)
        else -> a < 224
    }
    if (address !is Inet6Address || address.scopeId != 0 || a !in 0x20..0x3f) return false
    return when ((a shl 8) or b) {
        0x2001 -> c >= 2 && !(c == 0x0d && d == 0xb8) // 2001::/23 and documentation
        0x2002 -> false // 6to4
        0x3fff -> c >= 0x10 // documentation
        else -> true
    }
}

/** Preserve the original URL for SNI, certificate verification and Host. Only the tunnel sees the IP. */
private class PinnedTunnel(
    private val proxy: InetSocketAddress,
    private val host: String,
    private val target: InetAddress,
) : SocketFactory(), Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        if (hostname != host) throw UnknownHostException()
        return listOf(target)
    }

    override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            if (endpoint !is InetSocketAddress || endpoint.port != 443 || endpoint.address != target) {
                throw IOException("Unexpected image destination")
            }
            super.connect(proxy, timeout)
            val authority = if (target is Inet6Address) "[${target.hostAddress}]:443" else "${target.hostAddress}:443"
            val request = "CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n\r\n"
            getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            val input = getInputStream()
            val headers = StringBuilder()
            while (headers.length < 8192) {
                val next = input.read()
                if (next == -1) break
                headers.append(next.toChar())
                if (headers.endsWith("\r\n\r\n")) {
                    if (success.matches(headers.toString().substringBefore("\r\n"))) return
                    break
                }
            }
            throw IOException("Image tunnel refused")
        }
    }

    override fun createSocket(host: String, port: Int): Socket = unsupported()
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()
    override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()

    private fun unsupported(): Nothing = throw IOException("Unpinned socket")

    private companion object {
        val success = Regex("HTTP/1\\.[01] 200(?: [^\\r\\n]*)?")
    }
}
