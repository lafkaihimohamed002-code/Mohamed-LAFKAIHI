package com.example.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.ui.theme.LumenIndigo
import com.example.ui.theme.LumenMagenta
import com.example.ui.theme.LumenViolet

enum class OrbVisualMode {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING,
    MUTED,
}

@Composable
fun LumenAmbientGlow(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "ambient_glow")
    val drift by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 16_000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "drift",
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val radiusLarge = maxOf(w, h) * 0.55f
        val radiusMid = maxOf(w, h) * 0.36f

        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(LumenIndigo.copy(alpha = 0.24f), Color.Transparent),
                center = Offset(w * (0.12f + 0.12f * drift), h * (0.08f + 0.08f * drift)),
                radius = radiusLarge,
            ),
            radius = radiusLarge,
            center = Offset(w * (0.12f + 0.12f * drift), h * (0.08f + 0.08f * drift)),
        )

        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(LumenMagenta.copy(alpha = 0.22f), Color.Transparent),
                center = Offset(w * (0.88f - 0.10f * drift), h * (0.90f - 0.08f * drift)),
                radius = radiusLarge,
            ),
            radius = radiusLarge,
            center = Offset(w * (0.88f - 0.10f * drift), h * (0.90f - 0.08f * drift)),
        )

        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(LumenViolet.copy(alpha = 0.14f), Color.Transparent),
                center = Offset(w * (0.48f + 0.08f * drift), h * 0.38f),
                radius = radiusMid,
            ),
            radius = radiusMid,
            center = Offset(w * (0.48f + 0.08f * drift), h * 0.38f),
        )
    }
}

@Composable
fun LumenOrb(
    size: Dp,
    modifier: Modifier = Modifier,
    mode: OrbVisualMode = OrbVisualMode.IDLE,
) {
    val transition = rememberInfiniteTransition(label = "lumen_orb")
    val spinDuration = when (mode) {
        OrbVisualMode.THINKING -> 1600
        OrbVisualMode.SPEAKING -> 4500
        else -> 9500
    }
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = spinDuration, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "spin",
    )

    val pulse by transition.animateFloat(
        initialValue = 0.94f,
        targetValue = 1.09f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "talk_pulse",
    )

    val ripple1 by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (mode == OrbVisualMode.SPEAKING) 1200 else 2200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "ripple1",
    )

    val ripple2 by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "ripple2",
    )

    val orbScale = if (mode == OrbVisualMode.SPEAKING) pulse else 1f
    val mutedColorFilter = if (mode == OrbVisualMode.MUTED) {
        ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })
    } else null

    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val canvasCenter = Offset(this.size.width / 2f, this.size.height / 2f)
            val baseRadius = (minOf(this.size.width, this.size.height) / 2f) * 0.72f * orbScale

            // Outer ambient halo
            if (mode != OrbVisualMode.MUTED) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(LumenViolet.copy(alpha = 0.36f), Color.Transparent),
                        center = canvasCenter,
                        radius = baseRadius * 1.42f,
                    ),
                    radius = baseRadius * 1.42f,
                    center = canvasCenter,
                )
            }

            // Ripples for listening / speaking
            if (mode == OrbVisualMode.LISTENING || mode == OrbVisualMode.SPEAKING) {
                val rippleColor = if (mode == OrbVisualMode.SPEAKING) LumenMagenta else LumenViolet
                val r1Radius = baseRadius * (1.0f + 0.42f * ripple1)
                drawCircle(
                    color = rippleColor.copy(alpha = (1f - ripple1) * 0.65f),
                    radius = r1Radius,
                    center = canvasCenter,
                    style = Stroke(width = 2.5.dp.toPx()),
                )
                if (mode == OrbVisualMode.LISTENING) {
                    val phase2 = (ripple2 + 0.5f) % 1f
                    val r2Radius = baseRadius * (1.0f + 0.42f * phase2)
                    drawCircle(
                        color = rippleColor.copy(alpha = (1f - phase2) * 0.65f),
                        radius = r2Radius,
                        center = canvasCenter,
                        style = Stroke(width = 2.5.dp.toPx()),
                    )
                }
            }

            val sweepBrush = Brush.sweepGradient(
                colors = listOf(LumenIndigo, LumenViolet, LumenMagenta, LumenIndigo),
                center = canvasCenter,
            )

            val alpha = if (mode == OrbVisualMode.MUTED) 0.55f else 1f
            rotate(degrees = if (mode == OrbVisualMode.MUTED) 0f else angle, pivot = canvasCenter) {
                drawCircle(
                    brush = sweepBrush,
                    radius = baseRadius,
                    center = canvasCenter,
                    alpha = alpha,
                    colorFilter = mutedColorFilter,
                )
            }

            // Inner specular sheen
            val sheenCenter = Offset(
                x = canvasCenter.x - baseRadius * 0.32f,
                y = canvasCenter.y - baseRadius * 0.32f,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.72f * alpha),
                        Color.White.copy(alpha = 0.16f * alpha),
                        Color.Transparent,
                    ),
                    center = sheenCenter,
                    radius = baseRadius * 0.95f,
                ),
                radius = baseRadius * 0.78f,
                center = canvasCenter,
            )
        }
    }
}
