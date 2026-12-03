package acr.browser.lightning.settings.framework.compose

import acr.browser.lightning.settings.framework.SettingsClickableState
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
fun SettingsClickable(
    state: SettingsClickableState,
    onClick: () -> Unit
) {
    SettingsListItem(
        title = state.title,
        summary = state.summary,
        modifier = Modifier.clickable(enabled = state.enabled, onClick = onClick),
        enabled = state.enabled,
        leadingContent = state.icon?.let { { SettingsIcon(it, state.enabled) } },
    )
}
