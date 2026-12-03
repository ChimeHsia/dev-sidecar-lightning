package com.dsha.sidecar.net.runtime

import com.dsha.sidecar.net.dns.DnsProviderConfig
import com.dsha.sidecar.net.dns.native.*
import com.dsha.sidecar.net.proxy.http.*
import com.dsha.sidecar.net.proxy.native.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

class NativeProtocolEdgeRegressionTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    private fun dns(addresses: List<String>) = NativeDnsResolver(DnsProviderConfig.normalize(mapOf(
        "fixture" to mapOf("server" to "127.0.0.1"))), object : DnsTransport {
        override fun query(query: NativeDnsQuery) = CompletableFuture.completedFuture(NativeDnsAnswer(
            addresses.map { NativeDnsRecord(it, 10000) }))
    }, NativeDnsClock { 1 }, mapping = mapOf("*" to mapOf("dnsName" to "fixture")))

    @Test fun failedIpv6AddressesAreExcludedByIdentityAcrossWireSpellings() {
        dns(listOf("2001:DB8::1", "2001:db8:0:0:0:0:0:1", "2001:db8::2")).use { resolver ->
            val routes = NativeRuntimeRouteResolver(resolver, 1000)
            try {
                val first = routes.select("fixture.test", 443, null)
                val failed = setOf(first.route.destination.address.hostAddress)
                val next = routes.select("fixture.test", 443, null, failed)
                assertEquals(InetAddress.getByName("2001:db8::2"), next.route.destination.address)
                assertThrows(IOException::class.java) {
                    routes.select("fixture.test", 443, null, setOf("2001:DB8::1", "2001:DB8::2"))
                }
            } finally { routes.close() }
        }
    }

    @Test fun exhaustedIpv6PresetCanReachTheExplicitSystemFallback() {
        dns(listOf("::ffff:127.0.0.2")).use { resolver ->
            val routes = NativeRuntimeRouteResolver(resolver, 2000, allowSystemDnsFallback = true)
            try {
                val next = routes.select("localhost", 443, null, setOf("127.0.0.2"))
                assertNotEquals(InetAddress.getByName("127.0.0.2"), next.route.destination.address)
                assertTrue(next.route.destination.address.isLoopbackAddress)
            } finally { routes.close() }
        }
    }

    @Test fun headFailuresNeverWriteAnEntityForPolicyOrValidationErrors() {
        NativeProxyServer(RouteResolver { throw IOException("unavailable") }, null).use { proxy ->
            val address = proxy.start()
            for ((headers, status) in listOf("Host: fixture.test\r\n" to 502,
                "Host: fixture.test\r\nHost: duplicate.test\r\n" to 400,
                "Host: fixture.test\r\nExpect: unsupported\r\n" to 417)) {
                Socket(address.address, address.port).use { client ->
                    client.soTimeout = 3000
                    send(client, "HEAD / HTTP/1.1\r\n${headers}Connection: close\r\n\r\n")
                    val reader = Http1Reader(client.getInputStream())
                    assertEquals(status, reader.readResponse("HEAD")!!.head.status)
                    reader.transferBody(ByteArrayOutputStream())
                    assertEquals(-1, reader.handoff().read())
                }
            }
        }
    }

    @Test fun runtimePreservesTokenMethodsAndServerWideOptionsTargets() {
        for ((method, target) in listOf("M-SEARCH" to "/search", "get" to "/lowercase", "OPTIONS" to "*")) {
            ServerSocket(0, 4, loopback).use { origin ->
                origin.soTimeout = 3000
                val failure = AtomicReference<Throwable?>()
                val worker = Thread {
                    try {
                        origin.accept().use { peer ->
                            peer.soTimeout = 3000
                            val request = Http1Reader(peer.getInputStream()).readRequest()!!
                            assertEquals(method, request.head.method)
                            assertEquals(target, request.head.target.raw)
                            send(peer, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK")
                        }
                    } catch (error: Throwable) { failure.set(error) }
                }.apply { isDaemon = true; start() }
                dns(listOf("127.0.0.1")).use { resolver ->
                    val routes = NativeRuntimeRouteResolver(resolver, 1000)
                    try {
                        NativeProxyServer(routes, null, exchangePolicy = NativeRuntimeRuleAdapter(
                            NativeRuntimeConfig.decode(emptyMap()), routes)).use { proxy ->
                            val address = proxy.start()
                            Socket(address.address, address.port).use { client ->
                                client.soTimeout = 3000
                                send(client, "$method $target HTTP/1.1\r\nHost: fixture.test:${origin.localPort}\r\nConnection: close\r\n\r\n")
                                val reader = Http1Reader(client.getInputStream())
                                assertEquals(200, reader.readResponse(method)!!.head.status)
                                val body = ByteArrayOutputStream()
                                reader.transferBody(body)
                                assertEquals("OK", body.toString("US-ASCII"))
                            }
                        }
                    } finally { routes.close() }
                }
                worker.join(4000)
                assertFalse(worker.isAlive)
                failure.get()?.let { throw AssertionError(it) }
            }
        }
    }

    @Test fun connectionCannotHideRequestContentEncoding() {
        var resolved = false
        NativeProxyServer(RouteResolver { resolved = true; throw IOException("unavailable") }, null).use { proxy ->
            val address = proxy.start()
            Socket(address.address, address.port).use { client ->
                client.soTimeout = 3000
                send(client, "POST / HTTP/1.1\r\nHost: fixture.test\r\nConnection: content-encoding, close\r\n" +
                    "Content-Encoding: gzip\r\nContent-Length: 0\r\n\r\n")
                assertEquals(400, Http1Reader(client.getInputStream()).readResponse("POST")!!.head.status)
            }
        }
        assertFalse(resolved)
    }

    @Test fun connectionCannotHideResponseContentEncoding() {
        ServerSocket(0, 4, loopback).use { origin ->
            origin.soTimeout = 3000
            val failure = AtomicReference<Throwable?>()
            val worker = Thread {
                try {
                    origin.accept().use { peer ->
                        peer.soTimeout = 3000
                        Http1Reader(peer.getInputStream()).readRequest()
                        send(peer, "HTTP/1.1 200 OK\r\nConnection: content-encoding\r\nContent-Encoding: gzip\r\n" +
                            "Content-Length: 4\r\n\r\nbody")
                    }
                } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            NativeProxyServer(RouteResolver {
                NativeProxyRoute(InetSocketAddress(loopback, origin.localPort))
            }, null).use { proxy ->
                val address = proxy.start()
                Socket(address.address, address.port).use { client ->
                    client.soTimeout = 3000
                    send(client, "GET / HTTP/1.1\r\nHost: fixture.test\r\nConnection: close\r\n\r\n")
                    assertEquals(502, Http1Reader(client.getInputStream()).readResponse("GET")!!.head.status)
                }
            }
            worker.join(4000)
            assertFalse(worker.isAlive)
            failure.get()?.let { throw AssertionError(it) }
        }
    }

    private fun send(socket: Socket, text: String) {
        socket.getOutputStream().write(text.toByteArray(Charsets.US_ASCII))
        socket.getOutputStream().flush()
    }
}
