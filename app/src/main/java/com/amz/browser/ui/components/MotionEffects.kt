package com.amz.browser.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import com.amz.browser.ui.theme.LocalAMzPalette
import kotlinx.coroutines.flow.collect

/**
 * Clickable modifier with the jelly press animation. The click itself comes
 * from [clickable] so TalkBack, keyboard focus and [Role.Button] semantics all
 * work; the interaction source only drives the visual scale animation.
 */
fun Modifier.jellyClickable(
    enabled: Boolean = true,
    onClick: () -> Unit
): Modifier = composed {
    val scale = remember { Animatable(1f) }
    val interactionSource = remember { MutableInteractionSource() }

    LaunchedEffect(interactionSource) {
        interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is PressInteraction.Press -> scale.animateTo(
                    targetValue = 0.92f,
                    animationSpec = spring(
                        dampingRatio = 0.75f,
                        stiffness = Spring.StiffnessMediumLow
                    )
                )
                is PressInteraction.Release, is PressInteraction.Cancel -> {
                    scale.animateTo(
                        targetValue = 1.04f,
                        animationSpec = spring(dampingRatio = 0.5f, stiffness = Spring.StiffnessMedium)
                    )
                    scale.animateTo(
                        targetValue = 1f,
                        animationSpec = spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMediumLow)
                    )
                }
            }
        }
    }

    this
        .graphicsLayer {
            scaleX = scale.value
            scaleY = scale.value
        }
        .clickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            role = Role.Button,
            onClick = onClick
        )
}

/**
 * Full-window scrim for sheets. A plain solid drawRect (no blur, no alpha
 * animation on an ancestor of the WebView) that covers the system bars too.
 */
@Composable
fun SheetScrim(onDismiss: () -> Unit, targetAlpha: Float = 0.42f) {
    var target by remember { mutableStateOf(0f) }
    LaunchedEffect(Unit) { target = targetAlpha }
    val alpha by animateFloatAsState(
        targetValue = target,
        animationSpec = tween(220),
        label = "scrim"
    )
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .clickable(onClick = onDismiss)
    ) {
        drawRect(color = Color.Black.copy(alpha = alpha))
    }
}

/** Stable holder for the live touch glow. Read inside draw blocks only. */
class FingerTracker {
    var position by mutableStateOf(Offset.Unspecified)
}

@Composable
fun AuroraBackground(
    fingerTracker: FingerTracker? = null,
    modifier: Modifier = Modifier
) {
    val palette = LocalAMzPalette.current
    val transition = rememberInfiniteTransition(label = "aurora")
    val driftDuration = (16000 * palette.speedFactor).toInt().coerceAtLeast(1000)

    @Composable
    fun driftPhase(label: String, durationScale: Float) = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = (driftDuration * durationScale).toInt().coerceAtLeast(1000),
                easing = LinearEasing
            ),
            repeatMode = RepeatMode.Reverse
        ),
        label = label
    )

    val phase1 by driftPhase("driftOne", 1f)
    val phase2 by driftPhase("driftTwo", 1.35f)
    val phase3 by driftPhase("driftThree", 0.82f)

    val rotation by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = driftDuration * 3, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "auroraRotation"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val breathe = 0.94f + phase1 * 0.12f
        val rad = Math.toRadians(rotation.toDouble())
        val cos = Math.cos(rad).toFloat()
        val sin = Math.sin(rad).toFloat()

        fun orbit(baseX: Float, baseY: Float, radius: Float, phase: Float): Offset {
            val t = phase * 2f - 1f
            return Offset((baseX + cos * radius * t) * w, (baseY + sin * radius * t) * h)
        }

        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(Color(0xFF5E5CE6).copy(alpha = 0.30f), Color.Transparent),
                center = orbit(0.18f, 0.14f, 0.10f, phase1),
                radius = w * 0.56f * breathe
            )
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(palette.accent.copy(alpha = 0.28f), Color.Transparent),
                center = orbit(0.84f, 0.36f, 0.12f, phase2),
                radius = w * 0.58f / breathe
            )
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(Color(0xFFFF2D55).copy(alpha = 0.20f), Color.Transparent),
                center = orbit(0.28f, 0.82f, 0.11f, phase3),
                radius = w * 0.50f * breathe
            )
        )
        val finger = fingerTracker?.position ?: Offset.Unspecified
        if (finger != Offset.Unspecified) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF64D2FF).copy(alpha = 0.22f), Color.Transparent),
                    center = finger,
                    radius = w * 0.38f * breathe
                )
            )
        }
    }
}
