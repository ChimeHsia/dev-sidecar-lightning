package com.dsha.sidecar.net.proxy.native

import com.dsha.sidecar.net.dns.DnsProviderConfig
import com.dsha.sidecar.net.dns.native.*
import com.dsha.sidecar.net.proxy.http.*
import com.dsha.sidecar.net.proxy.tls.EphemeralTestCa
import com.dsha.sidecar.net.proxy.tls.LeafCertificateCache
import com.dsha.sidecar.net.runtime.NativeRuntimeRouteResolver
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import org.junit.Assert.*
import org.junit.Test

class NativeConnectionPerformanceTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    private fun send(socket: Socket, text: String) {
        socket.getOutputStream().write(text.toByteArray(Charsets.US_ASCII))
        socket.getOutputStream().flush()
    }

    private fun get(address: InetSocketAddress, path: String = "/", method: String = "GET",
        fields: String = ""): Int = Socket(address.address, address.port).use { client ->
        client.soTimeout = 4000
        send(client, "$method $path HTTP/1.1\r\nHost: fixture.test\r\nConnection: close\r\n$fields\r\n")
        val reader = Http1Reader(client.getInputStream())
        val response = reader.readResponse(method)!!
        reader.transferBody(ByteArrayOutputStream())
        response.head.status
    }

    @Test fun completedResponsesReuseOneUpstreamAcrossDownstreamConnections() {
        ServerSocket(0, 4, loopback).use { origin ->
            origin.soTimeout = 4000
            val failure = AtomicReference<Throwable?>()
            val accepted = AtomicInteger()
            val worker = Thread {
                try {
                    origin.accept().use { peer ->
                        accepted.incrementAndGet()
                        peer.soTimeout = 4000
                        val reader = Http1Reader(peer.getInputStream())
                        for (path in listOf("/fixed", "/chunked", "/head")) {
                            val request = reader.readRequest()!!
                            assertEquals(path, request.head.target.raw)
                            assertTrue(request.head.headers.hasToken("Connection", "keep-alive"))
                            reader.transferBody(ByteArrayOutputStream())
                            send(peer, when (path) {
                                "/chunked" -> "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nOK\r\n0\r\nX-End: yes\r\n\r\n"
                                "/head" -> "HTTP/1.1 200 OK\r\nContent-Length: 999\r\n\r\n"
                                else -> "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK"
                            })
                        }
                        assertEquals(-1, peer.getInputStream().read())
                    }
                } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            NativeProxyServer(RouteResolver { NativeProxyRoute(InetSocketAddress(loopback, origin.localPort)) },
                null).use { proxy ->
                val address = proxy.start()
                assertEquals(200, get(address, "/fixed"))
                assertEquals(200, get(address, "/chunked"))
                assertEquals(200, get(address, "/head", "HEAD"))
                assertEquals(1, accepted.get())
            }
            worker.join(4000)
            assertFalse(worker.isAlive)
            failure.get()?.let { throw AssertionError(it) }
        }
    }

    @Test fun stalePooledGetReconnectsButUnsafeMethodsAreNotReplayed() {
        for (method in listOf("GET", "POST")) ServerSocket(0, 4, loopback).use { origin ->
            origin.soTimeout = 4000
            val failure = AtomicReference<Throwable?>()
            val closed = CountDownLatch(1)
            val requests = AtomicInteger()
            val worker = Thread {
                try {
                    origin.accept().use { peer ->
                        Http1Reader(peer.getInputStream()).readRequest()
                        requests.incrementAndGet()
                        send(peer, "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
                    }
                    closed.countDown()
                    if (method == "GET") origin.accept().use { peer ->
                        Http1Reader(peer.getInputStream()).readRequest()
                        requests.incrementAndGet()
                        send(peer, "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
                    }
                } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            NativeProxyServer(RouteResolver { NativeProxyRoute(InetSocketAddress(loopback, origin.localPort)) },
                null).use { proxy ->
                val address = proxy.start()
                assertEquals(200, get(address))
                assertTrue(closed.await(2, TimeUnit.SECONDS))
                assertEquals(if (method == "GET") 200 else 502, get(address, method = method))
                assertEquals(if (method == "GET") 2 else 1, requests.get())
            }
            worker.join(4000)
            assertFalse(worker.isAlive)
            failure.get()?.let { throw AssertionError(it) }
        }
    }

    @Test fun newEpochNeverBorrowsAnOldEpochConnection() {
        ServerSocket(0, 4, loopback).use { origin ->
            origin.soTimeout = 4000
            val failure = AtomicReference<Throwable?>()
            val first = AtomicReference<Socket?>()
            val worker = Thread {
                try {
                    repeat(2) { index ->
                        val peer = origin.accept()
                        if (index == 0) first.set(peer)
                        Http1Reader(peer.getInputStream()).readRequest()
                        send(peer, "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
                        if (index == 1) peer.close()
                    }
                } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            val epoch = AtomicReference<Any>(Any())
            NativeProxyServer(RouteResolver { NativeProxyRoute(InetSocketAddress(loopback, origin.localPort),
                poolIdentity = epoch.get()) }, null).use { proxy ->
                val address = proxy.start()
                assertEquals(200, get(address))
                epoch.set(Any())
                assertEquals(200, get(address))
            }
            first.get()?.close()
            worker.join(4000)
            assertFalse(worker.isAlive)
            failure.get()?.let { throw AssertionError(it) }
        }
    }

    @Test fun stalledTlsCandidateCannotHoldBackAHealthyTlsCandidate() {
        val ca = EphemeralTestCa.create()
        val leaves = LeafCertificateCache(ca.authority())
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null); setCertificateEntry("fixture", ca.certificate)
        }
        val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val trust = SSLContext.getInstance("TLS").apply { init(null, managers.trustManagers, null) }
        ServerSocket(0, 4, loopback).use { stalled ->
            leaves.get("fixture.test").newServerSocket().use { healthy ->
                healthy.bind(InetSocketAddress(loopback, 0))
                stalled.soTimeout = 4000; healthy.soTimeout = 4000
                val stalledClosed = CountDownLatch(1)
                val healthyFailure = AtomicReference<Throwable?>()
                val stalledWorker = Thread {
                    try {
                        stalled.accept().use { peer ->
                            peer.soTimeout = 4000
                            while (peer.getInputStream().read() >= 0) { }
                        }
                        stalledClosed.countDown()
                    } catch (_: IOException) { stalledClosed.countDown() }
                }.apply { isDaemon = true; start() }
                val healthyWorker = Thread {
                    try {
                        (healthy.accept() as SSLSocket).use { peer ->
                            peer.soTimeout = 4000; peer.startHandshake()
                            Http1Reader(peer.getInputStream()).readRequest()
                            send(peer, "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
                        }
                    } catch (error: Throwable) { healthyFailure.set(error) }
                }.apply { isDaemon = true; start() }
                val tls = NativeTlsPolicy("fixture.test", trustContext = trust)
                val route = NativeProxyRoute(InetSocketAddress(loopback, stalled.localPort), tls = tls,
                    alternatives = listOf(NativeProxyRoute(InetSocketAddress(loopback, healthy.localPort), tls = tls)))
                NativeProxyServer(RouteResolver { route }, null,
                    NativeProxyOptions(handshakeTimeoutMillis = 3000)).use { proxy ->
                    val start = System.nanoTime()
                    assertEquals(200, get(proxy.start()))
                    assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 2000)
                    assertTrue(stalledClosed.await(2, TimeUnit.SECONDS))
                }
                stalledWorker.join(4000); healthyWorker.join(4000)
                assertFalse(stalledWorker.isAlive); assertFalse(healthyWorker.isAlive)
                healthyFailure.get()?.let { throw AssertionError(it) }
            }
        }
    }

    @Test fun updatedRankingAppliesToAnExistingDnsCacheWithoutAnotherQuery() {
        val reverse = AtomicReference(false)
        val queries = AtomicInteger()
        val catalog = DnsProviderConfig.normalize(mapOf("fixture" to mapOf("server" to "127.0.0.1")))
        NativeDnsResolver(catalog, object : DnsTransport {
            override fun query(query: NativeDnsQuery): CompletableFuture<NativeDnsAnswer> {
                queries.incrementAndGet()
                return CompletableFuture.completedFuture(NativeDnsAnswer(listOf(
                    NativeDnsRecord("127.0.0.2", 60000), NativeDnsRecord("127.0.0.3", 60000))))
            }
        }, NativeDnsClock { 1 }, mapping = mapOf("*" to mapOf("dnsName" to "fixture")),
            candidateOrder = NativeDnsCandidateOrder { _, addresses ->
                if (reverse.get()) addresses.reversed() else addresses
            }).use { dns ->
            val routes = NativeRuntimeRouteResolver(dns, 1000)
            try {
                assertEquals("127.0.0.2", routes.select("fixture.test", 443, null).route.destination.address.hostAddress)
                reverse.set(true)
                val next = routes.select("fixture.test", 443, null)
                assertEquals("127.0.0.3", next.route.destination.address.hostAddress)
                assertEquals(1, queries.get())
                next.route.socketOutcome(NativeSocketOutcome.CONNECT_FAILED)
                assertEquals("127.0.0.2", routes.select("fixture.test", 443, null).route.destination.address.hostAddress)
            } finally { routes.close() }
        }
    }
}
