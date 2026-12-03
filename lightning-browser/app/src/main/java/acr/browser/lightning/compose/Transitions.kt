package acr.browser.lightning.compose

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith

private val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
private val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

/**
 * Create a Material shared-axis X [ContentTransform] that slides in from [initialOffsetX].
 *
 * @param initialOffsetX Using the current width of the content, return the initial offset.
 */
fun slideInFrom(initialOffsetX: (Int) -> Int): ContentTransform =
    slideInTransition(initialOffsetX).togetherWith(slideOutTransition { -initialOffsetX(it) / 2 })

private fun slideInTransition(initialOffsetX: (Int) -> Int): EnterTransition = fadeIn(
    animationSpec = tween(durationMillis = 180, easing = EmphasizedDecelerate)
) + slideInHorizontally(
    animationSpec = enterTween(),
    initialOffsetX = initialOffsetX
)

private fun slideOutTransition(targetOffsetX: (Int) -> Int): ExitTransition = fadeOut(
    animationSpec = tween(durationMillis = 90, easing = EmphasizedAccelerate)
) + slideOutHorizontally(
    animationSpec = tween(durationMillis = 120, easing = EmphasizedAccelerate),
    targetOffsetX = targetOffsetX
)

private fun <T> enterTween(): TweenSpec<T> = tween(durationMillis = 220, easing = EmphasizedDecelerate)
