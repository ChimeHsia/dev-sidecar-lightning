package acr.browser.lightning.browser.compose

import acr.browser.lightning.browser.BrowserComposeState
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
fun TabCountButton(browserViewState: BrowserComposeState, onClick: () -> Unit) {
    IconButton(onClick = onClick, shapes = IconButtonDefaults.shapes()) {
        val color = MaterialTheme.colorScheme.onSurface
        Box(
            modifier = Modifier
                .size(24.dp)
                .border(2.dp, color, MaterialTheme.shapes.extraSmall),
            contentAlignment = Alignment.Center
        ) {
            val motion = MaterialTheme.motionScheme
            AnimatedContent(
                targetState = browserViewState.tabCountText,
                transitionSpec = {
                    (scaleIn(motion.fastSpatialSpec()) + fadeIn(motion.fastEffectsSpec()))
                        .togetherWith(scaleOut(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()))
                },
                label = "TabCount",
            ) { count ->
                Text(
                    text = count,
                    color = color,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}
