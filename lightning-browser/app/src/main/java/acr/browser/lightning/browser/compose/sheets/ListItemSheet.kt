package acr.browser.lightning.browser.compose.sheets

import acr.browser.lightning.BrowserUiEvent
import acr.browser.lightning.browser.BrowserPresenter
import acr.browser.lightning.compose.BrowserListGroup
import acr.browser.lightning.compose.browserListItemColors
import acr.browser.lightning.compose.browserListItemShapes
import acr.browser.lightning.dialog.DialogItem
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ListItemSheet(
    title: String,
    items: List<DialogItem>,
    presenter: BrowserPresenter,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        onDismissRequest = { presenter.onEvent(BrowserUiEvent.DialogDismissed) }
    ) {
        SheetTitle(title)
        val visibleItems = items.filter { it.isConditionMet }
        BrowserListGroup(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                .verticalScroll(rememberScrollState()),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            visibleItems.forEach { item ->
                val contentColor = if (item.isDestructive) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
                SegmentedListItem(
                    onClick = { item.onClick() },
                    shapes = browserListItemShapes(),
                    colors = browserListItemColors(contentColor = contentColor),
                    leadingContent = item.icon?.let { icon ->
                        { Icon(painter = painterResource(icon), contentDescription = null) }
                    },
                ) {
                    Text(text = stringResource(item.title))
                }
            }
        }
    }
}

@Composable
internal fun SheetTitle(title: String, modifier: Modifier = Modifier) {
    Text(
        modifier = modifier.padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
        text = title,
        style = MaterialTheme.typography.titleLarge,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
    )
}
