package zrx.zeroxware

import android.content.res.AssetManager
import android.view.HapticFeedbackConstants
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/*
 * ZeroXWare's own look: graphite surfaces with hairline edges, one signal-lime accent, wide
 * Google Sans Flex headlines and small spaced caps for meta labels.
 */

@Immutable
data class ZrxColors(
    val dark: Boolean,
    val bg: Color,
    val surface: Color,
    val raised: Color,
    val line: Color,
    val text: Color,
    val dim: Color,
    val faint: Color,
    val accent: Color,
    val onAccent: Color,
    val ok: Color,
    val warn: Color,
    val bad: Color
)

val ZrxDark = ZrxColors(
    dark = true,
    bg = Color(0xFF0D0E10), surface = Color(0xFF16181B), raised = Color(0xFF202327), line = Color(0xFF2A2E33),
    text = Color(0xFFEDEEF0), dim = Color(0xFF9097A0), faint = Color(0xFF5B616A),
    accent = Color(0xFFC6F35C), onAccent = Color(0xFF101204),
    ok = Color(0xFF7BE495), warn = Color(0xFFFFB547), bad = Color(0xFFFF6A5C)
)

val ZrxLight = ZrxColors(
    dark = false,
    bg = Color(0xFFF1F0EB), surface = Color(0xFFFFFFFF), raised = Color(0xFFE8E7E1), line = Color(0xFFDAD8D0),
    text = Color(0xFF131416), dim = Color(0xFF5F636A), faint = Color(0xFF9A9DA3),
    accent = Color(0xFF4A7300), onAccent = Color(0xFFFFFFFF),
    ok = Color(0xFF1E8A43), warn = Color(0xFFB86E00), bad = Color(0xFFC73A2C)
)

/** Material You colours mapped onto the same roles. */
fun zrxMonet(scheme: androidx.compose.material3.ColorScheme, dark: Boolean) = (if (dark) ZrxDark else ZrxLight).copy(
    bg = scheme.surfaceContainerLowest, surface = scheme.surfaceContainer, raised = scheme.surfaceContainerHighest,
    line = scheme.outlineVariant, text = scheme.onSurface, dim = scheme.onSurfaceVariant,
    faint = scheme.onSurfaceVariant.copy(alpha = 0.6f), accent = scheme.primary, onAccent = scheme.onPrimary
)

@Immutable
data class ZrxType(val display: FontFamily, val body: FontFamily, val label: FontFamily)

val LocalZrx = staticCompositionLocalOf { ZrxDark }
val LocalZrxType = staticCompositionLocalOf { ZrxType(FontFamily.Default, FontFamily.Default, FontFamily.Default) }

private const val FLEX_ASSET = "fonts/GoogleSansFlex-VariableFont_GRAD,ROND,opsz,slnt,wdth,wght.ttf"

private fun flex(assets: AssetManager, width: Float, round: Float, weights: List<Int>): FontFamily? = runCatching {
    FontFamily(weights.map { w ->
        Font(FLEX_ASSET, assets, FontWeight(w), FontStyle.Normal,
            FontVariation.Settings(FontVariation.weight(w), FontVariation.width(width), FontVariation.Setting("ROND", round)))
    })
}.getOrNull()

fun zrxType(assets: AssetManager) = ZrxType(
    display = flex(assets, 125f, 0f, listOf(600, 800, 900)) ?: FontFamily.Default,
    body = flex(assets, 100f, 0f, listOf(400, 500, 600)) ?: FontFamily.Default,
    label = flex(assets, 112f, 0f, listOf(600, 700)) ?: FontFamily.Default
)

@Composable
fun ZrxTheme(colors: ZrxColors, type: ZrxType, content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalZrx provides colors, LocalZrxType provides type, content = content)

val zrx: ZrxColors @Composable get() = LocalZrx.current
val zrxType: ZrxType @Composable get() = LocalZrxType.current

// ------------------------------------------------------------------ text

