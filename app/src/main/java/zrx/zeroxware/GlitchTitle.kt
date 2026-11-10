package zrx.zeroxware

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.LocalTextStyle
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp

private const val GLITCH_FONT = "fonts/Montserrat-Black.ttf"
private val GlitchPink = Color(0xFFFF0A63)
private val GlitchViolet = Color(0xFF6554FF)

/** One loop of the logo animation, as `zrx-animation` on forum.zeroxware.cc. */
private const val CYCLE_MS = 2000
/** One keyframe unit in em: 4.8 px on a 150 px logo, 1.2 times the forum's 4 px so it reads on a phone. */
private const val UNIT = 4.8f / 150f
/** The word's width in em in Montserrat Black with the letter spacing and the shadows around it. */
private const val WORD_EM = 7.7f
/** Largest size in the expanded app bar; smaller screens get what fits their width. */
private val EXPANDED_MAX = 46.sp
/** Above this the app bar is expanded (headline style), below it is the collapsed title. */
private val EXPANDED_FROM = 24.sp

/**
 * Where the pink copy sits at each keyframe, in [UNIT]s (x right, y down); the violet one is
 * always mirrored. Between keyframes it moves in a straight line at constant speed.
 */
private val KEYS = arrayOf(
    0.00f to floatArrayOf(-2f, -1f),
    0.12f to floatArrayOf(1.5f, -2f),
    0.25f to floatArrayOf(2f, 1.5f),
    0.37f to floatArrayOf(-1.5f, 2f),
    0.50f to floatArrayOf(2f, 1.5f),
    0.62f to floatArrayOf(-2f, -1f),
    0.75f to floatArrayOf(-1.5f, 2f),
    0.87f to floatArrayOf(2f, -1.5f),
    1.00f to floatArrayOf(-2f, -1f),
)

/**
 * The app's name as in the ZeroXWare logo: Montserrat Black capitals over a pink and a violet
 * copy that circle around them in mirror image, the same keyframes as the forum's logo.
 * Sizes follow the surrounding text style, so the large and the collapsed app bar both fit.
 */
@Composable
internal fun GlitchTitle(text: String, modifier: Modifier = Modifier) {
    val assets = LocalContext.current.assets
    val family = remember(assets) {
        runCatching { FontFamily(Font(GLITCH_FONT, assets, FontWeight.Black)) }.getOrDefault(FontFamily.Default)
    }
    val base = LocalTextStyle.current
    val phase = rememberInfiniteTransition("glitch").animateFloat(
        0f, 1f, infiniteRepeatable(tween(CYCLE_MS, easing = LinearEasing)), "phase"
    )
    val caps = text.uppercase()
    BoxWithConstraints(modifier.clearAndSetSemantics { contentDescription = text; heading() }) {
        val density = LocalDensity.current
        val own = if (base.fontSize.isSpecified) base.fontSize else 28.sp
        val fontSize = if (own < EXPANDED_FROM) own else with(density) {
            val fit = if (constraints.hasBoundedWidth) (constraints.maxWidth / WORD_EM).toSp() else EXPANDED_MAX
            if (fit < EXPANDED_MAX) fit else EXPANDED_MAX
        }
        val style = base.copy(fontFamily = family, fontWeight = FontWeight.Black, fontSize = fontSize,
            lineHeight = fontSize * 1.15f, letterSpacing = 0.015.em)
        val size = with(density) { fontSize.toPx() }
        // Like CSS text-shadow: the first shadow (pink) is painted over the second (violet).
        Box {
            Layer(caps, style, GlitchViolet, phase, size, -1f)
            Layer(caps, style, GlitchPink, phase, size, 1f)
            // The letters stay white in both themes, as in the logo.
            Layer(caps, style, Color.White, phase, size, 0f)
        }
    }
}

/** One copy of the title; [side] is 1 for pink, -1 for violet and 0 for the letters themselves. */
@Composable
private fun Layer(text: String, style: TextStyle, color: Color, phase: State<Float>, size: Float, side: Float) {
    Text(
        text,
        Modifier.graphicsLayer {
            if (side != 0f) {
                val p = phase.value
                translationX = side * offset(p, 0) * UNIT * size
                translationY = side * offset(p, 1) * UNIT * size
            }
        },
        color = color,
        style = style,
        maxLines = 1,
        softWrap = false,
    )
}

/** The pink copy's [axis] (0 x, 1 y) at [p] of the loop, in units. Read while drawing, so no recomposition. */
private fun offset(p: Float, axis: Int): Float {
    val i = KEYS.indexOfLast { it.first <= p }.coerceIn(0, KEYS.size - 2)
    val (t0, a) = KEYS[i]
    val (t1, b) = KEYS[i + 1]
    val f = ((p - t0) / (t1 - t0)).coerceIn(0f, 1f)
    return a[axis] + (b[axis] - a[axis]) * f
}
