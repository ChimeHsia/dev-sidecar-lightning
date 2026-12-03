package acr.browser.lightning.browser.compose

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BottomSheetVisibilityTest {
    @Test
    fun `reopening during dismissal cancels stale removal`() = runTest {
        val requests = MutableStateFlow(true)
        val dismissal = CompletableDeferred<Unit>()
        var mounted = false
        var visible = false
        backgroundScope.launch {
            synchronizeBottomSheetVisibility(
                requests,
                setMounted = { mounted = it },
                show = { visible = true },
                hide = { dismissal.await(); visible = false },
            )
        }
        runCurrent()
        requests.value = false
        runCurrent()
        requests.value = true
        runCurrent()
        dismissal.complete(Unit)
        runCurrent()
        assertTrue(mounted)
        assertTrue(visible)

        requests.value = false
        runCurrent()
        assertFalse(mounted)
        assertFalse(visible)
        repeat(20) {
            requests.value = true
            runCurrent()
            assertTrue(mounted)
            requests.value = false
            runCurrent()
            assertFalse(mounted)
        }
    }

    @Test
    fun `closing during opening cancels stale show`() = runTest {
        val requests = MutableStateFlow(true)
        val opening = CompletableDeferred<Unit>()
        var mounted = false
        var visible = false
        backgroundScope.launch {
            synchronizeBottomSheetVisibility(
                requests,
                setMounted = { mounted = it },
                show = { opening.await(); visible = true },
                hide = { visible = false },
            )
        }
        runCurrent()
        assertTrue(mounted)
        requests.value = false
        runCurrent()
        opening.complete(Unit)
        runCurrent()
        assertFalse(mounted)
        assertFalse(visible)
    }
}