@Composable
fun Headline(text: String, modifier: Modifier = Modifier, size: Int = 34, color: Color = zrx.text) =
    Text(text, modifier, color = color, style = TextStyle(fontFamily = zrxType.display, fontWeight = FontWeight.Black,
        fontSize = size.sp, lineHeight = (size * 1.02f).sp, letterSpacing = (-0.5).sp))

@Composable
fun Title(text: String, modifier: Modifier = Modifier, color: Color = zrx.text, maxLines: Int = 2) =
    Text(text, modifier, color = color, maxLines = maxLines, overflow = TextOverflow.Ellipsis,
        style = TextStyle(fontFamily = zrxType.body, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 21.sp))

@Composable
fun Body(text: String, modifier: Modifier = Modifier, color: Color = zrx.dim, size: Int = 13) =
    Text(text, modifier, color = color, style = TextStyle(fontFamily = zrxType.body, fontWeight = FontWeight.Normal, fontSize = size.sp, lineHeight = (size * 1.38f).sp))

/** Small spaced caps above a block. */
@Composable
fun Meta(text: String, modifier: Modifier = Modifier, color: Color = zrx.faint) =
    Text(text.uppercase(), modifier, color = color, maxLines = 1,
        style = TextStyle(fontFamily = zrxType.label, fontWeight = FontWeight.Bold, fontSize = 11.sp, letterSpacing = 1.6.sp))

/** Tabular figures for values and counters. */
@Composable
fun Figure(text: String, modifier: Modifier = Modifier, size: Int = 14, color: Color = zrx.text) =
    Text(text, modifier, color = color, style = TextStyle(fontFamily = zrxType.label, fontWeight = FontWeight.Bold, fontSize = size.sp,
        fontFeatureSettings = "tnum"))

// ------------------------------------------------------------------ surfaces

val PanelShape = RoundedCornerShape(22.dp)

@Composable
fun Panel(modifier: Modifier = Modifier, padding: Dp = 0.dp, onClick: (() -> Unit)? = null, content: @Composable () -> Unit) {
    val c = zrx
    Box(
        modifier
            .fillMaxWidth()
            .clip(PanelShape)
            .background(c.surface)
            .border(BorderStroke(1.dp, c.line), PanelShape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(padding)
    ) { content() }
}

@Composable
fun Hairline(modifier: Modifier = Modifier, inset: Dp = 18.dp) =
    Box(modifier.padding(start = inset).fillMaxWidth().height(1.dp).background(zrx.line))

@Composable
fun Dot(color: Color, size: Dp = 8.dp) = Box(Modifier.size(size).clip(CircleShape).background(color))

@Composable
fun Pill(text: String, color: Color = zrx.raised, textColor: Color = zrx.text, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    Box(
        modifier.clip(CircleShape).background(color)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(text, color = textColor, maxLines = 1, style = TextStyle(fontFamily = zrxType.label, fontWeight = FontWeight.SemiBold, fontSize = 12.sp))
    }
}

@Composable
fun ZrxButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = true, enabled: Boolean = true, icon: ImageVector? = null) {
    val c = zrx
    val view = LocalView.current
    Row(
        modifier
            .height(48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (primary) c.accent.copy(alpha = if (enabled) 1f else 0.4f) else c.raised)
            .clickable(enabled = enabled) { view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK); onClick() }
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        val fg = if (primary) c.onAccent else c.text
        if (icon != null) { Icon(icon, null, Modifier.size(18.dp), tint = fg); Spacer(Modifier.width(8.dp)) }
        Text(text, color = fg, maxLines = 1, style = TextStyle(fontFamily = zrxType.label, fontWeight = FontWeight.Bold, fontSize = 14.sp))
    }
}

// ------------------------------------------------------------------ controls

