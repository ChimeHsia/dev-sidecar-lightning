package acr.browser.lightning.download

import acr.browser.lightning.R
import acr.browser.lightning.accel.DshaAccel
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class DownloadSnapshot(val tasks: List<String> = emptyList(), val message: String = "", val running: Boolean = false)

/** One main-process foreground owner for the unmodified upstream executable. */
class FastDownloadService : Service() {
    private val dispatcher = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var engine: Aria2Engine? = null
    private var monitor: Job? = null
    private val home by lazy { File(filesDir, "aria2").apply { mkdirs() } }
    private val history = linkedMapOf<String, String>()
    private val pendingCommands = java.util.concurrent.atomic.AtomicInteger()
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "高速下载", NotificationManager.IMPORTANCE_LOW))
        ServiceCompat.startForeground(this, NOTIFICATION, notification("正在准备下载引擎"),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        wakeLock = getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "$packageName:downloads").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        runCatching {
            val cached = JSONArray(File(home, "history.json").readText())
            for (i in 0 until cached.length()) {
                val item = cached.getJSONObject(i)
                history[item.getString("gid")] = item.toString()
            }
        }
        state.value = DownloadSnapshot(history.values.toList(), "正在连接下载引擎", true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        pendingCommands.incrementAndGet()
        scope.launch {
            try {
                state.value = state.value.copy(message = "")
                if (intent?.action == STOP) {
                    engine?.rpc("forcePauseAll")
                    engine?.rpc("saveSession")
                    stopSelf()
                    return@launch
                }
                val incoming = if (intent?.action == ADD)
                    DownloadRequest.parse(requireNotNull(intent.getStringExtra("request"))) else null
                if (incoming?.cookie?.isNotBlank() == true) {
                    monitor?.cancel()
                    engine?.close()
                    engine = null
                    Aria2Engine.installCookies(this@FastDownloadService, incoming)
                }
                val core = ensureEngine()
                when (intent?.action) {
                    IMPORT -> {
                        val name = requireNotNull(intent.getStringExtra("metadata"))
                        require(name.matches(Regex("[a-f0-9-]+\\.(torrent|meta4)")))
                        val file = File(home, "imports/$name")
                        require(file.length() in 1..(2 * 1024 * 1024))
                        val directory = File(core.downloads, name.substringBeforeLast('.')).apply { mkdirs() }
                        val options = JSONObject().put("dir", directory.absolutePath)
                        val encoded = android.util.Base64.encodeToString(file.readBytes(), android.util.Base64.NO_WRAP)
                        val torrent = name.endsWith(".torrent")
                        val args = JSONArray().put(encoded)
                        if (torrent) args.put(JSONArray())
                        args.put(options)
                        val result = core.rpc(if (torrent) "addTorrent" else "addMetalink", args)
                        val gids = if (result is JSONArray) (0 until result.length()).map { result.getString(it) }
                            else listOf(result.toString())
                        gids.forEach { File(home, "$it.metadata").writeText(name) }
                        core.rpc("saveSession")
                    }
                    ADD -> {
                        val request = requireNotNull(incoming)
                        val gid = core.add(request)
                        File(home, "$gid.request.json").writeText(request.copy(cookie = "").json())
                    }
                    CONTROL -> {
                        val gid = requireNotNull(intent.getStringExtra("gid"))
                        val action = requireNotNull(intent.getStringExtra("operation"))
                        require(gid.matches(Regex("[0-9a-f]{16}")))
                        if (action == "retry") {
                            val saved = File(home, "$gid.request.json")
                            val metadata = File(home, "$gid.metadata")
                            if (metadata.isFile) {
                                runCatching { core.rpc("removeDownloadResult", JSONArray().put(gid)) }
                                importMetadata(this@FastDownloadService, metadata.readText())
                                history.remove(gid)
                                return@launch
                            }
                            check(saved.isFile) { "请重新导入同一 torrent/Metalink 文件，保留的数据会重新校验" }
                            val request = DownloadRequest.parse(saved.readText())
                            runCatching { core.rpc("removeDownloadResult", JSONArray().put(gid)) }
                            val next = core.add(request)
                            File(home, "$next.request.json").writeText(request.json())
                            history.remove(gid)
                            saved.delete()
                        } else core.action(gid, action)
                    }
                }
                publish(core)
            } catch (failure: Exception) {
                state.value = state.value.copy(message = failure.message ?: "下载操作失败")
                if (engine == null) stopSelf()
            } finally {
                pendingCommands.decrementAndGet()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun ensureEngine(): Aria2Engine {
        engine?.let { return it }
        DshaAccel.start(this)
        DshaAccel.awaitReady()
        check(DshaAccel.nativeOwnerPort() > 0) { "本地代理未就绪" }
        val core = Aria2Engine(this)
        try { core.start() } catch (failure: Exception) { core.close(); throw failure }
        engine = core
        // Sessions can survive a process restart; the proxy's actual port may have changed.
        core.rpc("changeGlobalOption", JSONArray().put(JSONObject().put("all-proxy", "http://127.0.0.1:${DshaAccel.nativeOwnerPort()}")))
        monitor = scope.launch {
            var idle = 0
            while (isActive) {
                delay(1500)
                try {
                    val busy = publish(core)
                    idle = if (busy || pendingCommands.get() > 0) 0 else idle + 1
                    if (idle >= 20) { stopSelf(); break }
                } catch (failure: Exception) {
                    state.value = state.value.copy(message = failure.message ?: "下载引擎已停止")
                    stopSelf()
                    break
                }
            }
        }
        return core
    }

    private fun publish(core: Aria2Engine): Boolean {
        val current = core.tasks()
        current.forEach {
            history[it.getString("gid")] = it.toString()
            // Retain recipes so completed files can be checked again without losing their directory.
        }
        while (history.size > 200) history.remove(history.keys.first())
        val active = current.filter { it.optString("status") in setOf("active", "waiting") }
        val speed = active.sumOf { it.optString("downloadSpeed").toLongOrNull() ?: 0 }
        state.value = DownloadSnapshot(history.values.toList(), state.value.message, true)
        val target = File(home, "history.json")
        val staged = File(home, "history.tmp")
        staged.writeText(JSONArray(history.values.map(::JSONObject)).toString())
        java.nio.file.Files.move(staged.toPath(), target.toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION,
            notification("${active.size} 个任务 · ${android.text.format.Formatter.formatShortFileSize(this, speed)}/s"))
        return active.isNotEmpty()
    }

    private fun notification(text: String) = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_download).setContentTitle("高速下载").setContentText(text)
        .setOnlyAlertOnce(true).setOngoing(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, FastDownloadsActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        .addAction(0, "暂停全部", PendingIntent.getService(this, 1,
            Intent(this, FastDownloadService::class.java).setAction(STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build()

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        monitor?.cancel()
        scope.launch {
            runCatching { engine?.close() }
            engine = null
            state.value = state.value.copy(running = false)
            scope.cancel()
            dispatcher.close()
        }
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }

    companion object {
        private const val CHANNEL = "fast-downloads"
        private const val NOTIFICATION = 31182
        private const val ADD = "fast-download.ADD"
        private const val IMPORT = "fast-download.IMPORT"
        private const val CONTROL = "fast-download.CONTROL"
        private const val STOP = "fast-download.STOP"
        private val state = MutableStateFlow(DownloadSnapshot())
        internal val snapshots = state.asStateFlow()

        internal fun start(context: Context) = ContextCompat.startForegroundService(context,
            Intent(context, FastDownloadService::class.java))
        internal fun importMetadata(context: Context, name: String) = ContextCompat.startForegroundService(context,
            Intent(context, FastDownloadService::class.java).setAction(IMPORT).putExtra("metadata", name))
        internal fun enqueue(context: Context, request: DownloadRequest) = ContextCompat.startForegroundService(context,
            Intent(context, FastDownloadService::class.java).setAction(ADD).putExtra("request", request.validate().json()))
        internal fun control(context: Context, gid: String, operation: String) = ContextCompat.startForegroundService(context,
            Intent(context, FastDownloadService::class.java).setAction(CONTROL).putExtra("gid", gid).putExtra("operation", operation))
    }
}
