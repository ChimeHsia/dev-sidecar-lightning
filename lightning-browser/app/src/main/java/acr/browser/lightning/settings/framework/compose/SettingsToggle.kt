package acr.browser.lightning.settings.framework.compose

import acr.browser.lightning.settings.framework.SettingsToggleState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role

@Composable
fun SettingsToggle(
    state: SettingsToggleState,
    onToggle: (Boolean) -> Unit
) {
    var toggleState by remember(state.isChecked) { mutableStateOf(state.isChecked) }
    SettingsListItem(
        title = state.title,
        summary = state.summary,
        modifier = Modifier.toggleable(
            value = toggleState,
            enabled = state.enabled,
            role = Role.Switch,
            onValueChange = {
                toggleState = it
                onToggle(it)
            },
        ),
        enabled = state.enabled,
        leadingContent = state.icon?.let { { SettingsIcon(it, state.enabled) } },
        trailingContent = {
            Switch(
                enabled = state.enabled,
                checked = toggleState,
                onCheckedChange = null,
            )
        },
    )
}
