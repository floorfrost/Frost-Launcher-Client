@file:OptIn(ExperimentalDesignUiApi::class)

package org.polyfrost.polyplus.client.gui.lobbyshell

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.unit.dp
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import org.polyfrost.design.ui.a11y.Motion
import org.polyfrost.design.ui.theme.PolyTheme

private val ICE_CORE = Color(0xFFE0F7FF)
private val ICE_MID = Color(0xFF7DD3FC)

@Composable
internal fun frostWordmarkTextShadow(): Shadow = Shadow(
    color = PolyTheme.accent.copy(alpha = 0.34f),
    offset = Offset.Zero,
    blurRadius = 10f,
)

/**
 * Draws a subtle icy glow and tapered underline beneath the FROST LAUNCHER wordmark
 * without altering the measured bounds used for hero transitions.
 */
@Composable
internal fun Modifier.frostWordmarkGlow(
    thicknessDp: Float = 2f,
    offsetBelowDp: Float = 3f,
    horizontalInsetRatio: Float = 0.04f,
): Modifier {
    val accent = PolyTheme.accent
    val pulse = if (Motion.reduced) {
        0.85f
    } else {
        rememberInfiniteTransition(label = "frostWordmarkGlow").animateFloat(
            initialValue = 0.65f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(tween(2400), RepeatMode.Reverse),
            label = "frostWordmarkAlpha",
        ).value
    }
    return drawBehind {
        val barH = thicknessDp.dp.toPx()
        val barY = size.height + offsetBelowDp.dp.toPx()
        val inset = size.width * horizontalInsetRatio
        val barWidth = (size.width - inset * 2f).coerceAtLeast(1f)
        val glowBrush = Brush.horizontalGradient(
            0.0f to Color.Transparent,
            0.22f to accent.copy(alpha = 0.22f * pulse),
            0.5f to ICE_MID.copy(alpha = 0.34f * pulse),
            0.78f to accent.copy(alpha = 0.22f * pulse),
            1.0f to Color.Transparent,
            startX = inset,
            endX = inset + barWidth,
        )
        drawRoundRect(
            brush = glowBrush,
            topLeft = Offset(inset, barY - barH * 1.6f),
            size = Size(barWidth, barH * 4.2f),
            cornerRadius = CornerRadius(barH * 2f, barH * 2f),
        )
        val lineBrush = Brush.horizontalGradient(
            0.0f to Color.Transparent,
            0.2f to ICE_MID.copy(alpha = 0.72f * pulse),
            0.5f to ICE_CORE.copy(alpha = 0.95f * pulse),
            0.8f to accent.copy(alpha = 0.78f * pulse),
            1.0f to Color.Transparent,
            startX = inset,
            endX = inset + barWidth,
        )
        drawRoundRect(
            brush = lineBrush,
            topLeft = Offset(inset, barY),
            size = Size(barWidth, barH),
            cornerRadius = CornerRadius(barH / 2f, barH / 2f),
        )
    }
}
