package com.dsha.sidecar.net.runtime

import com.dsha.sidecar.net.proxy.http.*
import com.dsha.sidecar.net.proxy.native.NativeProxyOptions
import com.dsha.sidecar.net.proxy.native.NativeResponseEntity
import com.dsha.sidecar.net.proxy.tls.EphemeralTestCa
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import org.junit.Assert.*
import org.junit.Test

class NativeScriptPassThroughTest {
    private val rule = mapOf("script" to "https://assets.test/feature.js",
        "tampermonkeyScript" to "https://assets.test/bootstrap.js")
    private val config = NativeRuntimeConfig.decode(mapOf("server" to mapOf(
        "setting" to mapOf("script" to mapOf("enabled" to true)),
        "intercepts" to mapOf("127.0.0.1" to mapOf(".*" to rule)))))

    @Test fun nonInjectableHeadsNeverReadTheEntity() {
        val request = com.dsha.sidecar.net.rules.native.RuleRequest("127.0.0.1", "/")
        val scripts = NativeRuntimeScripts(config)
        val entity = object : NativeResponseEntity {
            override fun read(maximumBytes: Int): ByteArray = error("Entity must remain unread")
            override fun readIfFits(maximumBytes: Int): ByteArray? = error("Entity must remain unread")
        }
        for (fields in listOf(
            listOf(Http1Header("Content-Range", " bytes 0-4/10")),
            listOf(Http1Header("Cache-Control", " public, no-transform")),
            listOf(Http1Header("Content-Type", " text/html; charset=gbk")),
            listOf(Http1Header("Content-Encoding", " unsupported")),
        )) {
            val headers = if (fields.any { it.name == "Content-Type" }) fields
                else fields + Http1Header("Content-Type", " text/html")
            assertNull(scripts.prepare(request, config.planner.plan(request),
                Http1ResponseHead("HTTP/1.1", 200, "OK", Http1Headers(headers)), entity, true))
        }
    }

    @Test fun validNonInjectableResponsesKeepStatusBodyEncodingAndValidators() {
        val html = "<html><head></head><body>original</body></html>".toByteArray()
        for ((status, extra) in listOf(
            206 to "Content-Range: bytes 0-${html.size - 1}/100\r\n",
            200 to "Cache-Control: no-transform\r\n",
            200 to "Content-Type: text/html; charset=gbk\r\n",
            200 to "Content-Security-Policy: sandbox\r\n",
        )) verifyResponse(html, status, extra)
        verifyResponse("<html><body>no head</body></html>".toByteArray())
        verifyResponse(byteArrayOf(0xff.toByte(), 0xfe.toByte(), 60, 0, 62, 0))
        val compressed = ByteArrayOutputStream().also { bytes ->
            GZIPOutputStream(bytes).use { it.write("<body>compressed fragment</body>".toByteArray()) }
        }.toByteArray()
        verifyResponse(compressed, extra = "Content-Encoding: gzip\r\n")
    }

    @Test fun oversizedFixedChunkedAndCloseDelimitedEntitiesStreamUnchanged() {
        val html = ("<html><head></head><body>" + "x".repeat(1_048_600) + "</body></html>").toByteArray()
        for (framing in listOf("fixed", "chunked", "close")) verifyResponse(html, framing = framing)
    }

    @Test fun chunkExtensionsAndTrailersSurviveAbandonedInspection() {
        val html = "<html><head></head><body>original</body></html>".toByteArray()
        verifyResponse(html, framing = "chunked", trailer = true)
        verifyResponse(html, framing = "chunked", trailer = true, announceTrailer = false)
    }

    private fun verifyResponse(body: ByteArray, status: Int = 200, extra: String = "",
        framing: String = "fixed", trailer: Boolean = false, announceTrailer: Boolean = true) {
        val loopback = InetAddress.getByName("127.0.0.1")
        val failure = AtomicReference<Throwable?>()
        ServerSocket(0, 4, loopback).use { origin ->
            origin.soTimeout = 5000
            val worker = Thread {
                try {
                    origin.accept().use { socket ->
                        socket.soTimeout = 5000
                        Http1Reader(socket.getInputStream()).readRequest()
                        val output = socket.getOutputStream()
                        val headers = if (extra.contains("Content-Type:")) extra else "Content-Type: text/html\r\n$extra"
                        val framingHeaders = when (framing) {
                            "fixed" -> "Content-Length: ${body.size}\r\n"
                            "chunked" -> "Transfer-Encoding: chunked\r\n" +
                                if (trailer && announceTrailer) "Trailer: X-Checksum\r\n" else ""
                            else -> ""
                        }
                        output.write(("HTTP/1.1 $status Test\r\n${headers}${framingHeaders}" +
                            "ETag: original\r\nConnection: close\r\n\r\n").toByteArray())
                        if (framing == "chunked") {
                            output.write("${body.size.toString(16)};source=fixture\r\n".toByteArray())
                            output.write(body)
                            output.write(("\r\n0\r\n" + if (trailer) "X-Checksum: retained\r\n\r\n" else "\r\n").toByteArray())
                        } else output.write(body)
                        output.flush()
                    }
                } catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true; start() }
            NativeRuntime(config, EphemeralTestCa.create().authority(), NativeRuntimeOptions(
                proxy = NativeProxyOptions(readTimeoutMillis = 5000))).use { runtime ->
                val address = runtime.start()
                Socket(address.address, address.port).use { client ->
                    client.soTimeout = 5000
                    client.getOutputStream().write(("GET /page HTTP/1.1\r\nHost: 127.0.0.1:${origin.localPort}\r\n" +
                        "Connection: close\r\n\r\n").toByteArray())
                    val reader = Http1Reader(client.getInputStream())
                    val response = reader.readResponse("GET")!!
                    assertEquals(status, response.head.status)
                    assertEquals(listOf("original"), response.head.headers.values("ETag"))
                    if (extra.contains("Content-Encoding: gzip")) {
                        assertEquals(listOf("gzip"), response.head.headers.values("Content-Encoding"))
                    }
                    val received = ByteArrayOutputStream()
                    val result = reader.transferBody(received, Http1ChunkMode.DECODE)
                    assertArrayEquals(body, received.toByteArray())
                    if (trailer) assertEquals(listOf("retained"), result.trailers.values("X-Checksum"))
                }
            }
            worker.join(5000)
            assertFalse(worker.isAlive)
            failure.get()?.let { throw AssertionError("Origin failed", it) }
        }
    }
}
