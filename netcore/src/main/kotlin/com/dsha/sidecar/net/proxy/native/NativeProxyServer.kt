package com.dsha.sidecar.net.proxy.native

import com.dsha.sidecar.net.proxy.http.*
import com.dsha.sidecar.net.proxy.tls.LeafCertificateCache
import java.io.Closeable
import java.io.ByteArrayOutputStream
import java.io.FilterOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket

internal fun releaseConcurrentSockets(sockets: Iterable<Socket>, release: (Socket) -> Unit) {
    // Concurrent removal can invalidate the size shortcut used by toList().
    for (socket in sockets) release(socket)
}

data class NativeProxyOptions(
    val listenAddress: InetAddress = InetAddress.getByName("127.0.0.1"),
    val port: Int = 0,
    val backlog: Int = 32,
    /** Number of following ports to attempt only when bind reports address-in-use. */
    val portFallbackCount: Int = 0,
    val workers: Int = 4,
    val queuedConnections: Int = 16,
    val connectTimeoutMillis: Int = 5_000,
    val handshakeTimeoutMillis: Int = 10_000,
    val readTimeoutMillis: Int = 15_000,
    val exchangeTimeoutMillis: Int = 60_000,
    val stopTimeoutMillis: Int = 5_000,
    val maxRequestsPerConnection: Int = 100,
    val limits: Http1Limits = Http1Limits(maxHeadBytes = 65_536, maxBodyBytes = Long.MAX_VALUE),
    val downstreamProtocols: List<String> = listOf("TLSv1.3", "TLSv1.2"),
    /** Zero permits idle/long-lived upgraded connections; worker and buffer bounds still apply. */
    val duplexIdleTimeoutMillis: Int = 0,
    val duplexTimeoutMillis: Int = 0,
    /** Half-close and discard grace prevents unread upload bytes from resetting the final response. */
    val earlyResponseCloseTimeoutMillis: Int = 250,
    val maxDuplexConnections: Int = 32,
    val maxIdleUpstreamConnections: Int = 32,
    val upstreamIdleTimeoutMillis: Int = 30_000,
    val dialWorkers: Int = 12,
) {
    init {
        require(listenAddress.isLoopbackAddress && port in 0..65535)
        require(portFallbackCount in 0..100 && (port != 0 || portFallbackCount == 0) && port + portFallbackCount <= 65535)
        require(backlog > 0 && workers in 1..256 && queuedConnections in 1..4096)
        require(listOf(connectTimeoutMillis, handshakeTimeoutMillis, readTimeoutMillis,
            exchangeTimeoutMillis, stopTimeoutMillis, maxRequestsPerConnection).all { it > 0 })
        require(downstreamProtocols.isNotEmpty() &&
            downstreamProtocols.all { it == "TLSv1.2" || it == "TLSv1.3" })
        require(duplexIdleTimeoutMillis >= 0 && duplexTimeoutMillis >= 0)
        require(earlyResponseCloseTimeoutMillis > 0)
        require(maxDuplexConnections in 1..256)
        require(maxIdleUpstreamConnections in 0..256 && upstreamIdleTimeoutMillis in 1..120_000)
        require(dialWorkers in 1..64)
    }
}

enum class NativeProxyState { NEW, STARTING, LISTENING, FAILED, STOPPED }

