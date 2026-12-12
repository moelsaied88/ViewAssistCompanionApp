package com.msp1974.vacompanion.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val GLOW_COLOR = Color(0xFF4FC3F7)
private val GLOW_WIDTH: Dp = 28.dp

/**
 * A soft light along every edge of the screen, shown while the device is listening to the user -
 * after the wake word, and when it keeps listening for an answer after a reply (no wake word, so
 * nothing else shows it is listening). It pulses gently, and fades in and out with [visible].
 * [dim] keeps it faint, for dark mode at night.
 *
 * Draws only: it has no pointer input, so touches go through to the dashboard underneath.
 */
@Composable
fun ListeningGlow(visible: Boolean, dim: Boolean, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(150)),
        exit = fadeOut(tween(300)),
        modifier = modifier.fillMaxSize(),
    ) {
        val pulse by rememberInfiniteTransition(label = "listeningGlow").animateFloat(
            initialValue = 0.65f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "listeningGlowPulse",
        )
        val strength = if (dim) 0.3f else 0.9f
        Box(
            Modifier
                .fillMaxSize()
                .drawBehind {
                    val alpha = strength * pulse
                    val edge = GLOW_COLOR.copy(alpha = alpha)
                    val clear = GLOW_COLOR.copy(alpha = 0f)
                    val w = GLOW_WIDTH.toPx().coerceAtMost(minOf(size.width, size.height) / 4)
                    // One gradient per edge, from the edge's full colour to clear.
                    drawRect(Brush.verticalGradient(listOf(edge, clear), 0f, w), Offset.Zero, Size(size.width, w))
                    drawRect(Brush.verticalGradient(listOf(clear, edge), size.height - w, size.height),
                        Offset(0f, size.height - w), Size(size.width, w))
                    drawRect(Brush.horizontalGradient(listOf(edge, clear), 0f, w), Offset.Zero, Size(w, size.height))
                    drawRect(Brush.horizontalGradient(listOf(clear, edge), size.width - w, size.width),
                        Offset(size.width - w, 0f), Size(w, size.height))
                }
        )
    }
}

@Preview(widthDp = 640, heightDp = 400)
@Composable
private fun ListeningGlowPreview() {
    ListeningGlow(visible = true, dim = false)
}
