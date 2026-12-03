package acr.browser.lightning.browser.compose

import acr.browser.lightning.BrowserUiEvent
import acr.browser.lightning.R
import acr.browser.lightning.browser.BrowserComposeState
import acr.browser.lightning.browser.BrowserPresenter
import acr.browser.lightning.browser.tab.TabModel
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
fun TabFavicon(icon: TabModel.Favicon, modifier: Modifier = Modifier) {
    when (icon) {
        TabModel.Favicon.Frozen -> Icon(
            modifier = modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            painter = painterResource(R.drawable.ic_ac_unit),
            contentDescription = null
        )

        is TabModel.Favicon.Icon -> Image(
            modifier = modifier
                .size(20.dp)
                .clip(MaterialTheme.shapes.extraSmall),
            bitmap = icon.bitmap,
            contentDescription = null
        )

        TabModel.Favicon.None -> Icon(
            modifier = modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            painter = painterResource(R.drawable.ic_language),
            contentDescription = null
        )
    }
}

@Composable
fun TabCloseButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(modifier = modifier, onClick = onClick, shapes = IconButtonDefaults.shapes()) {
        Icon(
            modifier = Modifier.size(18.dp),
            painter = painterResource(R.drawable.ic_close),
            contentDescription = stringResource(R.string.close_tab)
        )
    }
}

@Composable
fun TabSheetToolbar(
    browserViewState: BrowserComposeState,
    presenter: BrowserPresenter,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .fillMaxWidth()
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        ToolbarIconButton(
            icon = R.drawable.ic_arrow_back,
            description = R.string.action_back,
            enabled = browserViewState.isBackEnabled,
            onClick = { presenter.onEvent(BrowserUiEvent.BackClick) }
        )
        ToolbarIconButton(
            icon = R.drawable.ic_arrow_forward,
            description = R.string.action_forward,
            enabled = browserViewState.isForwardEnabled,
            onClick = { presenter.onEvent(BrowserUiEvent.ForwardClick) }
        )
        ToolbarIconButton(
            icon = R.drawable.ic_home,
            description = R.string.home,
            onClick = { presenter.onEvent(BrowserUiEvent.HomeClick) }
        )
        ToolbarIconButton(
            icon = R.drawable.ic_build,
            description = R.string.dialog_tools_title,
            onClick = { presenter.onEvent(BrowserUiEvent.ToolsClick) }
        )
        IconButton(
            enabled = browserViewState.isBookmarkEnabled,
            shapes = IconButtonDefaults.shapes(),
            onClick = { presenter.onEvent(BrowserUiEvent.StarClick) }
        ) {
            BookmarkIcon(browserViewState.isBookmarked)
        }
        FilledTonalIconButton(
            shapes = IconButtonDefaults.shapes(),
            onClick = { presenter.onEvent(BrowserUiEvent.NewTabClick) }
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_add),
                contentDescription = stringResource(R.string.action_new_tab)
            )
        }
    }
}

@Composable
private fun ToolbarIconButton(
    @DrawableRes icon: Int,
    @StringRes description: Int,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    IconButton(enabled = enabled, shapes = IconButtonDefaults.shapes(), onClick = onClick) {
        Icon(
            painter = painterResource(icon),
            contentDescription = stringResource(description)
        )
    }
}
