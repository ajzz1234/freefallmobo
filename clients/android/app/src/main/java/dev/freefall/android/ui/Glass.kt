package dev.freefall.android.ui

import androidx.compose.material3.LocalContentColor
import android.graphics.Matrix
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.toPath
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.emptyBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.Shadow
import kotlin.math.cos
import kotlin.math.sin

/** What glass surfaces refract: the drifting colour field behind the screen. */
val LocalBackdrop = staticCompositionLocalOf<Backdrop> { emptyBackdrop() }
/** What floating chrome (nav, toolbar) refracts: the page itself. */
val LocalPageBackdrop = staticCompositionLocalOf<Backdrop> { emptyBackdrop() }

/**
 * The page: soft lavender and pink blobs drifting slowly behind everything,
 * recorded as backdrops so glass above them blurs and bends them (liquid glass).
 * `chrome` floats over the page and refracts it.
 */
@Composable
fun GlassPage(
    modifier: Modifier = Modifier,
    chrome: @Composable BoxScope.() -> Unit = {},
    content: @Composable BoxScope.() -> Unit,
) {
    val background = rememberLayerBackdrop()
    val page = rememberLayerBackdrop()
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.background.luminance() < 0.5f
    // Glass is not a Surface: give text the page's colour, or it is black in dark mode.
    CompositionLocalProvider(LocalContentColor provides scheme.onBackground) {
    Box(modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().layerBackdrop(page)) {
            Blobs(Modifier.fillMaxSize().layerBackdrop(background), dark)
            CompositionLocalProvider(LocalBackdrop provides background) { content() }
        }
        CompositionLocalProvider(LocalBackdrop provides page, LocalPageBackdrop provides page) { chrome() }
    }
    }
}

@Composable
private fun Blobs(modifier: Modifier, dark: Boolean) {
    val t by rememberInfiniteTransition(label = "blobs").animateFloat(
        0f, (2 * Math.PI).toFloat(),
        infiniteRepeatable(tween(26_000, easing = LinearEasing), RepeatMode.Restart), label = "t",
    )
    val bg = MaterialTheme.colorScheme.background
    val colors = if (dark) listOf(Color(0xFF4F378B), Color(0xFF703A6E), Color(0xFF2E3A78))
    else listOf(Color(0xFFD9CCFF), Color(0xFFF9C6F3), Color(0xFFC9D6FF))
    Canvas(modifier) {
        drawRect(bg)
        val w = size.width
        val h = size.height
        val spots = listOf(
            Offset(w * (0.2f + 0.12f * cos(t)), h * (0.18f + 0.06f * sin(t * 2))),
            Offset(w * (0.85f + 0.1f * sin(t)), h * (0.45f + 0.08f * cos(t))),
            Offset(w * (0.3f + 0.15f * sin(t + 1)), h * (0.85f + 0.05f * cos(t * 2))),
        )
        spots.forEachIndexed { i, c ->
            val r = w * (0.75f + 0.08f * sin(t + i))
            drawCircle(Brush.radialGradient(listOf(colors[i].copy(alpha = if (dark) 0.55f else 0.85f), Color.Transparent), c, r), r, c)
        }
    }
}

/**
 * A liquid-glass surface: the backdrop blurred, made more vivid and bent at
 * the edges like a lens, with a thin rim highlight. Phones before Android 12
 * (13 for the lens) get the same tinted surface without blur or refraction.
 */
@Composable
fun Modifier.glass(
    shape: CornerBasedShape = RoundedCornerShape(28.dp),
    tint: Color = MaterialTheme.colorScheme.surface.copy(alpha = 0.42f),
    blur: Dp = 14.dp,
    lens: Boolean = true,
    shadow: Boolean = true,
): Modifier {
    val backdrop = LocalBackdrop.current
    return this.drawBackdrop(
        backdrop = backdrop,
        shape = { shape },
        effects = {
            vibrancy()
            blur(blur.toPx())
            if (lens) lens(12.dp.toPx(), 22.dp.toPx())
        },
        highlight = { Highlight.Default },
        shadow = if (shadow) ({ Shadow(radius = 18.dp, color = Color.Black.copy(alpha = 0.08f)) }) else null,
        onDrawSurface = { drawRect(tint) },
    )
}

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: CornerBasedShape = RoundedCornerShape(28.dp),
    tint: Color = MaterialTheme.colorScheme.surface.copy(alpha = 0.42f),
    padding: Dp = 18.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.glass(shape, tint).padding(padding), content = content)
}

/**
 * An Expressive shape that morphs between two of Material's shapes and
 * slowly turns (the cookie / burst badges of the Expressive samples).
 */
@Composable
fun MorphingShape(
    from: RoundedPolygon,
    to: RoundedPolygon,
    progress: Float,
    color: Color,
    modifier: Modifier = Modifier,
    rotation: Float = 0f,
) {
    val morph = remember(from, to) { Morph(from, to) }
    val androidPath = remember { android.graphics.Path() }
    val matrix = remember { Matrix() }
    Canvas(modifier) {
        androidPath.rewind()
        morph.toPath(progress, androidPath)
        matrix.reset()
        matrix.setScale(size.width, size.height)
        androidPath.transform(matrix)
        rotate(rotation) { drawPath(androidPath.asComposePath(), color) }
    }
}
