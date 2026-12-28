package ru.arc.images

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.system.measureTimeMillis

private const val HOST = "images.example.test"
private const val URL = "https://$HOST/image.png?token=private"
private val publicIp = InetAddress.ofLiteral("192.0.78.24")

class PublicImageFetchTest : FreeSpec({
    val tls by lazy { TestTls() }

    "rejects malformed or unsafe URLs before DNS" {
        val transport = ImageTransport(0, { error("Unexpected DNS") })
        listOf(
            "http://$HOST/file", "https://$HOST:444/file", "https://user:pass@$HOST/file",
            "https://@$HOST/file", "https://[::ffff:808:808]/file", "https://$HOST/ bad",
            "https://$HOST/#fragment", "https://$HOST/#", "https://$HOST/" + "a".repeat(2048),
        ).forEach { shouldThrow<IOException> { transport.fetch(it, 4) } }
    }

    "rejects every non-public address even alongside a public answer" {
        val blocked = listOf(
            "0.0.0.0", "10.1.2.3", "100.100.100.200", "127.0.0.1", "169.254.169.254", "172.31.2.3",
            "192.0.0.1", "192.0.2.1", "192.168.1.1", "192.88.99.1", "198.18.0.1", "198.51.100.1", "203.0.113.1",
            "224.0.0.1", "240.0.0.1", "168.63.129.16", "::", "::1", "fc00::1", "fe80::1",
            "64:ff9b::808:808", "2001:1::1", "2001:db8::1", "2002::1", "3fff::1", "5f00::1",
        ).map(InetAddress::ofLiteral) + Inet6Address.getByAddress(
            null, ByteArray(10) + byteArrayOf(-1, -1) + publicIp.address, -1,
        )
        val invalid = blocked.map { listOf(publicIp, it) } + listOf(emptyList(), List(17) { publicIp })
        invalid.forEach { answers ->
            shouldThrow<UnknownHostException> { ImageTransport(0, { answers }).fetch(URL, 4) }
        }
    }

    "resolves once and sends only the pinned address to CONNECT, retaining SNI and Host inside TLS" {
        val lookups = AtomicInteger()
        withProxy({ socket ->
            socket.headers() shouldBe listOf("CONNECT 192.0.78.24:443 HTTP/1.1", "Host: 192.0.78.24:443")
            tls.serve(socket) { secure ->
                val sni = (secure.session as ExtendedSSLSession).requestedServerNames.single() as SNIHostName
                sni.asciiName shouldBe HOST
                val headers = secure.headers()
                headers.first() shouldBe "GET /image.png?token=private HTTP/1.1"
                headers.contains("Host: $HOST") shouldBe true
                headers.contains("Accept-Encoding: identity") shouldBe true
                secure.send("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\ndata")
            }
        }) { port ->
            val fetcher = ImageTransport(port, { name ->
                name shouldBe HOST
                lookups.incrementAndGet()
                listOf(publicIp)
            }, tls.client)
            fetcher.fetch(URL, 4).decodeToString() shouldBe "data"
            lookups.get() shouldBe 1
        }
    }

    "checks the original hostname against the certificate after CONNECT" {
        withProxy({ socket ->
            socket.headers()
            tls.serve(socket) { secure -> secure.getInputStream().read() shouldBe -1 }
        }) { port ->
            val fetcher = ImageTransport(port, { listOf(publicIp) }, tls.client)
            shouldThrow<SSLPeerUnverifiedException> { fetcher.fetch("https://wrong.example.test/", 4) }
        }
    }

    "refuses redirects, compressed, empty and oversized declared or chunked bodies" {
        listOf(
            "302 Found\r\nLocation: https://$HOST/other\r\nContent-Length: 0\r\n\r\n" to "Invalid image response",
            "200 OK\r\nContent-Encoding: gzip\r\nContent-Length: 4\r\n\r\ndata" to "Invalid image response",
            "200 OK\r\nContent-Length: 0\r\n\r\n" to "Invalid image size",
            "200 OK\r\nContent-Length: 5\r\n\r\n12345" to "Image too large",
            "200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\n123\r\n2\r\n45\r\n0\r\n\r\n" to "Invalid image size",
        ).forEach { (response, reason) ->
            withProxy({ socket ->
                socket.headers()
                tls.serve(socket) { secure ->
                    secure.headers()
                    secure.send("HTTP/1.1 $response")
                }
            }) { port ->
                val fetcher = ImageTransport(port, { listOf(publicIp) }, tls.client)
                shouldThrow<IOException> { fetcher.fetch(URL, 4) }.message shouldBe reason
            }
        }
    }

    "encodes numeric IPv6 and never proceeds after rejected or overlong CONNECT" {
        val ip = InetAddress.ofLiteral("2606:4700:4700::1111")
        listOf(
            "HTTP/1.1 403 Forbidden\r\n\r\n", "HTTP/1.0 2000 Bad\r\n\r\n",
            "HTTP/1.1 200 OK\r\nX: " + "x".repeat(8192) + "\r\n\r\n",
        ).forEach { reply ->
            withProxy({ socket ->
                socket.headers().first() shouldBe "CONNECT [${ip.hostAddress}]:443 HTTP/1.1"
                socket.send(reply)
            }) { port ->
                val fetcher = ImageTransport(port, { listOf(ip) })
                shouldThrow<IOException> { fetcher.fetch(URL, 4) }.message shouldBe "Image tunnel refused"
            }
        }
    }

    "a stalled system resolver and a stalled tunnel both obey the whole-call deadline" {
        val gate = CountDownLatch(1)
        val blocked = ImageTransport(0, {
            gate.await()
            listOf(publicIp)
        }, timeoutMillis = 200)
        try {
            shouldThrow<SocketTimeoutException> { blocked.fetch(URL, 4) }
        } finally {
            gate.countDown()
        }
        withProxy({ socket ->
            socket.headers()
            socket.getInputStream().read() shouldBe -1
        }) { port ->
            val fetcher = ImageTransport(port, { listOf(publicIp) }, timeoutMillis = 500)
            val elapsed = measureTimeMillis { shouldThrow<IOException> { fetcher.fetch(URL, 4) } }
            (elapsed < 3_000) shouldBe true
        }
    }
})

