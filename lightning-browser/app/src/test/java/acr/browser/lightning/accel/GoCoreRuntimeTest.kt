package acr.browser.lightning.accel

import acr.browser.lightning.SDK_VERSION
import acr.browser.lightning.TestApplication
import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = TestApplication::class, sdk = [SDK_VERSION])
class GoCoreRuntimeTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun context(): Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getFilesDir(): File = temporary.root
    }

    @Test fun bindConflictUsesNextPortAndStopsOnlyOwnedHandle() {
        val kernel = FakeKernel(mutableListOf(
            """{"handle":0,"error":"listen: bind: address already in use"}""",
            """{"handle":7,"error":""}"""))
        val runtime = GoCoreRuntime(context(), kernel)
        assertEquals(31182, runtime.start(31181, 31200))
        assertEquals(listOf("127.0.0.1:31181", "127.0.0.1:31182"), kernel.listeners)
        assertTrue(runtime.isRunning)
        runtime.close()
        runtime.close()
        assertFalse(runtime.isRunning)
        assertEquals(listOf(7L), kernel.stopped)
        assertThrows(IllegalStateException::class.java) { runtime.start(31181, 31200) }
    }

    @Test fun invalidConfigurationDoesNotRetryOtherPorts() {
        val kernel = FakeKernel(mutableListOf("""{"handle":0,"error":"config: invalid"}"""))
        val runtime = GoCoreRuntime(context(), kernel)
        assertThrows(IllegalStateException::class.java) { runtime.start(31181, 31200) }
        assertEquals(1, kernel.listeners.size)
        assertFalse(runtime.isRunning)
        runtime.close()
        assertTrue(kernel.stopped.isEmpty())
    }

    @Test fun migrationKeepsJsonPriorityAndNeverOverwritesGoUserChanges() {
        val old = File(temporary.root, "native-sidecar").apply { mkdirs() }
        File(old, "config.json").writeText("""{"server":{"port":31181}}""")
        File(old, "config.json5").writeText("""{"server":{"port":9}}""")
        val ctx = context()
        GoCoreRuntime(ctx, FakeKernel()).use { it.start(31181, 31200) }
        val migrated = File(temporary.root, "go-sidecar/user_config.json5")
        assertEquals(File(old, "config.json").readText(), migrated.readText())
        migrated.writeText("""{"server":{"port":31200}}""")
        GoCoreRuntime(ctx, FakeKernel()).use { it.start(31181, 31200) }
        assertEquals("""{"server":{"port":31200}}""", migrated.readText())
        assertTrue(File(old, "config.json").exists())
        assertArrayEquals(ctx.assets.open("dsha_ca.crt").use { it.readBytes() },
            File(temporary.root, "go-sidecar/ca/ca.crt").readBytes())
    }

    private class FakeKernel(
        val results: MutableList<String> = mutableListOf("""{"handle":7,"error":""}""")
    ) : GoKernel {
        val listeners = mutableListOf<String>()
        val stopped = mutableListOf<Long>()
        override fun setSystemDns(servers: String) = Unit
        override fun start(config: String, listen: String, ca: String, log: String): String {
            listeners += listen
            return results.removeAt(0)
        }
        override fun stop(handle: Long) { stopped += handle }
        override fun validateConfig(text: String): String = ""
        override fun summary(handle: Long): String = "{}"
        override fun updateConfig(url: String, destination: String): String = "{}"
    }
}
