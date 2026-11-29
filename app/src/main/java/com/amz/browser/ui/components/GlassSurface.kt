package com.amz.browser.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.amz.browser.ui.theme.LocalAMzPalette
import dev.chrisbanes.haze.HazeState

/**
 * Crystal-clear "pure water" surface. There is deliberately no backdrop blur:
 * the look comes from a minimal tint, a specular meniscus rim, a caustic inner
 * glow and a soft drop shadow. [hazeState] is retained so existing call sites
 * stay source-compatible, but it is never sampled.
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 24.dp,
    hazeState: HazeState? = null,
    elevation: Dp = 14.dp,
    content: @Composable BoxScope.() -> Unit
) {
    val palette = LocalAMzPalette.current
    val tiltController = LocalTiltController.current
    val shape = RoundedCornerShape(cornerRadius)
    val liquid = palette.glassBlurEnabled
    val rimInset = 1.dp

    Box(
        modifier = modifier
            .shadow(
                elevation = elevation,
                shape = shape,
                ambientColor = Color.Black.copy(alpha = if (palette.isDark) 0.48f else 0.14f),
                spotColor = Color.Black.copy(alpha = if (palette.isDark) 0.55f else 0.18f)
            )
            .clip(shape)
            .drawWithContent {
                val radius = cornerRadius.toPx().coerceAtMost(
                    minOf(size.width, size.height) / 2f
                )
                val surfaceColors = if (liquid) {
                    listOf(
                        Color.White.copy(alpha = 0.14f),
                        Color.White.copy(alpha = 0.01f),
                        Color.White.copy(alpha = 0.05f)
                    )
                } else {
                    listOf(palette.card, palette.card)
                }

                drawRect(
                    brush = Brush.linearGradient(
                        colors = surfaceColors,
                        start = Offset(0f, size.height),
                        end = Offset(size.width, 0f)
                    )
                )
                drawContent()

                val nx = (tiltController.x.value / 8f).coerceIn(-1f, 1f)
                val ny = (tiltController.y.value / 8f).coerceIn(-1f, 1f)
                val sheenCenter = Offset(
                    x = size.width * (0.5f + nx * 0.42f),
                    y = size.height * (0.25f + ny * 0.42f)
                )

                if (liquid) {
                    // Caustic inner glow, strongest near the water surface.
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Color.White.copy(alpha = if (palette.isDark) 0.16f else 0.30f),
                                Color.Transparent
                            ),
                            center = sheenCenter,
                            radius = size.maxDimension * 0.85f
                        )
                    )

                    val pad = rimInset.toPx()
                    val innerWidth = (size.width - pad * 2f).coerceAtLeast(0f)
                    val innerHeight = (size.height - pad * 2f).coerceAtLeast(0f)
                    val innerRadius = (radius - pad).coerceAtLeast(0f)

                    // Specular meniscus: bright top/left, fading to clear.
                    drawRoundRect(
                        topLeft = Offset(pad, pad),
                        size = Size(innerWidth, innerHeight),
                        cornerRadius = CornerRadius(innerRadius, innerRadius),
                        brush = Brush.linearGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.85f),
                                Color.White.copy(alpha = 0.45f),
                                Color.Transparent
                            ),
                            start = Offset(0f, 0f),
                            end = Offset(size.width, size.height)
                        ),
                        style = Stroke(width = 1.5.dp.toPx())
                    )

                    // Subtle dark underside gives the clear surface thickness.
                    val shadePad = pad * 2f
                    drawRoundRect(
                        topLeft = Offset(shadePad, shadePad),
                        size = Size(
                            (size.width - shadePad * 2f).coerceAtLeast(0f),
                            (size.height - shadePad * 2f).coerceAtLeast(0f)
                        ),
                        cornerRadius = CornerRadius(
                            (innerRadius - pad).coerceAtLeast(0f),
                            (innerRadius - pad).coerceAtLeast(0f)
                        ),
                        brush = Brush.linearGradient(
                            colors = listOf(
                                Color.Transparent,
                                Color.Black.copy(alpha = 0.10f)
                            ),
                            start = Offset(size.width, 0f),
                            end = Offset(0f, size.height)
                        ),
                        style = Stroke(width = 1.dp.toPx())
                    )
                }
            }
            .border(
                width = 1.dp,
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.35f),
                        Color.White.copy(alpha = 0.08f)
                    )
                ),
                shape = shape
            ),
        content = content
    )
}
