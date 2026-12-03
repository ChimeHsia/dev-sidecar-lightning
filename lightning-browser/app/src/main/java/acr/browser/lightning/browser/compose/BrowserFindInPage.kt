package acr.browser.lightning.browser.compose

import acr.browser.lightning.BrowserUiEvent
import acr.browser.lightning.R
import acr.browser.lightning.browser.BrowserComposeState
import acr.browser.lightning.browser.BrowserPresenter
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
fun BrowserFindInPage(
    browserViewState: BrowserComposeState,
    presenter: BrowserPresenter,
) {
    val findInPage = browserViewState.findInPage ?: return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(BrowserToolbarRowHeight)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(
            shapes = IconButtonDefaults.shapes(),
            onClick = { presenter.onEvent(BrowserUiEvent.FindInPageDismissed) }
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_close),
                contentDescription = null
            )
        }
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            verticalAlignment = Alignment.CenterVertically
        ) {
            var text by remember { mutableStateOf(findInPage) }
            BasicTextField(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 18.dp, end = 8.dp),
                value = text,
                onValueChange = {
                    text = it
                    presenter.onEvent(BrowserUiEvent.FindInPage(it))
                },
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface
                ),
                singleLine = true,
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                decorationBox = { innerTextField ->
                    Box {
                        if (text.isEmpty()) {
                            Text(
                                text = stringResource(R.string.action_find),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        innerTextField()
                    }
                }
            )
            VerticalDivider(
                modifier = Modifier.height(20.dp),
                color = MaterialTheme.colorScheme.outlineVariant
            )
            FindStepButton(R.drawable.ic_action_collapse) {
                presenter.onEvent(BrowserUiEvent.FindInPagePrevious)
            }
            FindStepButton(R.drawable.ic_action_expand) {
                presenter.onEvent(BrowserUiEvent.FindInPageNext)
            }
        }
    }
}

@Composable
private fun FindStepButton(@DrawableRes icon: Int, onClick: () -> Unit) {
    IconButton(
        modifier = Modifier
            .width(40.dp)
            .fillMaxHeight(),
        shapes = IconButtonDefaults.shapes(),
        onClick = onClick
    ) {
        Icon(
            modifier = Modifier.size(20.dp),
            painter = painterResource(icon),
            contentDescription = null
        )
    }
}