/** Single-use JVM engine. Binding is synchronous; start returns only after the socket is listening. */
class NativeProxyServer(
    private val resolver: RouteResolver,
    private val certificates: LeafCertificateCache?,
    val options: NativeProxyOptions = NativeProxyOptions(),
    private val transformer: NativeRequestTransformer = NativeRequestTransformer { it.head },
    private val tlsConnector: NativeTlsDialer = NativeTlsConnector(),
    private val exchangePolicy: NativeExchangePolicy = NativeExchangePolicy.Passthrough,
) : Closeable {
    private val lifecycle = Any()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val sequence = AtomicInteger()
    private val threads = ThreadFactory { task ->
        Thread(task, "native-proxy-${sequence.incrementAndGet()}").apply { isDaemon = true }
    }
    private var listener: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workers: ThreadPoolExecutor? = null
    private var helpers: ThreadPoolExecutor? = null
    private var duplexWorkers: ThreadPoolExecutor? = null
    private val duplexSlots = Semaphore(options.maxDuplexConnections)
    private var timer: ScheduledExecutorService? = null
    private var dialRace: NativeDialRace? = null
    private val upstreamPool = NativeUpstreamPool(options.maxIdleUpstreamConnections,
        options.upstreamIdleTimeoutMillis) { connection ->
        connection.close()
        sockets.remove(connection.raw)
    }

    @Volatile var state: NativeProxyState = NativeProxyState.NEW
        private set
    @Volatile var failure: Throwable? = null
        private set
    @Volatile var localAddress: InetSocketAddress? = null
        private set
    val activeSocketCount: Int get() = sockets.size

    fun start(): InetSocketAddress = synchronized(lifecycle) {
        check(state == NativeProxyState.NEW) { "Server is single-use: $state" }
        state = NativeProxyState.STARTING
        var bound = ServerSocket()
        try {
            for (candidate in options.port..options.port + options.portFallbackCount) {
                try {
                    bound.reuseAddress = false
                    bound.bind(InetSocketAddress(options.listenAddress, candidate), options.backlog)
                    break
                } catch (failure: java.net.BindException) {
                    bound.close()
                    if (candidate == options.port + options.portFallbackCount) throw failure
                    bound = ServerSocket()
                }
            }
            listener = bound
            workers = ThreadPoolExecutor(options.workers, options.workers, 0, TimeUnit.MILLISECONDS,
                ArrayBlockingQueue(options.queuedConnections), threads)
            helpers = ThreadPoolExecutor(options.workers, options.workers, 0, TimeUnit.MILLISECONDS,
                ArrayBlockingQueue(options.workers), threads)
            duplexWorkers = ThreadPoolExecutor(0, options.maxDuplexConnections * 2, 30, TimeUnit.SECONDS,
                java.util.concurrent.SynchronousQueue(), threads)
            timer = ScheduledThreadPoolExecutor(1, threads).apply { removeOnCancelPolicy = true }
            dialRace = NativeDialRace(options.dialWorkers, threads)
            timer!!.scheduleWithFixedDelay(upstreamPool::expire, 1, 1, TimeUnit.SECONDS)
            localAddress = bound.localSocketAddress as InetSocketAddress
            state = NativeProxyState.LISTENING
            val ownedListener = bound
            acceptThread = threads.newThread { acceptLoop(ownedListener) }.also { it.start() }
            localAddress!!
        } catch (error: Throwable) {
            runCatching { bound.close() }
            workers?.shutdownNow()
            shutdownHelpers()
            duplexWorkers?.shutdownNow()
            dialRace?.close()
            upstreamPool.close()
            timer?.shutdownNow()
            failure = error
            state = NativeProxyState.FAILED
            throw error
        }
    }

    private fun acceptLoop(bound: ServerSocket) {
        try {
            while (state == NativeProxyState.LISTENING) {
                val socket = bound.accept()
                try {
                    socket.soTimeout = options.readTimeoutMillis
                    socket.tcpNoDelay = true
                    register(socket)
                    workers!!.execute {
                        val scope = SocketScope(socket)
                        try {
                            serve(scope)
                        } finally {
                            if (!scope.detached) {
                                scope.finishDownstreamTls()
                                scope.close()
                            }
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    release(socket)
                } catch (error: Exception) {
                    release(socket)
                    if (state == NativeProxyState.LISTENING && error !is IOException) throw error
                }
            }
        } catch (error: Exception) {
            synchronized(lifecycle) {
                if (state == NativeProxyState.LISTENING) {
                    failure = error
                    state = NativeProxyState.FAILED
                    runCatching { bound.close() }
                    releaseConcurrentSockets(sockets, ::release)
                    workers?.shutdownNow()
                    shutdownHelpers()
                    duplexWorkers?.shutdownNow()
                    dialRace?.close()
                    upstreamPool.close()
                    timer?.shutdownNow()
                }
            }
        }
    }

    private fun register(socket: Socket) = synchronized(lifecycle) {
        if (state != NativeProxyState.LISTENING) {
            socket.close()
            throw IOException("Server stopped")
        }
        sockets.add(socket)
        Unit
    }

    private fun release(socket: Socket) {
        runCatching { socket.close() }
        sockets.remove(socket)
    }

    private fun shutdownHelpers() {
        helpers?.shutdownNow()?.forEach { task ->
            if (task is Future<*>) task.cancel(false)
        }
    }

    private inner class SocketScope(val downstream: Socket) : Closeable {
        private val owned = ConcurrentHashMap.newKeySet<Socket>().apply { add(downstream) }
        var downstreamTls: SSLSocket? = null
        @Volatile var detached = false
        fun open(route: NativeProxyRoute, beforeConnect: (Socket) -> Unit = {}, report: Boolean = true): Socket {
            val socket = Socket()
            owned.add(socket)
            try {
                register(socket)
                beforeConnect(socket)
                try {
                    socket.connect(route.destination, options.connectTimeoutMillis)
                } catch (failure: IOException) {
                    if (report && state == NativeProxyState.LISTENING) {
                        runCatching { route.socketOutcome(NativeSocketOutcome.CONNECT_FAILED) }
                    }
                    throw failure
                }
                if (report) runCatching { route.socketOutcome(NativeSocketOutcome.CONNECTED) }
                socket.soTimeout = options.readTimeoutMillis
                socket.tcpNoDelay = true
                return socket
            } catch (error: Exception) {
                drop(socket)
                throw error
            }
        }
        fun drop(socket: Socket) {
            release(socket)
            owned.remove(socket)
        }
        fun adopt(socket: Socket) { owned.add(socket) }
        fun detach(socket: Socket) { owned.remove(socket) }
        fun closeUpstreams() {
            for (socket in owned) if (socket !== downstream) drop(socket)
        }
        fun finishDownstreamTls() {
            val secure = downstreamTls ?: return
            val abort = try {
                timer!!.schedule({ runCatching { downstream.close() } },
                    options.stopTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            } catch (_: RejectedExecutionException) {
                runCatching { downstream.close() }
                null
            }
            try {
                // Normal completion sends close_notify; the raw transport still bounds a blocked close.
                runCatching { secure.close() }
            } finally {
                abort?.cancel(false)
            }
        }
        override fun close() {
            releaseConcurrentSockets(owned, ::drop)
        }
    }

    private inner class Deadline(scope: SocketScope, millis: Int) : Closeable {
        val expired = AtomicBoolean()
        private val task = timer!!.schedule({
            expired.set(true)
            scope.close()
        }, millis.toLong(), TimeUnit.MILLISECONDS)
        override fun close() { task.cancel(false) }
    }

    private fun serve(scope: SocketScope) {
        var downstream: Socket = scope.downstream
        var reader = Http1Reader(downstream.getInputStream(), options.limits, bufferInput = false)
        var bound: NativeAuthority? = null
        var count = 0
        while (state == NativeProxyState.LISTENING && count < options.maxRequestsPerConnection) {
            val output = downstream.getOutputStream()
            val headExpired = AtomicBoolean()
            val headDeadline = timer!!.schedule({
                headExpired.set(true)
                runCatching { scope.downstream.close() }
            }, options.exchangeTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            val request = try {
                reader.readRequest() ?: return
            } catch (_: SocketTimeoutException) {
                error(output, 408)
                return
            } catch (_: Http1Exception) {
                error(output, 400)
                return
            } catch (_: IOException) {
                return
            } finally {
                headDeadline.cancel(false)
            }
            if (headExpired.get()) return
            count++
            try {
                val validated = validateRequest(request.head, bound)
                val negotiation = NativeHttpNegotiation.request(request)
                if (request.head.method == "CONNECT" && request.head.headers.values("Expect").isNotEmpty()) {
                    throw NativeClientFailure(417)
                }
                if (request.head.method == "CONNECT") {
                    if (request.framing != Http1BodyFraming.None &&
                        request.framing != Http1BodyFraming.Fixed(0)) throw NativeClientFailure(400)
                    val decision = requestDecision(validated)
                    if (decision is NativeRequestDecision.LocalResponse) {
                        localResponse(scope, downstream, output, validated, decision)
                        return
                    }
                    decision as NativeRequestDecision.Forward
                    val selected = trustedForward(validated, request, negotiation, decision)
                    if (selected.authority != validated.authority) {
                        throw NativeUpstreamFailure("CONNECT identity rewrites require a separate tunnel contract")
                    }
                    reader.transferBody(DISCARD)
                    val route = decision.route ?: resolver.resolve(selected)
                    when (route.connectPolicy) {
                        ConnectPolicy.BLOCK -> { error(output, 403); return }
                        ConnectPolicy.TUNNEL -> {
                            tunnel(scope, reader.handoff(), output, route)
                            return
                        }
                        ConnectPolicy.MITM -> {
                            val cache = certificates ?: throw IOException("MITM certificate cache required")
                            val leaf = cache.get(validated.authority.host)
                            reader.handoff()
                            output.write(CONNECT_OK)
                            output.flush()
                            try {
                                Deadline(scope, options.handshakeTimeoutMillis).use {
                                    val secure = leaf.sslContext.socketFactory.createSocket(
                                        scope.downstream, scope.downstream.inetAddress.hostAddress,
                                        scope.downstream.port, true,
                                    ) as SSLSocket
                                    scope.downstreamTls = secure
                                    secure.useClientMode = false
                                    secure.enabledProtocols = options.downstreamProtocols
                                        .filter { it in SUPPORTED_TLS && it in secure.supportedProtocols }.toTypedArray()
                                        .also { check(it.isNotEmpty()) }
                                    secure.soTimeout = options.handshakeTimeoutMillis
                                    secure.startHandshake()
                                    secure.soTimeout = options.readTimeoutMillis
                                    downstream = secure
                                }
                            } catch (_: Exception) {
                                return // HTTP cannot be written after the CONNECT success / TLS handoff.
                            }
                            reader = Http1Reader(downstream.getInputStream(), options.limits)
                            bound = validated.authority
                        }
                    }
                } else {
                    val last = count == options.maxRequestsPerConnection
                    if (!forward(scope, downstream, reader, output, request, validated, negotiation, last)) return
                }
            } catch (bad: NativeClientFailure) {
                error(output, bad.status, request.head.method)
                return
            } catch (_: Http1Exception) {
                error(output, 400, request.head.method)
                return
            } catch (_: SocketTimeoutException) {
                error(output, 504, request.head.method)
                return
            } catch (_: Exception) {
                error(output, 502, request.head.method)
                return
            } finally {
                runCatching { exchangePolicy.onExchangeComplete() }
            }
        }
    }

    private fun forward(
        scope: SocketScope,
        clientSocket: Socket,
        downstream: Http1Reader,
        output: OutputStream,
        request: Http1Request,
        validated: NativeProxyRequest,
        negotiation: NativeHttpNegotiation,
        last: Boolean,
    ): Boolean {
        var committed = false
        var upload: NativeUpload? = null
        var responseWait: NativeResponseWait? = null
        var upstreamAttempt: NativeUpstreamAttempt? = null
        var connection: NativeUpstreamConnection? = null
        var abandonUpload = false
        val upstreamRaw = AtomicReference<Socket?>()
        val writingClient = AtomicBoolean()
        val timedOut = AtomicBoolean()
        val exchangeExpired = AtomicBoolean()
        val bufferingUpload = AtomicBoolean()
        val responseStarted = AtomicBoolean()
        val responseTimeoutMillis = AtomicInteger(options.readTimeoutMillis)
        val lastProgress = AtomicLong(System.nanoTime())
        val progress = { lastProgress.set(System.nanoTime()) }
        val clientOutput = object : FilterOutputStream(output) {
            override fun write(value: Int) {
                writingClient.set(true)
                try { out.write(value); progress() } finally { writingClient.set(false) }
            }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                writingClient.set(true)
                try { out.write(bytes, offset, length); progress() } finally { writingClient.set(false) }
            }
            override fun flush() {
                writingClient.set(true)
                try { out.flush(); progress() } finally { writingClient.set(false) }
            }
        }
        // The response worker remains free to send a timeout while the upload helper is blocked.
        val interval = minOf(options.exchangeTimeoutMillis, options.readTimeoutMillis, 100).toLong()
        val deadline = timer!!.scheduleWithFixedDelay({
            val budget = if (responseStarted.get()) responseTimeoutMillis.get()
                else maxOf(options.exchangeTimeoutMillis, responseTimeoutMillis.get())
            if (System.nanoTime() - lastProgress.get() >= TimeUnit.MILLISECONDS.toNanos(budget.toLong())) {
                exchangeExpired.set(true)
                timedOut.set(true)
                upstreamRaw.get()?.let { runCatching { it.close() } }
                scope.closeUpstreams()
                if (writingClient.get() || bufferingUpload.get()) runCatching { scope.downstream.close() }
            }
        }, interval, interval, TimeUnit.MILLISECONDS)
        try {
            var transformed: Http1RequestHead
            var checked: NativeProxyRequest
            var outgoing: Http1RequestHead
            try {
                transformed = transformer.transform(validated)
                checked = validateRequest(transformed, validated.connectAuthority)
                if (checked.authority != validated.authority || checked.secure != validated.secure ||
                    transformed.method != request.head.method ||
                    Http1Framing.request(transformed, options.limits) != request.framing
                ) throw NativeClientFailure(400)
                if (NativeHttpNegotiation.request(Http1Request(transformed, request.framing)) != negotiation) {
                    throw NativeClientFailure(400)
                }
                hopHeaders(transformed.headers, client = true, upgrade = negotiation.upgrade != null)
                Http1HeadCodec.writeRequest(DISCARD, transformed, options.limits)
            } catch (_: Http1Exception) {
                throw NativeClientFailure(400)
            }
            val decision = requestDecision(checked)
            if (decision is NativeRequestDecision.LocalResponse) {
                localResponse(scope, clientSocket, clientOutput, checked, decision)
                return false
            }
            decision as NativeRequestDecision.Forward
            checked = trustedForward(checked, request, negotiation, decision)
            transformed = checked.head
            try {
                val target = when (val target = transformed.target) {
                    is Http1Target.Absolute -> Http1Target.Origin(target.originForm)
                    else -> target
                }
                val headers = hopHeaders(transformed.headers, client = true,
                    upgrade = negotiation.upgrade != null).fields.filterNot {
                    it.name.equals("Host", true) ||
                        (it.name.equals("Expect", true) &&
                            (!negotiation.expectContinue || !hasRequestBody(request.framing)))
                } + Http1Header("Host", " ${checked.authority.wire}") +
                    Http1Header("Connection", if (negotiation.upgrade == null) " keep-alive" else " Upgrade")
                outgoing = transformed.copy(target = target, version = "HTTP/1.1", headers = Http1Headers(headers))
                Http1HeadCodec.writeRequest(DISCARD, outgoing, options.limits)
            } catch (failure: Http1Exception) {
                throw NativeUpstreamFailure("Invalid policy forwarding head", failure)
            }
            val persistent = !last &&
                Http1Persistence.isPersistent(request.head.version, request.head.headers) &&
                Http1Persistence.isPersistent(transformed.version, transformed.headers)
            var route = decision.route ?: resolver.resolve(checked)
            val bodyLimit = exchangePolicy.replayBodyLimit(checked).coerceIn(0, 1_048_576)
            val fixedBody = request.framing as? Http1BodyFraming.Fixed
            val bufferedBody = if (fixedBody != null && fixedBody.length > 0 &&
                fixedBody.length <= bodyLimit && !negotiation.expectContinue && negotiation.upgrade == null) {
                bufferingUpload.set(true)
                try {
                    ByteArrayOutputStream(fixedBody.length.toInt()).also { bytes ->
                        downstream.transferBody(object : OutputStream() {
                            override fun write(value: Int) { bytes.write(value); progress() }
                            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                                bytes.write(buffer, offset, length)
                                progress()
                            }
                        })
                    }.toByteArray()
                } finally { bufferingUpload.set(false) }
            } else null
            var downstreamConsumed = bufferedBody != null
            var retries = 0
            var informationalCommitted = false
            var staleRetried = false
            attempts@ while (true) {
                var receivedFinal = false
                var reused = false
                try {
                    val readTimeoutMillis = route.readTimeoutMillis ?: options.readTimeoutMillis
                    responseTimeoutMillis.set(readTimeoutMillis)
                    if (checked.secure && route.tls == null && !route.permitsPlaintext) throw IOException("HTTPS route requires explicit TLS policy")
                    val key = upstreamKey(checked, route)
                    val cached = if (negotiation.upgrade == null) upstreamPool.take(key) else null
                    reused = cached != null
                    val selected = cached ?: connectUpstream(scope, route, tlsConnector.snapshot())
                    connection = selected
                    scope.adopt(selected.raw)
                    upstreamRaw.set(selected.raw)
                    route = selected.route.copy(readTimeoutMillis = route.readTimeoutMillis)
                    val raw = selected.raw
                    val upstream = selected.socket
                    if (timedOut.get()) throw SocketTimeoutException("Exchange deadline")
                    upstream.soTimeout = readTimeoutMillis
                    val upstreamOutput = upstream.getOutputStream()
                    Http1HeadCodec.writeRequest(upstreamOutput, outgoing, options.limits)
                    upstreamOutput.flush()
                    val wait = NativeResponseWait(upstream, raw, timer!!, readTimeoutMillis, timedOut,
                        hasRequestBody(request.framing), negotiation.expectContinue)
                    responseWait = wait
                    if (bufferedBody != null) {
                        upstreamOutput.write(bufferedBody)
                        upstreamOutput.flush()
                        wait.bodyFinished()
                    } else if (hasRequestBody(request.framing)) {
                        upload = NativeUpload(downstream, upstreamOutput, raw, helpers!!,
                            negotiation.expectContinue, wait::bodyFinished, progress)
                    } else if (!downstreamConsumed) {
                        downstream.transferBody(DISCARD)
                        downstreamConsumed = true
                    }
                    selected.onRead = { wait.progress(); progress() }
                    val responses = selected.reader
                    val attempt = NativeUpstreamAttempt(responses, wait) { scope.drop(raw) }
                    upstreamAttempt = attempt
                    var informational = 0
                    while (true) {
                        val upstreamResponse = attempt.readHead(transformed.method)
                        if (upstreamResponse.head.status >= 200 && !informationalCommitted &&
                            negotiation.upgrade == null && (!hasRequestBody(request.framing) || bufferedBody != null)) {
                            val next = exchangePolicy.retry(checked, route, retries, status = upstreamResponse.head.status)
                            if (next != null) {
                                if (++retries > 16) throw NativeUpstreamFailure("Retry limit exceeded")
                                attempt.close()
                                upstreamAttempt = null
                                responseWait = null
                                checked = trustedForward(checked, request, negotiation, next)
                                transformed = checked.head
                                outgoing = retryHead(checked, outgoing)
                                route = next.route ?: resolver.resolve(checked)
                                continue@attempts
                            }
                        }
                        if (upstreamResponse.head.status >= 200) {
                            receivedFinal = true
                            progress()
                            responseStarted.set(true)
                        }
                        val response = policyResponse(checked, upstreamResponse)
                        if (timedOut.get()) throw SocketTimeoutException("Response head deadline")
                        upload?.throwClientFailure()
                        if (response.head.status == 101) {
                            validateUpstreamUpgrade(response, negotiation.upgrade)
                            upload?.settleFinalResponse()
                            if (upload?.bodyComplete?.get() == false) {
                                throw NativeUpstreamFailure("Upstream upgraded before request body completed")
                            }
                            upload?.await(options.stopTimeoutMillis)
                            val head = response.head.copy(headers = Http1Headers(
                                hopHeaders(response.head.headers, client = false, upgrade = true).fields +
                                    Http1Header("Connection", " Upgrade")))
                            Http1HeadCodec.writeResponse(DISCARD, head, transformed.method, options.limits)
                            if (timedOut.get()) throw SocketTimeoutException("Exchange deadline")
                            wait.close()
                            duplex(scope, downstream.handoff(), clientOutput, responses.handoff(),
                                upstreamOutput, clientSocket, upstream) {
                                committed = true
                                Http1HeadCodec.writeResponse(clientOutput, head, transformed.method, options.limits)
                                clientOutput.flush()
                                deadline.cancel(false)
                                if (timedOut.get()) throw SocketTimeoutException("Upgrade handshake deadline")
                            }
                            return false
                        }
                        if (response.framing == Http1BodyFraming.Handoff) throw NativeUpstreamFailure("Unexpected handoff")
                        val interim = response.head.status in 100..199
                        if (interim && ++informational > 16) throw IOException("Too many informational responses")
                        if (!interim) {
                            upload?.settleFinalResponse()
                            upload?.throwClientFailure()
                            abandonUpload = upload?.bodyComplete?.get() == false
                            if (abandonUpload) upload?.cancel()
                            val entity = NativeResponseEntityReader(responses, response.framing, options.limits.maxBodyBytes)
                            val prepared = exchangePolicy.onResponseEntity(checked, response.head, entity)
                            if (prepared != null) {
                                val head = preparedResponse(request.head, response.head, prepared, entity.complete)
                                if (timedOut.get()) throw SocketTimeoutException("Exchange deadline")
                                committed = true
                                Http1HeadCodec.writeResponse(clientOutput, head, transformed.method, options.limits)
                                clientOutput.write(prepared.body)
                                clientOutput.flush()
                                if (!abandonUpload) upload?.await(options.stopTimeoutMillis)
                                if (recycleUpstream(scope, selected, key, upstreamResponse, negotiation, abandonUpload,
                                    wait, timedOut.get())) {
                                    upstreamAttempt = null; responseWait = null; connection = null; upstreamRaw.set(null)
                                }
                                return false
                            }
                            if (entity.consumed) throw NativeUpstreamFailure("Consumed response cannot stream unchanged")
                        }
                        val decode = request.head.version == "HTTP/1.0" && response.framing == Http1BodyFraming.Chunked
                        val close = !persistent || abandonUpload || decode ||
                            response.framing == Http1BodyFraming.CloseDelimited
                        var responseHeaders = hopHeaders(response.head.headers, client = false).fields
                        if (decode) responseHeaders = responseHeaders.filterNot {
                            it.name.equals("Transfer-Encoding", true) || it.name.equals("Trailer", true)
                        }
                        if (!interim) responseHeaders = responseHeaders +
                            Http1Header("Connection", if (close) " close" else " keep-alive")
                        val head = response.head.copy(version = request.head.version, headers = Http1Headers(responseHeaders))
                        if (timedOut.get()) throw SocketTimeoutException("Exchange deadline")
                        Http1HeadCodec.writeResponse(DISCARD, head, transformed.method, options.limits)
                        if (!interim) committed = true
                        else informationalCommitted = true
                        Http1HeadCodec.writeResponse(clientOutput, head, transformed.method, options.limits)
                        responses.transferBody(clientOutput, if (decode) Http1ChunkMode.DECODE else Http1ChunkMode.PRESERVE)
                        clientOutput.flush()
                        if (response.head.status == 100) {
                            wait.continued()
                            upload?.allowBody()
                        }
                        if (!interim) {
                            if (!abandonUpload) upload?.await(options.stopTimeoutMillis)
                            if (recycleUpstream(scope, selected, key, upstreamResponse, negotiation, abandonUpload,
                                wait, timedOut.get())) {
                                upstreamAttempt = null; responseWait = null; connection = null; upstreamRaw.set(null)
                            }
                            return !close
                        }
                    }
                } catch (failure: Exception) {
                    if (committed || informationalCommitted || receivedFinal || exchangeExpired.get() ||
                        state != NativeProxyState.LISTENING || negotiation.upgrade != null ||
                        hasRequestBody(request.framing) && bufferedBody == null ||
                        failure is NativeClientFailure || Thread.currentThread().isInterrupted) throw failure
                    if (reused && !staleRetried && checked.head.method in listOf("GET", "HEAD", "OPTIONS") &&
                        !hasRequestBody(request.framing)) {
                        staleRetried = true
                        timedOut.set(false)
                        upstreamAttempt?.close()
                        responseWait?.close()
                        connection?.close()
                        connection = null
                        upstreamAttempt = null
                        responseWait = null
                        upstreamRaw.getAndSet(null)?.let(scope::drop)
                        continue@attempts
                    }
                    val next = exchangePolicy.retry(checked, route, retries, failure = failure) ?: throw failure
                    if (exchangeExpired.get()) throw SocketTimeoutException("Exchange deadline")
                    timedOut.set(false)
                    if (++retries > 16) throw failure
                    upstreamAttempt?.close()
                    responseWait?.close()
                    upstreamRaw.getAndSet(null)?.let(scope::drop)
                    upstreamAttempt = null
                    responseWait = null
                    connection?.close()
                    connection = null
                    checked = trustedForward(checked, request, negotiation, next)
                    transformed = checked.head
                    outgoing = retryHead(checked, outgoing)
                    route = next.route ?: resolver.resolve(checked)
                }
            }
        } catch (failure: Exception) {
            if (!committed && !scope.downstream.isClosed) {
                val clientFailure = upload?.failure?.get() as? NativeClientFailure
                val status = when {
                    clientFailure != null -> clientFailure.status
                    failure is NativeClientFailure -> failure.status
                    failure is SocketTimeoutException || timedOut.get() -> 504
                    else -> 502
                }
                error(clientOutput, status, request.head.method)
            }
            return false
        } finally {
            if (!scope.detached) {
                upload?.cancel()
                if (upstreamAttempt != null) {
                    upstreamAttempt.close()
                } else {
                    responseWait?.close()
                    upstreamRaw.get()?.let(scope::drop)
                }
                connection?.close()
                if (upload != null) {
                    if (!upload.bodyComplete.get() || abandonUpload) {
                        finishEarlyResponse(scope, clientSocket, upload)
                    } else if (state == NativeProxyState.LISTENING) {
                        runCatching { upload.await(options.stopTimeoutMillis) }
                    }
                }
            }
            deadline.cancel(false)
        }
    }

    private fun retryHead(request: NativeProxyRequest, previous: Http1RequestHead): Http1RequestHead {
        val target = when (val value = request.head.target) {
            is Http1Target.Absolute -> Http1Target.Origin(value.originForm)
            else -> value
        }
        val fields = hopHeaders(request.head.headers, client = true).fields.filterNot {
            it.name.equals("Host", true) || it.name.equals("Connection", true)
        } + Http1Header("Host", " ${request.authority.wire}") + Http1Header("Connection", " keep-alive")
        return previous.copy(target = target, headers = Http1Headers(fields))
    }

    private fun upstreamKey(request: NativeProxyRequest, route: NativeProxyRoute) = NativeUpstreamKey(
        request.authority, route.tls, route.poolIdentity,
        route.destination.takeIf { route.poolIdentity == null }, request.secure)

    private fun connectUpstream(scope: SocketScope, route: NativeProxyRoute,
        dialer: NativeTlsDialer): NativeUpstreamConnection {
        fun dial(candidate: NativeProxyRoute, before: (Socket) -> Unit,
            cancelled: () -> Boolean): NativeUpstreamConnection {
            var raw: Socket? = null
            try {
                val opened = scope.open(candidate, { raw = it; before(it) }, report = false)
                val socket = candidate.tls?.let { policy ->
                    val expired = AtomicBoolean()
                    val deadline = timer!!.schedule({ expired.set(true); runCatching { opened.close() } },
                        options.handshakeTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
                    try {
                        dialer.connect(opened, policy, options.handshakeTimeoutMillis)
                    } catch (failure: Exception) {
                        if (expired.get()) throw SocketTimeoutException("TLS handshake deadline")
                        throw failure
                    } finally { deadline.cancel(false) }
                } ?: opened
                if (cancelled()) throw IOException("Dial race cancelled")
                runCatching { candidate.socketOutcome(NativeSocketOutcome.CONNECTED) }
                return NativeUpstreamConnection(candidate.copy(alternatives = emptyList()), opened, socket, options.limits)
            } catch (failure: Exception) {
                raw?.let(scope::drop)
                if (!cancelled() && !Thread.currentThread().isInterrupted && state == NativeProxyState.LISTENING) {
                    runCatching { candidate.socketOutcome(NativeSocketOutcome.CONNECT_FAILED) }
                }
                throw failure
            }
        }
        if (route.alternatives.isEmpty()) return dial(route, {}, { false })
        val candidates = listOf(route) + route.alternatives.map {
            it.copy(tls = route.tls, readTimeoutMillis = route.readTimeoutMillis,
                permitsPlaintext = route.permitsPlaintext)
        }
        return dialRace!!.connect(candidates,
            options.connectTimeoutMillis.toLong() + options.handshakeTimeoutMillis, ::dial) {
            it.close(); scope.drop(it.raw)
        }
    }

    private fun recycleUpstream(scope: SocketScope, connection: NativeUpstreamConnection,
        key: NativeUpstreamKey, response: Http1Response, negotiation: NativeHttpNegotiation,
        abandonUpload: Boolean, wait: NativeResponseWait, timedOut: Boolean): Boolean {
        if (options.maxIdleUpstreamConnections == 0 || state != NativeProxyState.LISTENING ||
            negotiation.upgrade != null || abandonUpload || timedOut ||
            response.framing == Http1BodyFraming.CloseDelimited || response.framing == Http1BodyFraming.Handoff ||
            !Http1Persistence.isPersistent(response.head.version, response.head.headers) ||
            !connection.reader.canReuse()) return false
        wait.close()
        scope.detach(connection.raw)
        upstreamPool.put(key, connection)
        return true
    }

    private fun requestDecision(request: NativeProxyRequest): NativeRequestDecision = try {
        exchangePolicy.onRequest(request)
    } catch (failure: SocketTimeoutException) {
        throw failure
    } catch (failure: Exception) {
        throw NativeUpstreamFailure("Request policy failed", failure)
    }

    private fun trustedForward(
        original: NativeProxyRequest,
        request: Http1Request,
        negotiation: NativeHttpNegotiation,
        decision: NativeRequestDecision.Forward,
    ): NativeProxyRequest = try {
        val head = decision.head
        // A trusted rewrite can select a new logical authority, but cannot change transport scheme,
        // method, body interpretation, or negotiate a different protocol behind the client's back.
        val rewrittenBound = if (original.secure && head.method != "CONNECT") {
            val hosts = head.headers.values("Host")
            if (hosts.size != 1) throw Http1Exception("Exactly one rewritten Host is required")
            NativeAuthority.parse(hosts.single(), 443)
        } else null
        val checked = validateRequest(head, rewrittenBound)
        if (head.method != original.head.method || checked.secure != original.secure ||
            Http1Framing.request(head, options.limits) != request.framing ||
            NativeHttpNegotiation.request(Http1Request(head, request.framing)) != negotiation
        ) throw Http1Exception("Policy changed method, scheme, framing or negotiation")
        hopHeaders(head.headers, client = false, upgrade = negotiation.upgrade != null)
        Http1HeadCodec.writeRequest(DISCARD, head, options.limits)
        checked.copy(connectAuthority = original.connectAuthority)
    } catch (failure: Exception) {
        throw NativeUpstreamFailure("Invalid trusted request decision", failure)
    }

    private fun policyResponse(request: NativeProxyRequest, response: Http1Response): Http1Response = try {
        val head = exchangePolicy.onResponseHead(request, response.head)
        val protected = if (response.head.status == 101) listOf("Content-Length", "Transfer-Encoding",
            "Upgrade", "Sec-WebSocket-Accept", "Sec-WebSocket-Protocol", "Sec-WebSocket-Extensions")
            else listOf("Content-Length", "Transfer-Encoding", "Content-Encoding")
        if (head.status != response.head.status || head.version != response.head.version ||
            Http1Framing.response(head, request.head.method, options.limits) != response.framing ||
            protected.any { head.headers.values(it) != response.head.headers.values(it) }
        ) throw Http1Exception("Response policy changed framing or protocol identity")
        hopHeaders(head.headers, client = false, upgrade = head.status == 101)
        Http1HeadCodec.writeResponse(DISCARD, head, request.head.method, options.limits)
        response.copy(head = head)
    } catch (failure: Exception) {
        throw NativeUpstreamFailure("Invalid response policy head", failure)
    }

    private fun preparedResponse(
        request: Http1RequestHead,
        upstream: Http1ResponseHead,
        prepared: NativePreparedResponse,
        complete: Boolean,
    ): Http1ResponseHead {
        val supplied = prepared.head
        if (!complete || request.method == "HEAD" || upstream.status in listOf(204, 205, 304) ||
            supplied.status != upstream.status || supplied.version != upstream.version ||
            prepared.body.size > options.limits.maxBodyBytes ||
            supplied.headers.values("Content-Length") != listOf(prepared.body.size.toString()) ||
            supplied.headers.values("Transfer-Encoding").isNotEmpty() ||
            supplied.headers.values("Trailer").isNotEmpty()
        ) throw NativeUpstreamFailure("Invalid prepared response")
        val head = supplied.copy(version = request.version, headers = Http1Headers(
            hopHeaders(supplied.headers, client = false).fields + Http1Header("Connection", " close")))
        Http1HeadCodec.writeResponse(DISCARD, head, request.method, options.limits)
        return head
    }

    private fun localResponse(
        scope: SocketScope,
        client: Socket,
        output: OutputStream,
        request: NativeProxyRequest,
        response: NativeRequestDecision.LocalResponse,
    ) {
        val body = response.body
        val head = try {
            val supplied = response.head
            if (supplied.status !in 200..599 || (request.head.method == "CONNECT" && supplied.status in 200..299) ||
                body.size > 65_536 || body.size > options.limits.maxBodyBytes ||
                supplied.headers.values("Transfer-Encoding").isNotEmpty() ||
                (supplied.status in listOf(204, 304) && body.isNotEmpty())
            ) throw Http1Exception("Invalid local response status, body or quota")
            val lengths = supplied.headers.values("Content-Length")
            if (lengths.isNotEmpty() && lengths != listOf(body.size.toString())) {
                throw Http1Exception("Local Content-Length does not match body")
            }
            val headers = hopHeaders(supplied.headers, client = false).fields
                .filterNot { it.name.equals("Content-Length", true) } +
                (if (supplied.status in listOf(204, 304)) emptyList()
                    else listOf(Http1Header("Content-Length", " ${body.size}"))) +
                Http1Header("Connection", " close")
            supplied.copy(version = request.head.version, headers = Http1Headers(headers)).also {
                Http1HeadCodec.writeResponse(DISCARD, it, request.head.method, options.limits)
            }
        } catch (failure: Exception) {
            throw NativeUpstreamFailure("Invalid local policy response", failure)
        }
        try {
            Deadline(scope, options.exchangeTimeoutMillis).use {
                Http1HeadCodec.writeResponse(output, head, request.head.method, options.limits)
                if (request.head.method != "HEAD") output.write(body)
                output.flush()
            }
        } catch (_: IOException) {
            return // A partial local response cannot be followed by a second HTTP error.
        }
        if (hasRequestBody(Http1Framing.request(request.head, options.limits))) {
            finishEarlyResponse(scope, client, null)
        }
    }

    private fun finishEarlyResponse(scope: SocketScope, client: Socket, upload: NativeUpload?) {
        if (state != NativeProxyState.LISTENING || scope.downstream.isClosed) return
        val abort = try {
            timer!!.schedule({ runCatching { scope.downstream.close() } },
                options.earlyResponseCloseTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            runCatching { scope.downstream.close() }
            return
        }
        try {
            // Send ordered EOF after the final body, before aborting a still-writing peer.
            runCatching { client.shutdownOutput() }
            upload?.await(options.stopTimeoutMillis)
            // Only after the helper has relinquished input can the worker discard terminal data.
            if (!scope.downstream.isClosed) {
                client.soTimeout = options.earlyResponseCloseTimeoutMillis
                val buffer = ByteArray(options.limits.bufferBytes)
                val input = client.getInputStream()
                while (input.read(buffer) >= 0) { /* discard during the bounded close grace */ }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            // The peer or grace deadline closed the terminal connection.
        } finally {
            abort.cancel(false)
            runCatching { scope.downstream.close() }
        }
    }

    private fun hopHeaders(headers: Http1Headers, client: Boolean, upgrade: Boolean = false): Http1Headers {
        val nominated = headers.tokens("Connection").map { it.lowercase(java.util.Locale.ROOT) }.toSet()
        if (nominated.any { it in setOf("host", "content-length", "transfer-encoding", "content-encoding", "trailer", "expect",
                "sec-websocket-key", "sec-websocket-accept", "sec-websocket-version", "sec-websocket-protocol") }) {
            if (client) throw NativeClientFailure(400) else throw IOException("Hop field hides message framing")
        }
        val remove = nominated + setOf("connection", "proxy-connection", "keep-alive", "upgrade",
            "proxy-authenticate", "proxy-authorization", "te")
        return Http1Headers(headers.fields.filterNot {
            it.name.lowercase(java.util.Locale.ROOT) in remove && !(upgrade && it.name.equals("Upgrade", true))
        })
    }

    private fun tunnel(
        scope: SocketScope,
        input: InputStream,
        output: OutputStream,
        route: NativeProxyRoute,
    ) {
        require(route.tls == null) { "TUNNEL is an opaque TCP route" }
        val raw = scope.open(route)
        var established = false
        try {
            duplex(scope, input, output, raw.getInputStream(), raw.getOutputStream(), scope.downstream, raw) {
                output.write(CONNECT_OK)
                output.flush()
                established = true
            }
        } catch (failure: Exception) {
            if (!established) throw failure
        } finally {
            if (!scope.detached) scope.drop(raw)
        }
    }

    private fun duplex(
        scope: SocketScope,
        clientInput: InputStream,
        clientOutput: OutputStream,
        upstreamInput: InputStream,
        upstreamOutput: OutputStream,
        clientSocket: Socket,
        upstreamSocket: Socket,
        begin: () -> Unit,
    ) {
        if (!duplexSlots.tryAcquire()) throw NativeClientFailure(503)
        val ready = CountDownLatch(1)
        val started = AtomicBoolean()
        var helper: Future<*>? = null
        var relay: Future<*>? = null
        try {
            clientSocket.soTimeout = options.duplexIdleTimeoutMillis
            upstreamSocket.soTimeout = options.duplexIdleTimeoutMillis
            helper = duplexWorkers!!.submit {
                try {
                    ready.await()
                    if (started.get()) {
                        pump(upstreamInput, clientOutput)
                        clientSocket.shutdownOutput()
                    }
                } catch (_: Exception) {
                    scope.close()
                }
            }
            val downstreamRelay = helper
            relay = duplexWorkers!!.submit {
                var deadline: Deadline? = null
                try {
                    ready.await()
                    if (started.get()) {
                        if (options.duplexTimeoutMillis > 0) deadline = Deadline(scope, options.duplexTimeoutMillis)
                        pump(clientInput, upstreamOutput)
                        upstreamSocket.shutdownOutput()
                        downstreamRelay.get()
                    }
                } catch (_: Exception) {
                    scope.close()
                } finally {
                    deadline?.close()
                    scope.close()
                    runCatching { downstreamRelay.get(options.stopTimeoutMillis.toLong(), TimeUnit.MILLISECONDS) }
                    scope.finishDownstreamTls()
                    duplexSlots.release()
                }
            }
            begin()
            scope.detached = true
            started.set(true)
        } catch (failure: Exception) {
            scope.close()
            helper?.cancel(true)
            if (relay == null) duplexSlots.release()
            throw failure
        } finally {
            ready.countDown()
        }
    }

    private fun pump(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(options.limits.bufferBytes)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return
            output.write(buffer, 0, count)
            output.flush()
        }
    }

    private fun error(output: OutputStream, status: Int, requestMethod: String = "GET") {
        val reason = when (status) {
            400 -> "Bad Request"
            403 -> "Forbidden"
            408 -> "Request Timeout"
            417 -> "Expectation Failed"
            503 -> "Service Unavailable"
            504 -> "Gateway Timeout"
            else -> "Bad Gateway"
        }
        runCatching {
            val message = "$status $reason\n".toByteArray(Charsets.US_ASCII)
            val body = if (message.size <= options.limits.maxBodyBytes) message else byteArrayOf()
            Http1HeadCodec.writeResponse(output, Http1ResponseHead("HTTP/1.1", status, reason,
                Http1Headers(listOf(Http1Header("Content-Length", " ${body.size}"),
                    Http1Header("Connection", " close")))), requestMethod, options.limits)
            if (requestMethod != "HEAD") output.write(body)
            output.flush()
        }
    }

    override fun close() {
        val accept: Thread?
        synchronized(lifecycle) {
            if (state == NativeProxyState.STOPPED) return
            state = NativeProxyState.STOPPED
            runCatching { listener?.close() }
            releaseConcurrentSockets(sockets, ::release)
            workers?.shutdownNow()
            shutdownHelpers()
            duplexWorkers?.shutdownNow()
            dialRace?.close()
            upstreamPool.close()
            timer?.shutdownNow()
            accept = acceptThread
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(options.stopTimeoutMillis.toLong())
        try {
            if (accept != Thread.currentThread()) accept?.join(options.stopTimeoutMillis.toLong())
            for (pool in listOfNotNull(workers, helpers, duplexWorkers, timer)) {
                val remaining = deadline - System.nanoTime()
                if (remaining > 0) pool.awaitTermination(remaining, TimeUnit.NANOSECONDS)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private val CONNECT_OK = "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII)
        private val SUPPORTED_TLS = setOf("TLSv1.2", "TLSv1.3")
        private val DISCARD = object : OutputStream() {
            override fun write(value: Int) = Unit
            override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit
        }
    }
}
