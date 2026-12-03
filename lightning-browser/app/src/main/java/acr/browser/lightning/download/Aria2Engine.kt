package acr.browser.lightning.download

import acr.browser.lightning.accel.DshaAccel
import android.content.Context
import android.os.Environment
import android.system.Os
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class Aria2Engine(private val context: Context) : Closeable {
    private val home = File(context.filesDir, "aria2").apply { mkdirs() }
    val downloads = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "fast-downloads")
        .apply { mkdirs() }
    private val session = File(home, "session.txt").apply { if (!exists()) createNewFile() }
    private val secret = UUID.randomUUID().toString()
    private val port = ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }
    private var process: Process? = null
    private val client = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
        .connectTimeout(2, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS).build()

    fun start() {
        val binary = File(context.applicationInfo.nativeLibraryDir, "libaria2c.so")
        check(binary.canExecute()) { "此设备缺少可运行的 arm64 下载引擎" }
        val provider = File(context.applicationInfo.nativeLibraryDir, "libcrypto_legacy.so")
        check(provider.isFile) { "下载引擎缺少 OpenSSL legacy 模块，请重新安装完整 APK" }
        val modules = File(home, "openssl-modules").apply { mkdirs() }
        val legacy = File(modules, "legacy.so")
        if (runCatching { Os.readlink(legacy.absolutePath) }.getOrNull() != provider.absolutePath) {
            legacy.delete()
            Os.symlink(provider.absolutePath, legacy.absolutePath)
        }
        val ca = File(home, "ca.pem")
        writeCaBundle(ca)
        val config = File(home, "aria2.conf")
        val cookies = File(home, "cookies.txt")
        if (!cookies.exists()) cookies.writeText("# Netscape HTTP Cookie File\n")
        val proxyPort = DshaAccel.nativeOwnerPort()
        check(proxyPort > 0) { "本地代理尚未就绪" }
        // Override saved per-task ports before aria2 starts any resumed network work.
        session.writeText(session.readText().lineSequence().filterNot {
            it.trimStart().startsWith("all-proxy=") || it.trimStart().startsWith("load-cookies=")
        }.joinToString("\n", postfix = "\n"))
        config.writeText(listOf(
            "enable-rpc=true", "rpc-listen-all=false", "rpc-listen-port=$port", "rpc-secret=$secret",
            "rpc-allow-origin-all=false", "rpc-max-request-size=4M", "dir=${downloads.absolutePath}",
            "input-file=${session.absolutePath}", "save-session=${session.absolutePath}",
            "save-session-interval=5", "force-save=true", "auto-save-interval=5",
            "continue=true", "check-integrity=true", "always-resume=true", "allow-overwrite=false",
            "auto-file-renaming=true", "max-concurrent-downloads=3", "split=8", "max-connection-per-server=8",
            "min-split-size=1M", "file-allocation=none", "disk-cache=8M", "max-overall-download-limit=0",
            "connect-timeout=15", "timeout=30", "max-tries=8", "retry-wait=3",
            "check-certificate=true", "ca-certificate=${ca.absolutePath}",
            "all-proxy=http://127.0.0.1:$proxyPort", "load-cookies=${cookies.absolutePath}",
            "enable-dht=true", "enable-dht6=true", "enable-peer-exchange=true", "bt-enable-lpd=false",
            "bt-max-peers=40", "seed-time=0", "seed-ratio=0", "bt-save-metadata=true",
            "bt-remove-unselected-file=false", "follow-torrent=true", "follow-metalink=true",
            "metalink-enable-unique-protocol=false", "max-download-result=200", "keep-unfinished-download-result=true",
            "dht-file-path=${File(home, "dht.dat").absolutePath}",
            "dht-file-path6=${File(home, "dht6.dat").absolutePath}",
            "console-log-level=warn", "summary-interval=0", "enable-color=false"
        ).joinToString("\n", postfix = "\n"))
        val builder = ProcessBuilder(binary.absolutePath, "--conf-path=${config.absolutePath}")
            .directory(home).redirectErrorStream(true).redirectOutput(File(home, "engine.log"))
        builder.environment()["OPENSSL_MODULES"] = modules.absolutePath
        process = builder.start()
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < until) {
            check(process?.isAlive == true) { "aria2 启动失败，请查看下载引擎日志" }
            if (runCatching { rpc("getVersion") }.isSuccess) return
            Thread.sleep(100)
        }
        close()
        error("下载引擎启动超时")
    }

    fun add(request: DownloadRequest): String {
        request.validate()
        val dir = File(downloads, request.id).apply { check(isDirectory || mkdirs()) }
        val options = JSONObject().put("dir", dir.absolutePath).put("split", request.connections.toString())
            .put("max-connection-per-server", request.connections.toString())
        if (request.name.isNotBlank()) options.put("out", request.name)
        if (request.checksum.isNotBlank()) options.put("checksum", request.checksum)
        if (request.userAgent.isNotBlank()) options.put("user-agent", request.userAgent)
        val proxyPort = DshaAccel.nativeOwnerPort()
        check(proxyPort > 0) { "本地代理尚未就绪，请稍后重试" }
        options.put("all-proxy", "http://127.0.0.1:$proxyPort")
        val gid = rpc("addUri", JSONArray().put(JSONArray(request.sources)).put(options)) as String
        rpc("saveSession")
        return gid
    }

    fun tasks(): List<JSONObject> = buildList {
        listOf("tellActive" to JSONArray(), "tellWaiting" to JSONArray().put(0).put(200),
            "tellStopped" to JSONArray().put(0).put(200)).forEach { (method, params) ->
            val result = rpc(method, params) as JSONArray
            for (i in 0 until result.length()) add(result.getJSONObject(i))
        }
    }

    fun action(gid: String, action: String) {
        require(gid.matches(Regex("[0-9a-f]{16}")))
        require(action in setOf("pause", "unpause", "remove"))
        rpc(action, JSONArray().put(gid))
        rpc("saveSession")
    }

    fun rpc(method: String, params: JSONArray = JSONArray()): Any {
        val authenticated = JSONArray().put("token:$secret")
        for (i in 0 until params.length()) authenticated.put(params.get(i))
        val body = JSONObject().put("jsonrpc", "2.0").put("id", UUID.randomUUID().toString())
            .put("method", "aria2.$method").put("params", authenticated).toString()
        return client.newCall(Request.Builder().url("http://127.0.0.1:$port/jsonrpc")
            .post(body.toRequestBody("application/json".toMediaType())).build()).execute().use { response ->
            check(response.isSuccessful) { "下载引擎通信失败 (${response.code})" }
            val json = JSONObject(response.body!!.string())
            check(!json.has("error")) { json.optJSONObject("error")?.optString("message") ?: "下载引擎错误" }
            json.get("result")
        }
    }

    override fun close() {
        if (process != null) runCatching { rpc("saveSession"); rpc("shutdown") }
        process?.let { if (!it.waitFor(2, TimeUnit.SECONDS)) it.destroy() }
        process = null
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }

    companion object {
        /** aria2 loads cookie jars at process startup, not through per-task RPC options. */
        fun installCookies(context: Context, request: DownloadRequest) {
            request.validate()
            if (request.cookie.isBlank()) return
            val home = File(context.filesDir, "aria2").apply { mkdirs() }
            val jar = File(home, "cookies.txt")
            val uri = URI(request.sources.single())
            val previous = if (jar.exists()) jar.readLines().filter { it.substringBefore('\t') != uri.host } else emptyList()
            val additions = request.cookie.split(';').mapNotNull { raw ->
                val pair = raw.trim().split('=', limit = 2)
                if (pair.size != 2 || pair[0].isBlank()) null
                else listOf(uri.host, "FALSE", "/", if (uri.scheme == "https") "TRUE" else "FALSE", "0", pair[0], pair[1]).joinToString("\t")
            }
            jar.writeText((previous + additions).joinToString("\n", postfix = "\n"))
        }
    }

    private fun writeCaBundle(destination: File) {
        val store = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        destination.bufferedWriter().use { writer ->
            val aliases = store.aliases()
            while (aliases.hasMoreElements()) {
                val cert = store.getCertificate(aliases.nextElement()) ?: continue
                writer.write("-----BEGIN CERTIFICATE-----\n")
                writer.write(android.util.Base64.encodeToString(cert.encoded, android.util.Base64.NO_WRAP).chunked(64).joinToString("\n"))
                writer.write("\n-----END CERTIFICATE-----\n")
            }
            context.assets.open("dsha_ca.crt").bufferedReader().use { writer.write(it.readText()) }
        }
    }
}
