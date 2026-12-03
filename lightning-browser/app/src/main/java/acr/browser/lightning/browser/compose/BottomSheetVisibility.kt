package acr.browser.lightning.browser.compose

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest

/** Cancel the previous transition before changing whether the sheet is composed. */
internal suspend fun synchronizeBottomSheetVisibility(
    requests: Flow<Boolean>,
    setMounted: (Boolean) -> Unit,
    show: suspend () -> Unit,
    hide: suspend () -> Unit,
) {
    requests.collectLatest { open ->
        if (open) {
            setMounted(true)
            show()
        } else {
            hide()
            setMounted(false)
        }
    }
}
