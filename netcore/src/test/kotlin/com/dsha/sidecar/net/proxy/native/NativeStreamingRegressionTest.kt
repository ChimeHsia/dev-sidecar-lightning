package com.dsha.sidecar.net.proxy.native

import com.dsha.sidecar.net.proxy.http.*
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

class NativeStreamingRegressionTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    private fun send(socket: Socket, text: String) {
        socket.getOutputStream().write(text.toByteArray(Charsets.US_ASCII))
        socket.getOutputStream().flush()
    }

    @Test fun progressingResponseOutlivesExchangeBudgetWhileStalledBodyCloses() {
        for (stall in listOf(false, true)) ServerSocket(0, 8, loopback).use { origin ->
            val failure = AtomicReference<Throwable?>()
            val worker = Thread {
                try {
                    origin.accept().use { socket ->
                        Http1Reader(socket.getInputStream()).readRequest()
                        send(socket, "HTTP/1.1 200 OK\r\nContent-Length: 12\r\n\r\n")
                        if (stall) {
                            assertEquals(-1, socket.getInputStream().read())
                        } else repeat(12) { send(socket, "x"); Thread.sleep(80) }
                    }
                } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            NativeProxyServer(RouteResolver { NativeProxyRoute(InetSocketAddress(loopback, origin.localPort)) },
                null, NativeProxyOptions(exchangeTimeoutMillis = 300, readTimeoutMillis = 500)).use { proxy ->
                val address = proxy.start()
                Socket(address.address, address.port).use { client ->
                    client.soTimeout = 3000
                    send(client, "GET / HTTP/1.1\r\nHost: fixture.test\r\nConnection: close\r\n\r\n")
                    val reader = Http1Reader(client.getInputStream())
                    assertEquals(200, reader.readResponse("GET")!!.head.status)
                    val bytes = ByteArrayOutputStream()
                    if (stall) assertThrows(java.io.IOException::class.java) { reader.transferBody(bytes) }
                    else {
                        reader.transferBody(bytes)
                        assertEquals("x".repeat(12), bytes.toString("US-ASCII"))
                    }
                }
            }
            worker.join(3000)
            assertFalse(worker.isAlive)
            failure.get()?.let { throw AssertionError(it) }
        }
    }

    @Test fun tunnelsLeaveOrdinaryWorkersAvailableAndRejectExcessBeforeSuccess() {
        ServerSocket(0, 8, loopback).use { origin ->
            val policy = object : NativeExchangePolicy {
                override fun onRequest(request: NativeProxyRequest): NativeRequestDecision =
                    if (request.head.method == "CONNECT") NativeRequestDecision.Forward(request.head)
                    else NativeRequestDecision.LocalResponse(Http1ResponseHead("HTTP/1.1", 200, "OK", Http1Headers(emptyList())))
            }
            NativeProxyServer(RouteResolver {
                NativeProxyRoute(InetSocketAddress(loopback, origin.localPort), ConnectPolicy.TUNNEL)
            }, null, NativeProxyOptions(workers = 1, maxDuplexConnections = 2), exchangePolicy = policy).use { proxy ->
                val address = proxy.start()
                val clients = mutableListOf<Socket>()
                try {
                    repeat(3) { index ->
                        val client = Socket(address.address, address.port).apply { soTimeout = 2000 }
                        clients.add(client)
                        send(client, "CONNECT fixture.test:443 HTTP/1.1\r\nHost: fixture.test:443\r\n\r\n")
                        assertEquals(if (index < 2) 200 else 503,
                            Http1Reader(client.getInputStream()).readResponse("CONNECT")!!.head.status)
                    }
                    Socket(address.address, address.port).use { client ->
                        client.soTimeout = 2000
                        send(client, "GET / HTTP/1.1\r\nHost: fixture.test\r\n\r\n")
                        assertEquals(200, Http1Reader(client.getInputStream()).readResponse("GET")!!.head.status)
                    }
                    proxy.close()
                    assertEquals(0, proxy.activeSocketCount)
                    for (client in clients.take(2)) assertEquals(-1, client.getInputStream().read())
                } finally { clients.forEach { it.close() } }
            }
        }
    }
}
