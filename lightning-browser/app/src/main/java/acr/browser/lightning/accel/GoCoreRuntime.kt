package acr.browser.lightning.accel

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import ds.core.mobile.Mobile
import org.json.JSONObject
import java.io.Closeable
import java.io.File

/** Android lifecycle adapter; all proxy, DNS, TLS and rule execution belongs to upstream Go. */
internal class GoCoreRuntime(
    private val context: Context,
    private val kernel: GoKernel = UpstreamGoKernel
) : Closeable {
    private val directory = File(context.filesDir, "go-sidecar")
    private val configFile = File(directory, "remote_config.json5")
    @Volatile private var handle = 0L
    @Volatile private var closed = false

    val isRunning: Boolean get() = handle != 0L

    @Synchronized
    fun start(firstPort: Int, lastPort: Int): Int {
        check(!closed && handle == 0L)
        prepareFiles()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val servers = connectivity?.activeNetwork?.let { connectivity.getLinkProperties(it) }
            ?.dnsServers.orEmpty().mapNotNull { it.hostAddress }
        kernel.setSystemDns(servers.joinToString(","))
        var lastError = "No available proxy port"
        for (port in firstPort..lastPort) {
            val result = JSONObject(kernel.start(configFile.absolutePath,
                "127.0.0.1:$port", File(directory, "ca").absolutePath, ""))
            val startedHandle = result.optLong("handle")
            if (startedHandle > 0) {
                handle = startedHandle
                return port
            }
            lastError = result.optString("error", "Go kernel start failed")
            // Only bind conflicts justify trying another port; invalid config/CA must fail clearly.
            check(lastError.startsWith("listen:") && lastError.contains("address already in use")) {
                lastError
            }
        }
        error(lastError)
    }

    private fun prepareFiles() {
        check(directory.isDirectory || directory.mkdirs())
        val previous = listOf(File(context.filesDir, "native-sidecar"),
            File(context.filesDir, "nodejs-project/home/.dev-sidecar"))
        fun migrate(target: String, vararg names: String) {
            val destination = File(directory, target)
            if (destination.exists()) return
            val source = previous.firstNotNullOfOrNull { dir ->
                names.map { File(dir, it) }.firstOrNull { it.isFile }
            } ?: return
            require(source.length() <= 1_048_576) { "Configuration is too large: ${source.name}" }
            val text = source.readText()
            val error = kernel.validateConfig(text)
            require(error.isNullOrEmpty()) { "Cannot migrate ${source.name}: $error" }
            atomicWrite(destination, text.toByteArray(Charsets.UTF_8))
        }
        migrate("remote_config.json5", "remote_config.json5")
        migrate("remote_config_personal.json5", "remote_config_personal.json5")
        migrate("user_config.json5", "config.json", "config.json5")
        if (!configFile.exists()) {
            context.assets.open("native/default-config.json").use {
                atomicWrite(configFile, it.readBytes())
            }
        }
        val ca = File(directory, "ca")
        check(ca.isDirectory || ca.mkdirs())
        // Keep the CA identical to the browser's network_security_config trust anchor.
        for ((asset, name) in listOf("dsha_ca.crt" to "ca.crt", "dsha_ca.key.pem" to "ca.key")) {
            context.assets.open(asset).use { atomicWrite(File(ca, name), it.readBytes()) }
        }
    }

    fun refreshRemote() {
        Thread({
            try {
                val url = synchronized(this) {
                    if (closed || handle == 0L) return@Thread
                    JSONObject(kernel.summary(handle)).optString("configUrl")
                }
                // A bounded upstream download must not hold the lifecycle lock during shutdown.
                if (!closed && url.isNotBlank()) {
                    val result = JSONObject(kernel.updateConfig(url, configFile.absolutePath))
                    Log.i("dsha-accel", "Go rules refresh: ${result.optString("status")}")
                }
            } catch (failure: Exception) {
                Log.w("dsha-accel", "Go rules refresh failed; keeping local rules", failure)
            }
        }, "dsha-go-config").start()
    }

    @Synchronized
    override fun close() {
        closed = true
        val previous = handle
        handle = 0L
        if (previous != 0L) kernel.stop(previous)
    }

    private fun atomicWrite(destination: File, bytes: ByteArray) {
        val staged = File.createTempFile("go-core-", ".tmp", destination.parentFile)
        try {
            staged.outputStream().use { it.write(bytes); it.fd.sync() }
            java.nio.file.Files.move(staged.toPath(), destination.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            staged.delete()
        }
    }
}

internal interface GoKernel {
    fun setSystemDns(servers: String)
    fun start(config: String, listen: String, ca: String, log: String): String
    fun stop(handle: Long)
    fun validateConfig(text: String): String?
    fun summary(handle: Long): String
    fun updateConfig(url: String, destination: String): String
}

private object UpstreamGoKernel : GoKernel {
    override fun setSystemDns(servers: String) { Mobile.setSystemDNS(servers) }
    override fun start(config: String, listen: String, ca: String, log: String): String =
        Mobile.startKernel(config, listen, ca, log)
    override fun stop(handle: Long) { Mobile.stopKernel(handle) }
    override fun validateConfig(text: String): String? = Mobile.validateConfig(text)
    override fun summary(handle: Long): String = Mobile.kernelSummary(handle)
    override fun updateConfig(url: String, destination: String): String = Mobile.updateConfig(url, destination)
}