/** Squared-off switch: the thumb is a rounded tile that slides over a hairline track. */
@Composable
fun ZrxSwitch(checked: Boolean, enabled: Boolean = true) {
    val c = zrx
    val offset by animateDpAsState(if (checked) 20.dp else 0.dp, spring(dampingRatio = 0.62f, stiffness = 700f), label = "thumb")
    val track by animateColorAsState(if (checked) c.accent else c.raised, label = "track")
    val thumb by animateColorAsState(if (checked) c.onAccent else c.dim, label = "thumbColor")
    Box(
        Modifier.size(48.dp, 28.dp).clip(RoundedCornerShape(10.dp)).background(track.copy(alpha = if (enabled) 1f else 0.4f))
            .border(1.dp, if (checked) Color.Transparent else c.line, RoundedCornerShape(10.dp))
            .padding(4.dp)
    ) {
        Box(Modifier.offset(x = offset).size(20.dp).clip(RoundedCornerShape(7.dp)).background(thumb))
    }
}

@Composable
fun RowFrame(onClick: (() -> Unit)?, content: @Composable RowScope.() -> Unit) {
    val view = LocalView.current
    Row(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(remember { MutableInteractionSource() }, ripple()) {
                view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK); onClick()
            } else Modifier)
            .padding(horizontal = 18.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content
    )
}

@Composable
fun SwitchRow(title: String, summary: String?, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true) =
    RowFrame(if (enabled) ({ onChange(!checked) }) else null) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Title(title, color = if (enabled) zrx.text else zrx.faint)
            if (!summary.isNullOrEmpty()) { Spacer(Modifier.height(3.dp)); Body(summary) }
        }
        ZrxSwitch(checked, enabled)
    }

@Composable
fun ActionRow(title: String, summary: String? = null, icon: ImageVector? = null, trailing: String? = null, onClick: () -> Unit) =
    RowFrame(onClick) {
        if (icon != null) {
            Box(Modifier.size(36.dp).clip(RoundedCornerShape(11.dp)).background(zrx.raised), contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(20.dp), tint = zrx.text)
            }
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Title(title)
            if (!summary.isNullOrEmpty()) { Spacer(Modifier.height(3.dp)); Body(summary) }
        }
        if (trailing != null) { Figure(trailing, color = zrx.dim); Spacer(Modifier.width(6.dp)) }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(22.dp), tint = zrx.faint)
    }

/**
 * A fill bar: drag anywhere on it, the filled part is the value. The value sits inside the bar,
 * so the row needs no separate readout.
 */
@Composable
fun FillSlider(value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit, label: String, valueText: String, modifier: Modifier = Modifier) {
    val c = zrx
    val latest by rememberUpdatedState(onChange)
    val span = range.endInclusive - range.start
    val fraction = ((value - range.start) / span).coerceIn(0f, 1f)
    val shown by animateFloatAsState(fraction, spring(stiffness = 1400f), label = "fill")
    var width by remember { mutableFloatStateOf(1f) }
    val view = LocalView.current
    fun at(x: Float) = (range.start + (x / width).coerceIn(0f, 1f) * span)
    BoxWithConstraints(
        modifier.fillMaxWidth().height(46.dp).clip(RoundedCornerShape(14.dp)).background(c.raised)
            .pointerInput(range) {
                width = size.width.toFloat()
                detectTapGestures { latest(at(it.x)); view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
            }
            .pointerInput(range) {
                width = size.width.toFloat()
                detectHorizontalDragGestures { change, _ -> change.consume(); latest(at(change.position.x)) }
            }
    ) {
        Box(Modifier.fillMaxHeight().width(maxWidth * shown).background(c.accent.copy(alpha = if (c.dark) 0.9f else 0.85f)))
        Row(Modifier.fillMaxWidth().fillMaxHeight().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), color = if (shown > 0.55f) c.onAccent else c.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = TextStyle(fontFamily = zrxType.body, fontWeight = FontWeight.Medium, fontSize = 14.sp))
            Figure(valueText, color = if (shown > 0.92f) c.onAccent else c.dim)
        }
    }
}