private fun withProxy(handle: (Socket) -> Unit, exercise: (Int) -> Unit) {
    ServerSocket(0, 1, InetAddress.ofLiteral("127.0.0.1")).use { listener ->
        val served = FutureTask<Unit> {
            listener.accept().use { socket ->
                socket.soTimeout = 5_000
                handle(socket)
            }
        }
        Thread.startVirtualThread(served)
        exercise(listener.localPort)
        served.get(6, TimeUnit.SECONDS)
        listener.soTimeout = 40
        shouldThrow<SocketTimeoutException> { listener.accept().close() }
    }
}

private fun Socket.headers(): List<String> {
    val reader = getInputStream().bufferedReader(Charsets.US_ASCII)
    return generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
}

private fun Socket.send(value: String) = getOutputStream().write(value.toByteArray(Charsets.US_ASCII))

/** Trust an ephemeral test certificate only in this client. Never touch the JVM's global TLS defaults. */
private class TestTls {
    private val context = SSLContext.getInstance("TLS")
    val client: OkHttpClient

    init {
        val dir = Files.createTempDirectory("proxyarc-image-test")
        val file = dir.resolve("test.p12")
        val password = "test-only"
        val keys = try {
            val process = ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "local", "-keyalg", "EC", "-dname", "CN=$HOST",
                "-ext", "SAN=DNS:$HOST", "-keystore", file.toString(), "-storepass", password, "-noprompt",
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor() == 0) { output }
            KeyStore.getInstance(file.toFile(), password.toCharArray())
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(dir)
        }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        managers.init(keys, password.toCharArray())
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trust.init(keys)
        context.init(managers.keyManagers, trust.trustManagers, null)
        client = OkHttpClient.Builder()
            .sslSocketFactory(context.socketFactory, trust.trustManagers.single() as X509TrustManager)
            .build()
    }

    fun serve(socket: Socket, block: (SSLSocket) -> Unit) {
        socket.send("HTTP/1.0 200 Connection established\r\nProxy-agent: local\r\n\r\n")
        (context.socketFactory.createSocket(socket, "127.0.0.1", socket.port, true) as SSLSocket).use { tls ->
            tls.useClientMode = false
            tls.startHandshake()
            block(tls)
        }
    }
}
