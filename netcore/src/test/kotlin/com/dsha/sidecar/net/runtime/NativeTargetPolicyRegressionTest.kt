package com.dsha.sidecar.net.runtime

import com.dsha.sidecar.net.dns.DnsProviderConfig
import com.dsha.sidecar.net.dns.native.*
import com.dsha.sidecar.net.proxy.http.*
import com.dsha.sidecar.net.proxy.native.*
import com.dsha.sidecar.net.proxy.tls.EphemeralTestCa
import com.dsha.sidecar.net.proxy.tls.LeafCertificateCache
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManagerFactory
import org.junit.Assert.*
import org.junit.Test

class NativeTargetPolicyRegressionTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    private fun dns() = NativeDnsResolver(DnsProviderConfig.normalize(mapOf(
        "fixture" to mapOf("server" to "127.0.0.1"))), object : DnsTransport {
        override fun query(query: NativeDnsQuery) = CompletableFuture.completedFuture(NativeDnsAnswer(
            listOf(NativeDnsRecord("127.0.0.2", 10000), NativeDnsRecord("127.0.0.1", 10000))))
    }, NativeDnsClock { 1 }, mapping = mapOf("*" to mapOf("dnsName" to "fixture")))

    private fun request(host: String = "browser.test") = NativeProxyRequest(
        Http1RequestHead("GET", Http1Target.Origin("/"), "HTTP/1.1",
            Http1Headers(listOf(Http1Header("Host", " $host")))), NativeAuthority(host, 443), true, null)

    private fun rewritten(request: NativeProxyRequest, decision: NativeRequestDecision.Forward) =
        request.copy(head = decision.head,
            authority = NativeAuthority.parse(decision.head.headers.values("Host").single(), 443))

    @Test fun echFollowsTheRewrittenHostAndBackupInsteadOfTheOriginalHost() {
        for ((source, target, required) in listOf(
            Triple("browser.test", "protected.test", true),
            Triple("protected.test", "mirror.test", false))) {
            val config = NativeRuntimeConfig.decode(mapOf("server" to mapOf(
                "dns" to mapOf("ech" to mapOf("domains" to listOf("protected.test"))),
                "intercepts" to mapOf(source to mapOf(".*" to mapOf("proxy" to "https://$target/"))))))
            dns().use { resolver ->
                val routes = NativeRuntimeRouteResolver(resolver, 1000)
                val prepared = mutableListOf<String?>()
                val adapter = NativeRuntimeRuleAdapter(config, routes,
                    echRequirement = NativeRuntimeEchRequirement { prepared.add(it.innerHost) })
                try {
                    val decision = adapter.onRequest(request(source)) as NativeRequestDecision.Forward
                    assertEquals(required, decision.route!!.tls!!.echRequired)
                    assertEquals(listOf(target).takeIf { required }.orEmpty(), prepared)
                    assertEquals(target, decision.route.tls!!.sniHost)
                } finally { adapter.onExchangeComplete(); routes.close() }
            }
        }
        val config = NativeRuntimeConfig.decode(mapOf("server" to mapOf(
            "dns" to mapOf("ech" to mapOf("domains" to listOf("protected.test"))),
            "intercepts" to mapOf("browser.test" to mapOf(".*" to mapOf(
                "proxy" to "https://127.0.0.2/", "backup" to listOf("https://protected.test/")))))))
        dns().use { resolver ->
            val routes = NativeRuntimeRouteResolver(resolver, 1000)
            val prepared = mutableListOf<String?>()
            val adapter = NativeRuntimeRuleAdapter(config, routes,
                echRequirement = NativeRuntimeEchRequirement { prepared.add(it.innerHost) })
            try {
                val original = request()
                val first = adapter.onRequest(original) as NativeRequestDecision.Forward
                val backup = adapter.retry(rewritten(original, first), first.route!!, 0,
                    failure = IOException("failed"))!!
                assertTrue(backup.route!!.tls!!.echRequired)
                assertEquals(listOf("protected.test"), prepared)
            } finally { adapter.onExchangeComplete(); routes.close() }
        }
    }

    @Test fun requiredEchPreparationFailureCannotReturnAnOrdinaryTlsRoute() {
        val config = NativeRuntimeConfig.decode(mapOf("server" to mapOf(
            "dns" to mapOf("ech" to mapOf("domains" to listOf("protected.test"))),
            "intercepts" to mapOf("browser.test" to mapOf(".*" to mapOf("proxy" to "https://protected.test/"))))))
        dns().use { resolver ->
            val routes = NativeRuntimeRouteResolver(resolver, 1000)
            val adapter = NativeRuntimeRuleAdapter(config, routes,
                echRequirement = NativeRuntimeEchRequirement { throw IOException("unavailable") })
            try {
                assertThrows(IOException::class.java) { adapter.onRequest(request()) }
            } finally { adapter.onExchangeComplete(); routes.close() }
        }
    }

    @Test fun tls12MustBeExplicitlyEnabledInTheConnectionPolicy() {
        for (enabled in listOf(false, true)) {
            val config = NativeRuntimeConfig.decode(mapOf("server" to mapOf(
                "setting" to mapOf("allowTls12" to enabled))))
            dns().use { resolver ->
                val routes = NativeRuntimeRouteResolver(resolver, 1000)
                val adapter = NativeRuntimeRuleAdapter(config, routes)
                try {
                    val decision = adapter.onRequest(request()) as NativeRequestDecision.Forward
                    assertEquals(if (enabled) listOf("TLSv1.3", "TLSv1.2") else listOf("TLSv1.3"),
                        decision.route!!.tls!!.protocols)
                } finally { adapter.onExchangeComplete(); routes.close() }
            }
        }
    }

    @Test fun aHealthyPrimaryIpIsTriedBeforeTheUnreachableBackup() {
        withOrigin({ socket -> send(socket, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK") }) { origin ->
            val config = NativeRuntimeConfig.decode(mapOf("server" to mapOf("intercepts" to mapOf(
                "browser.test" to mapOf(".*" to mapOf("proxy" to "http://primary.test:${origin.localPort}/",
                    "backup" to listOf("http://127.0.0.3:${origin.localPort}/")))))))
            dns().use { resolver ->
                val routes = NativeRuntimeRouteResolver(resolver, 1000)
                try {
                    NativeProxyServer(routes, null, NativeProxyOptions(connectTimeoutMillis = 500),
                        exchangePolicy = NativeRuntimeRuleAdapter(config, routes)).use { proxy ->
                        assertEquals(200, exchange(proxy.start(), "browser.test").first)
                    }
                } finally { routes.close() }
            }
        }
    }

    @Test fun tls12OnlyPeerIsRejectedUnlessCompatibilityIsEnabled() {
        val authority = EphemeralTestCa.create()
        val leaves = LeafCertificateCache(authority.authority())
        val keys = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("fixture", authority.certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keys) }
        val context = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        for (enabled in listOf(false, true)) {
            leaves.get("browser.test").newServerSocket().use { origin ->
                origin.enabledProtocols = arrayOf("TLSv1.2")
                origin.bind(InetSocketAddress(loopback, 0))
                origin.soTimeout = 4000
                val negotiated = AtomicReference<String?>()
                val worker = Thread {
                    try {
                        (origin.accept() as SSLSocket).use { peer ->
                            peer.soTimeout = 4000
                            peer.startHandshake()
                            negotiated.set(peer.session.protocol)
                        }
                    } catch (_: SSLException) { }
                }.apply { isDaemon = true; start() }
                val config = NativeRuntimeConfig.decode(mapOf("server" to mapOf(
                    "setting" to mapOf("allowTls12" to enabled))))
                dns().use { resolver ->
                    val routes = NativeRuntimeRouteResolver(resolver, 1000)
                    val adapter = NativeRuntimeRuleAdapter(config, routes, upstreamTrustContext = context)
                    try {
                        val policy = (adapter.onRequest(request()) as NativeRequestDecision.Forward).route!!.tls!!
                        Socket(loopback, origin.localPort).use { raw ->
                            if (enabled) NativeTlsConnector().connect(raw, policy, 2000).use {
                                assertEquals("TLSv1.2", it.session.protocol)
                            } else assertThrows(SSLException::class.java) {
                                NativeTlsConnector().connect(raw, policy, 2000)
                            }
                        }
                    } finally { adapter.onExchangeComplete(); routes.close() }
                }
                worker.join(4000)
                assertFalse(worker.isAlive)
                assertEquals(if (enabled) "TLSv1.2" else null, negotiated.get())
            }
        }
    }

    @Test fun backupCandidatesAreExhaustedBeforeMovingToTheNextBackup() {
        val config = NativeRuntimeConfig.decode(mapOf("server" to mapOf("intercepts" to mapOf(
            "browser.test" to mapOf(".*" to mapOf("proxy" to "https://127.0.0.3/",
                "retry" to mapOf("times" to 3),
                "backup" to listOf("https://backup.test/", "https://127.0.0.4/")))))))
        dns().use { resolver ->
            val routes = NativeRuntimeRouteResolver(resolver, 1000)
            val adapter = NativeRuntimeRuleAdapter(config, routes)
            try {
                var currentRequest = request()
                var decision = adapter.onRequest(currentRequest) as NativeRequestDecision.Forward
                val addresses = mutableListOf<String>()
                repeat(3) { retries ->
                    currentRequest = rewritten(currentRequest, decision)
                    decision = adapter.retry(currentRequest, decision.route!!, retries,
                        failure = IOException("failed"))!!
                    addresses.add(decision.route!!.destination.address.hostAddress)
                }
                assertEquals(listOf("127.0.0.2", "127.0.0.1", "127.0.0.4"), addresses)
                assertNull(adapter.retry(rewritten(currentRequest, decision), decision.route!!, 3,
                    failure = IOException("failed")))
            } finally { adapter.onExchangeComplete(); routes.close() }
        }
    }

    @Test fun progressingResponseHeadersOutliveTheReadIdleTimeout() {
        withOrigin({ socket ->
            for (chunk in listOf("HTTP/1.1 200 OK\r\n", "X-First: a\r\n", "X-Second: b\r\n",
                "Content-Length: 2\r\n\r\nOK")) {
                send(socket, chunk)
                Thread.sleep(200)
            }
        }) { origin ->
            NativeProxyServer(RouteResolver { NativeProxyRoute(InetSocketAddress(loopback, origin.localPort)) },
                null, NativeProxyOptions(readTimeoutMillis = 450, exchangeTimeoutMillis = 2500)).use { proxy ->
                assertEquals(200 to "OK", exchange(proxy.start(), "fixture.test"))
            }
        }
    }

    @Test fun stalledResponseHeadersStillReachTheReadIdleDeadline() {
        withOrigin({ socket ->
            send(socket, "HTTP/1.1 200 OK\r\n")
            assertEquals(-1, socket.getInputStream().read())
        }) { origin ->
            NativeProxyServer(RouteResolver { NativeProxyRoute(InetSocketAddress(loopback, origin.localPort)) },
                null, NativeProxyOptions(readTimeoutMillis = 300, exchangeTimeoutMillis = 2500)).use { proxy ->
                assertEquals(504, exchange(proxy.start(), "fixture.test").first)
            }
        }
    }

    @Test fun hostnameTimeoutMappingAppliesToBothResponseHeadersAndBody() {
        for (delayBody in listOf(false, true)) {
            withOrigin({ socket ->
                if (delayBody) send(socket, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n")
                Thread.sleep(700)
                send(socket, if (delayBody) "OK" else "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK")
            }) { origin ->
                val config = NativeRuntimeConfig.decode(mapOf("server" to mapOf("setting" to mapOf(
                    "defaultTimeout" to 300,
                    "timeoutMapping" to mapOf("127.0.0.1" to mapOf("timeout" to 2500))))))
                NativeRuntime(config, EphemeralTestCa.create().authority(), NativeRuntimeOptions(
                    proxy = NativeProxyOptions(exchangeTimeoutMillis = 300))).use { runtime ->
                    assertEquals(200 to "OK", exchange(runtime.start(), "127.0.0.1:${origin.localPort}"))
                }
            }
        }
    }

    @Test fun timeoutMappingsMatchTheRewrittenHostAndChangeWhenABackupIsSelected() {
        val config = NativeRuntimeConfig.decode(mapOf("server" to mapOf(
            "setting" to mapOf("timeoutMapping" to mapOf(
                "browser.test" to mapOf("timeout" to 1000),
                "primary.test" to mapOf("timeout" to 2000),
                "*.mirror.test" to mapOf("timeout" to 3000))),
            "intercepts" to mapOf("browser.test" to mapOf(".*" to mapOf(
                "proxy" to "https://primary.test/", "backup" to listOf("https://backup.mirror.test/")))))))
        dns().use { resolver ->
            val routes = NativeRuntimeRouteResolver(resolver, 1000)
            val adapter = NativeRuntimeRuleAdapter(config, routes)
            try {
                var currentRequest = request()
                var decision = adapter.onRequest(currentRequest) as NativeRequestDecision.Forward
                assertEquals(2000, decision.route!!.readTimeoutMillis)
                repeat(2) { retries ->
                    currentRequest = rewritten(currentRequest, decision)
                    decision = adapter.retry(currentRequest, decision.route!!, retries,
                        failure = IOException("failed"))!!
                }
                assertEquals(3000, decision.route!!.readTimeoutMillis)
            } finally { adapter.onExchangeComplete(); routes.close() }
        }
    }

    private fun send(socket: Socket, text: String) {
        socket.getOutputStream().write(text.toByteArray(Charsets.US_ASCII))
        socket.getOutputStream().flush()
    }

    private fun exchange(address: InetSocketAddress, host: String): Pair<Int, String> =
        Socket(address.address, address.port).use { client ->
            client.soTimeout = 4000
            send(client, "GET / HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
            val reader = Http1Reader(client.getInputStream())
            val response = reader.readResponse("GET")!!
            val body = ByteArrayOutputStream()
            reader.transferBody(body)
            response.head.status to body.toString("US-ASCII")
        }

    private fun withOrigin(handler: (Socket) -> Unit, test: (ServerSocket) -> Unit) {
        ServerSocket(0, 4, loopback).use { origin ->
            origin.soTimeout = 4000
            val failure = AtomicReference<Throwable?>()
            val worker = Thread {
                try {
                    origin.accept().use { socket ->
                        socket.soTimeout = 4000
                        Http1Reader(socket.getInputStream()).readRequest()
                        handler(socket)
                    }
                } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            test(origin)
            worker.join(5000)
            assertFalse(worker.isAlive)
            failure.get()?.let { throw AssertionError(it) }
        }
    }
}