@Composable
fun SliderRow(title: String, value: Int, range: IntRange, unit: String, onChange: (Int) -> Unit) =
    Box(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
        FillSlider(value.toFloat(), range.first.toFloat()..range.last.toFloat(), { onChange(it.roundToInt()) }, title, "$value$unit")
    }

/** Segmented choice with a sliding tile under the selected segment. */
@Composable
fun Segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val c = zrx
    val view = LocalView.current
    BoxWithConstraints(modifier.fillMaxWidth().height(42.dp).clip(RoundedCornerShape(13.dp)).background(c.raised).padding(3.dp)) {
        val segment = maxWidth / options.size.coerceAtLeast(1)
        val x by animateDpAsState(segment * selected.coerceAtLeast(0), spring(dampingRatio = 0.75f, stiffness = 600f), label = "segment")
        if (selected >= 0) Box(Modifier.offset(x = x).width(segment).fillMaxHeight().clip(RoundedCornerShape(10.dp)).background(c.accent))
        Row(Modifier.fillMaxWidth().fillMaxHeight()) {
            options.forEachIndexed { index, label ->
                Box(
                    Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(10.dp))
                        .clickable { if (index != selected) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK); onSelect(index) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(label, color = if (index == selected) c.onAccent else c.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = TextStyle(fontFamily = zrxType.label, fontWeight = FontWeight.Bold, fontSize = 13.sp))
                }
            }
        }
    }
}

@Composable
fun ChoiceRow(title: String, summary: String?, options: List<String>, selected: Int, onSelect: (Int) -> Unit) =
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp)) {
        Title(title)
        if (!summary.isNullOrEmpty()) { Spacer(Modifier.height(3.dp)); Body(summary) }
        Spacer(Modifier.height(10.dp))
        Segmented(options, selected, onSelect)
    }

val TintSwatches = listOf(
    0, 0xFFFFFFFF.toInt(), 0xFFC6F35C.toInt(), 0xFF7BE4C8.toInt(), 0xFF6EC1FF.toInt(), 0xFF8E9BFF.toInt(),
    0xFFC58CFF.toInt(), 0xFFFF8AC2.toInt(), 0xFFFF6A5C.toInt(), 0xFFFFA24A.toInt(), 0xFFFFD84A.toInt(), 0xFF4D3B74.toInt()
)

@Composable
fun TintRow(title: String, value: Int, onSelect: (Int) -> Unit) =
    Column(Modifier.fillMaxWidth().padding(vertical = 14.dp)) {
        Title(title, Modifier.padding(horizontal = 18.dp))
        Spacer(Modifier.height(12.dp))
        val swatches = if (value != 0 && value !in TintSwatches) TintSwatches + value else TintSwatches
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 18.dp)) {
            items(swatches) { color ->
                val selected = color == value
                Box(
                    Modifier.size(38.dp).clip(RoundedCornerShape(12.dp))
                        .border(2.dp, if (selected) zrx.accent else zrx.line, RoundedCornerShape(12.dp))
                        .padding(4.dp).clip(RoundedCornerShape(8.dp))
                        .background(if (color == 0) zrx.raised else Color(color))
                        .clickable { onSelect(color) },
                    contentAlignment = Alignment.Center
                ) { if (color == 0) Icon(Icons.Rounded.Block, null, Modifier.size(16.dp), tint = zrx.dim) }
            }
        }
    }

/** A titled panel of rows separated by hairlines. */
@Composable
fun RowGroup(title: String?, footer: String? = null, rows: List<@Composable () -> Unit>) {
    if (rows.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        if (title != null) Meta(title, Modifier.padding(start = 6.dp, bottom = 8.dp, top = 6.dp))
        Panel {
            Column {
                rows.forEachIndexed { index, row ->
                    if (index > 0) Hairline()
                    row()
                }
            }
        }
        if (footer != null) Body(footer, Modifier.padding(start = 6.dp, end = 6.dp, top = 8.dp), color = zrx.faint, size = 12)
    }
}

@Composable
fun Px(value: Float): Dp = with(LocalDensity.current) { value.toDp() }
