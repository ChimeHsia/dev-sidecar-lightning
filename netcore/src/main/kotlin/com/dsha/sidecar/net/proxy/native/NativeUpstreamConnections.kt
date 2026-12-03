package com.dsha.sidecar.net.proxy.native

import com.dsha.sidecar.net.proxy.http.Http1Reader
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class NativeUpstreamConnection(
    val route: NativeProxyRoute,
    val raw: Socket,
    val socket: Socket,
    limits: com.dsha.sidecar.net.proxy.http.Http1Limits,
) : Closeable {
    var onRead: () -> Unit = {}
    val reader = Http1Reader(object : FilterInputStream(socket.getInputStream()) {
        override fun read(): Int = super.read().also { if (it >= 0) onRead() }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
            super.read(bytes, offset, length).also { if (it > 0) onRead() }
    }, limits)

    override fun close() {
        runCatching { raw.close() }
        if (socket !== raw) runCatching { socket.close() }
    }
}

internal data class NativeUpstreamKey(
    val authority: NativeAuthority,
    val tls: NativeTlsPolicy?,
    val epoch: Any?,
    val destination: InetSocketAddress?,
    val secure: Boolean,
)

internal class NativeUpstreamPool(
    private val maximum: Int,
    private val idleMillis: Int,
    private val dispose: (NativeUpstreamConnection) -> Unit,
) : Closeable {
    private data class Idle(val key: NativeUpstreamKey, val connection: NativeUpstreamConnection, val since: Long)
    private val entries = mutableListOf<Idle>()
    private var closed = false

    @Synchronized fun take(key: NativeUpstreamKey): NativeUpstreamConnection? {
        expire()
        val index = entries.indexOfLast { it.key == key }
        if (index < 0) return null
        return entries.removeAt(index).connection
    }

    @Synchronized fun put(key: NativeUpstreamKey, connection: NativeUpstreamConnection) {
        expire()
        connection.onRead = {}
        if (closed || maximum == 0 || entries.count { it.key == key } >= 6) {
            dispose(connection)
            return
        }
        while (entries.size >= maximum) dispose(entries.removeAt(0).connection)
        entries.add(Idle(key, connection, System.nanoTime()))
    }

    @Synchronized fun expire() {
        val now = System.nanoTime()
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val idle = iterator.next()
            if (idle.connection.raw.isClosed ||
                now - idle.since >= TimeUnit.MILLISECONDS.toNanos(idleMillis.toLong())) {
                iterator.remove()
                dispose(idle.connection)
            }
        }
    }

    @Synchronized override fun close() {
        closed = true
        entries.forEach { dispose(it.connection) }
        entries.clear()
    }
}

internal class NativeDialRace(workers: Int, factory: ThreadFactory) : Closeable {
    private val executor = ThreadPoolExecutor(workers, workers, 0, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(workers * 6), factory)

    fun connect(
        routes: List<NativeProxyRoute>,
        timeoutMillis: Long,
        dial: (NativeProxyRoute, (Socket) -> Unit, () -> Boolean) -> NativeUpstreamConnection,
        discard: (NativeUpstreamConnection) -> Unit,
    ): NativeUpstreamConnection {
        var failure: Exception = IOException("No usable upstream candidate")
        for (batch in routes.chunked(6)) {
            val lock = Any()
            var finished = false
            val sockets = mutableSetOf<Socket>()
            val completed = mutableSetOf<NativeUpstreamConnection>()
            val tasks = mutableListOf<Future<NativeUpstreamConnection>>()
            val results = ExecutorCompletionService<NativeUpstreamConnection>(executor)
            var winner: NativeUpstreamConnection? = null
            val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            try {
                for (route in batch) tasks.add(results.submit(java.util.concurrent.Callable {
                    val connection = dial(route, { raw ->
                        synchronized(lock) {
                            if (finished) { raw.close(); throw IOException("Dial race cancelled") }
                            sockets.add(raw)
                        }
                    }, { synchronized(lock) { finished } })
                    synchronized(lock) {
                        if (finished) { discard(connection); throw IOException("Dial race cancelled") }
                        completed.add(connection)
                    }
                    connection
                }))
                var received = 0
                while (received < tasks.size && winner == null) {
                    val remaining = end - System.nanoTime()
                    val result = if (remaining > 0) results.poll(remaining, TimeUnit.NANOSECONDS) else null
                    if (result == null) throw SocketTimeoutException("Upstream dial race deadline")
                    received++
                    try {
                        winner = result.get()
                    } catch (error: java.util.concurrent.ExecutionException) {
                        failure = error.cause as? Exception ?: IOException("Upstream dial failed", error)
                    }
                }
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Upstream dial interrupted", error)
            } finally {
                synchronized(lock) {
                    finished = true
                    sockets.filter { it !== winner?.raw }.forEach { runCatching { it.close() } }
                    completed.filter { it !== winner }.forEach(discard)
                }
                tasks.forEach { it.cancel(true) }
            }
            if (winner != null) return winner
        }
        throw failure
    }

    override fun close() { executor.shutdownNow() }
}
