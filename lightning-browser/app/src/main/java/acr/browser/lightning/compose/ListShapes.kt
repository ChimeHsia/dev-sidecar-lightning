package acr.browser.lightning.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.MenuItemShapes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.dp

private val ItemPressedShape = RoundedCornerShape(12.dp)

/** Items sit flush inside [BrowserListGroup]; only the pressed item morphs to a rounded highlight. */
@Composable
fun browserListItemShapes(): ListItemShapes = ListItemDefaults.shapes(
    shape = RectangleShape,
    selectedShape = RectangleShape,
    pressedShape = ItemPressedShape,
    focusedShape = RectangleShape,
    hoveredShape = RectangleShape,
    draggedShape = ItemPressedShape,
)

/** Checked/selected rows keep the plain look; the trailing control alone shows state. */
@Composable
fun browserListItemColors(
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
): ListItemColors = ListItemDefaults.segmentedColors(
    containerColor = Color.Transparent,
    disabledContainerColor = Color.Transparent,
    selectedContainerColor = Color.Transparent,
    contentColor = contentColor,
    leadingContentColor = contentColor,
    selectedContentColor = contentColor,
    selectedLeadingContentColor = contentColor,
    selectedSupportingContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    selectedTrailingContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
fun browserMenuItemShapes(): MenuItemShapes = MenuDefaults.itemShapes(
    shape = ItemPressedShape,
    selectedShape = ItemPressedShape,
)

@Composable
fun BrowserListGroup(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .clip(MaterialTheme.shapes.medium)
            .background(containerColor)
            .padding(vertical = 4.dp),
        content = content
    )
}
