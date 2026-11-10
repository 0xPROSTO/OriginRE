package zrx.zeroxware

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import kotlin.math.sin

private const val GLITCH_FONT = "fonts/Montserrat-Black.ttf"
private val GlitchPink = Color(0xFFFF1A66)
private val GlitchViolet = Color(0xFF6C5CFF)

/** One glitch cycle: a calm split, then a short burst of jumps near its end. */
private const val CYCLE_MS = 3600
/** How far the pink and violet copies sit from the letters at rest, in em. */
private const val SPLIT = 0.05f

/**
 * The app's name as in the ZeroXWare logo: heavy capitals with a pink copy up and left and a
 * violet one down and right. The copies drift slowly and jump for a moment every few seconds.
 * Sizes follow the surrounding text style, so the large and the collapsed app bar both fit.
 */
@Composable
internal fun GlitchTitle(text: String, modifier: Modifier = Modifier) {
    val assets = LocalContext.current.assets
    val family = remember(assets) {
        runCatching { FontFamily(Font(GLITCH_FONT, assets, FontWeight.Black)) }.getOrDefault(FontFamily.Default)
    }
    val base = LocalTextStyle.current
    val style = base.copy(fontFamily = family, fontWeight = FontWeight.Black, letterSpacing = 0.01.em)
    val size = with(LocalDensity.current) { (if (base.fontSize.isSpecified) base.fontSize else 28.sp).toPx() }
    val phase = rememberInfiniteTransition("glitch").animateFloat(
        0f, 1f, infiniteRepeatable(tween(CYCLE_MS, easing = LinearEasing)), "phase"
    )
    val caps = text.uppercase()
    Box(modifier.clearAndSetSemantics { contentDescription = text; heading() }) {
        Layer(caps, style, GlitchPink, phase, size, -1f)
        Layer(caps, style, GlitchViolet, phase, size, 1f)
        Layer(caps, style, MaterialTheme.colorScheme.onSurface, phase, size, 0f)
    }
}

/** One copy of the title; [side] is -1 for pink, 1 for violet and 0 for the letters themselves. */
@Composable
private fun Layer(text: String, style: androidx.compose.ui.text.TextStyle, color: Color, phase: State<Float>, size: Float, side: Float) {
    Text(
        text,
        Modifier.graphicsLayer {
            val (dx, dy) = shift(phase.value, side)
            translationX = dx * size
            translationY = dy * size
        },
        color = color,
        style = style,
        maxLines = 1,
        softWrap = false,
    )
}

/** Offset of a layer in em at [p] (0..1 of the cycle). Read in the draw phase, so no recomposition. */
private fun shift(p: Float, side: Float): Pair<Float, Float> {
    val drift = 1f + 0.18f * sin(p * 2f * Math.PI.toFloat())
    var dx = side * SPLIT * drift
    var dy = side * SPLIT * 0.55f * drift
    // Two short bursts: the copies jump to fixed spots for ~70 ms each, the letters twitch sideways.
    val step = (p * CYCLE_MS / 70f).toInt()
    val burst = p in 0.86f..0.93f || p in 0.955f..0.975f
    if (burst) {
        val r = JUMPS[step % JUMPS.size]
        if (side == 0f) dx = r * 0.03f
        else {
            dx = side * SPLIT * (1.6f + r) * (if (step % 3 == 0) -1f else 1f)
            dy = side * SPLIT * 0.3f * r
        }
    }
    return dx to dy
}

private val JUMPS = floatArrayOf(0.8f, -0.6f, 1.2f, -1f, 0.3f, -0.9f, 1f, 0.5f, -0.4f, 0.9f, -1.2f, 0.2f)
