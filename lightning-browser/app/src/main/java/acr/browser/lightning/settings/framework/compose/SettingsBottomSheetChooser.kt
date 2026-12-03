package acr.browser.lightning.settings.framework.compose

import acr.browser.lightning.settings.framework.SettingsBottomSheetChooserState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsBottomSheetChooser(
    innerPadding: PaddingValues,
    state: SettingsBottomSheetChooserState,
    onDismiss: () -> Unit,
    onSelected: (Int) -> Unit
) {
    val sheetState = rememberModalBottomSheetState()
    var selectedState by remember { mutableIntStateOf(state.selected) }
    var submitting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    ModalBottomSheet(
        onDismissRequest = { if (!submitting) onDismiss() },
        sheetGesturesEnabled = !submitting,
        modifier = Modifier.padding(innerPadding),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        sheetState = sheetState
    ) {
        Text(
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
            text = state.title,
            style = MaterialTheme.typography.titleLarge
        )
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                .clip(MaterialTheme.shapes.medium)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentPadding = PaddingValues(vertical = 4.dp),
        ) {
            itemsIndexed(state.values) { index, value ->
                val select = {
                    submitting = true
                    selectedState = index
                    scope.launch {
                        sheetState.hide()
                        onSelected(index)
                    }
                    Unit
                }
                SettingsListItem(
                    title = value.text,
                    modifier = Modifier.selectable(
                        selected = index == selectedState,
                        enabled = !submitting,
                        role = Role.RadioButton,
                        onClick = select,
                    ),
                    leadingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = index == selectedState, onClick = null)
                            value.icon?.let {
                                Icon(
                                    modifier = Modifier.padding(start = 16.dp),
                                    painter = BitmapPainter(image = it.asImageBitmap()),
                                    contentDescription = null,
                                    tint = Color.Unspecified
                                )
                            }
                        }
                    },
                )
            }
        }
    }
}
