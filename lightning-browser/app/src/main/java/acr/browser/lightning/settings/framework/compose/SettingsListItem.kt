package acr.browser.lightning.settings.framework.compose

import androidx.annotation.DrawableRes
import acr.browser.lightning.R
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun SettingsIcon(@DrawableRes icon: Int, enabled: Boolean = true) {
    Icon(
        modifier = Modifier.size(24.dp),
        painter = painterResource(icon),
        tint = if (enabled) MaterialTheme.colorScheme.primary else LocalContentColor.current,
        contentDescription = null
    )
}

@Composable
fun SettingsUpButton(onUp: () -> Unit) {
    IconButton(onClick = onUp, shapes = IconButtonDefaults.shapes()) {
        Icon(
            painter = painterResource(R.drawable.ic_arrow_back),
            contentDescription = stringResource(R.string.action_back)
        )
    }
}

private val SettingsItemShape = RoundedCornerShape(12.dp)

@Composable
internal fun SettingsListItem(
    title: String,
    modifier: Modifier = Modifier,
    summary: String? = null,
    enabled: Boolean = true,
    leadingContent: @Composable (() -> Unit)? = null,
    trailingContent: @Composable (RowScope.() -> Unit)? = null,
) {
    val contentColor = MaterialTheme.colorScheme.onSurface
        .let { if (enabled) it else it.copy(alpha = 0.38f) }
    CompositionLocalProvider(LocalContentColor provides contentColor) {
        Row(
            modifier = Modifier
                .clip(SettingsItemShape)
                .then(modifier)
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            leadingContent?.let {
                it()
                Spacer(Modifier.width(16.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                summary?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else contentColor,
                    )
                }
            }
            trailingContent?.let {
                Spacer(Modifier.width(16.dp))
                it()
            }
        }
    }
}
