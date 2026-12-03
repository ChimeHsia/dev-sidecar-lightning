package acr.browser.lightning.browser.compose

import acr.browser.lightning.BrowserUiEvent
import acr.browser.lightning.R
import acr.browser.lightning.browser.BrowserComposeState
import acr.browser.lightning.browser.BrowserPresenter
import acr.browser.lightning.browser.menu.MenuSelection
import acr.browser.lightning.compose.browserMenuItemShapes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties

private class OverflowEntry(
    @param:StringRes val label: Int,
    @param:DrawableRes val icon: Int?,
    val selection: MenuSelection,
    val enabled: Boolean = true,
)

private fun overflowGroups(state: BrowserComposeState): List<List<OverflowEntry>> {
    val fullMenu = state.enableFullMenu
    val incognito = state.isIncognito
    return listOf(
        listOfNotNull(
            OverflowEntry(R.string.action_new_tab, R.drawable.ic_add, MenuSelection.NEW_TAB),
            OverflowEntry(
                R.string.action_duplicate_tab,
                R.drawable.ic_tab,
                MenuSelection.DUPLICATE_TAB,
                enabled = state.tabs.isNotEmpty()
            ),
            OverflowEntry(
                R.string.action_incognito,
                R.drawable.incognito_mode,
                MenuSelection.NEW_INCOGNITO_TAB
            ).takeUnless { incognito },
        ),
        listOfNotNull(
            OverflowEntry(R.string.action_share, R.drawable.ic_share, MenuSelection.SHARE)
                .takeIf { fullMenu },
            OverflowEntry(R.string.action_copy, R.drawable.ic_content_copy, MenuSelection.COPY_LINK)
                .takeIf { fullMenu },
            OverflowEntry(R.string.action_find, R.drawable.ic_find_in_page, MenuSelection.FIND),
            OverflowEntry(
                R.string.action_add_to_homescreen,
                R.drawable.ic_add_to_home_screen,
                MenuSelection.ADD_TO_HOME
            ).takeIf { fullMenu && !incognito },
        ),
        listOfNotNull(
            OverflowEntry(R.string.action_bookmarks, R.drawable.ic_bookmarks, MenuSelection.BOOKMARKS),
            OverflowEntry(
                R.string.action_add_bookmark,
                R.drawable.ic_bookmark_add,
                MenuSelection.ADD_BOOKMARK
            ).takeIf { fullMenu && !incognito },
            OverflowEntry(R.string.action_history, R.drawable.ic_history, MenuSelection.HISTORY)
                .takeUnless { incognito },
            OverflowEntry(R.string.action_downloads, R.drawable.ic_download, MenuSelection.DOWNLOADS)
                .takeUnless { incognito },
        ),
        listOfNotNull(
            OverflowEntry(R.string.settings, R.drawable.ic_settings, MenuSelection.SETTINGS),
            OverflowEntry(
                R.string.action_exit_incognito,
                R.drawable.ic_logout,
                MenuSelection.EXIT_INCOGNITO
            ).takeIf { incognito },
        ),
    ).filter { it.isNotEmpty() }
}

@Composable
fun BrowserOverflowMenu(presenter: BrowserPresenter, browserViewState: BrowserComposeState) {
    Box {
        var expanded by remember { mutableStateOf(false) }
        IconButton(
            onClick = { expanded = !expanded },
            shapes = IconButtonDefaults.shapes(),
        ) {
            Icon(
                painter = painterResource(R.drawable.more),
                contentDescription = "more"
            )
        }
        DropdownMenu(
            modifier = Modifier.width(240.dp).preferredFrameRate(FrameRateCategory.High),
            expanded = expanded,
            onDismissRequest = { expanded = false },
            shape = MaterialTheme.shapes.medium,
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            properties = PopupProperties(focusable = true, clippingEnabled = false),
        ) {
            val groups = remember(
                browserViewState.enableFullMenu,
                browserViewState.isIncognito,
                browserViewState.tabs.isNotEmpty(),
            ) { overflowGroups(browserViewState) }
            val itemShape = browserMenuItemShapes().shape
            groups.forEachIndexed { groupIndex, group ->
                if (groupIndex > 0) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )
                }
                group.forEach { entry ->
                    DropdownMenuItem(
                        modifier = Modifier.padding(horizontal = 4.dp).clip(itemShape),
                        text = {
                            Text(
                                text = stringResource(entry.label),
                                style = MaterialTheme.typography.bodyLarge
                            )
                        },
                        enabled = entry.enabled,
                        leadingIcon = entry.icon?.let {
                            { Icon(painterResource(it), contentDescription = null) }
                        },
                        onClick = {
                            expanded = false
                            presenter.onEvent(BrowserUiEvent.MenuClick(entry.selection))
                        }
                    )
                }
            }
        }
    }
}
