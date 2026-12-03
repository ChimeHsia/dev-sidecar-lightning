package acr.browser.lightning.browser.compose

import acr.browser.lightning.browser.BrowserComposeState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.WavyProgressIndicatorDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

val BrowserToolbarRowHeight = 56.dp

/** Lane reserved permanently so the page does not shift when loading starts or stops. */
val BrowserProgressLaneHeight = 6.dp

// The progress lane overlays the page-facing edge, keeping both toolbar margins equal.
val BrowserToolbarHeight = BrowserToolbarRowHeight

@Composable
fun BrowserProgressIndicator(browserViewState: BrowserComposeState, modifier: Modifier = Modifier) {
    val progress by animateFloatAsState(
        targetValue = browserViewState.progress / 100f,
        animationSpec = WavyProgressIndicatorDefaults.ProgressAnimationSpec,
        label = "BrowserProgress",
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(BrowserProgressLaneHeight),
        contentAlignment = Alignment.Center
    ) {
        AnimatedVisibility(
            visible = browserViewState.progress < 100,
            enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
            exit = fadeOut(MaterialTheme.motionScheme.slowEffectsSpec()),
        ) {
            val stroke = with(LocalDensity.current) {
                Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
            }
            LinearWavyProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .height(4.dp),
                progress = { progress },
                stroke = stroke,
                trackStroke = stroke,
                trackColor = Color.Transparent,
                stopSize = 0.dp,
                amplitude = { p -> if (p <= 0.05f || p >= 0.97f) 0f else 0.35f },
                wavelength = 24.dp,
            )
        }
    }
}
