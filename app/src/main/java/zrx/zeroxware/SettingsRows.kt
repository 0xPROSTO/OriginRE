@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package zrx.zeroxware

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RichTooltip
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberTooltipState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * The rows every page is made of: segments of a rounded list, 2 dp apart, round at the list's ends
 * and tight between, which round up fully while pressed.
 */

/** Gap between two segments. */
val ROW_GAP = 2.dp
private val OUTER = 28.dp
private val INNER = 4.dp
private val ROW_PADDING = PaddingValues(horizontal = 20.dp, vertical = 12.dp)

/** A row's height: one line needs less than two. */
private fun rowHeight(summary: String?) = if (summary.isNullOrEmpty()) 56.dp else 72.dp

/** Where a row stands in its list. */
data class Place(val index: Int, val count: Int) {
    val first get() = index == 0
    val last get() = index == count - 1

    companion object {
        val ALONE = Place(0, 1)
    }
}

@Composable
private fun segmentShape(place: Place, pressed: Boolean): Shape {
    val spec = MaterialTheme.motionScheme.fastSpatialSpec<Dp>()
    // A spring may swing below zero, which a corner cannot be.
    val top by animateDpAsState(if (place.first || pressed) OUTER else INNER, spec, label = "top")
    val bottom by animateDpAsState(if (place.last || pressed) OUTER else INNER, spec, label = "bottom")
    return RoundedCornerShape(top.coerceAtLeast(0.dp), top.coerceAtLeast(0.dp), bottom.coerceAtLeast(0.dp), bottom.coerceAtLeast(0.dp))
}

/** Two soft blinks once [flash] turns true, 0..1. */
@Composable
private fun rememberFlash(flash: Boolean): Animatable<Float, AnimationVector1D> {
    val glow = remember { Animatable(0f) }
    LaunchedEffect(flash) {
        if (!flash) return@LaunchedEffect
        repeat(2) { glow.animateTo(1f, tween(300)); glow.animateTo(0f, tween(500)) }
    }
    return glow
}

/** A segment; [flash] turns true when search has brought the user to it. */
@Composable
fun Segment(place: Place, flash: Boolean = false, pressed: Boolean = false, content: @Composable () -> Unit) {
    val shape = segmentShape(place, pressed)
    val c = MaterialTheme.colorScheme
    val glow = rememberFlash(flash)
    Box(
        Modifier.fillMaxWidth().clip(shape).background(c.row).drawWithContent {
            if (glow.value > 0f) drawRect(c.primary, alpha = glow.value * 0.24f)
            drawContent()
        }
    ) { CompositionLocalProvider(LocalContentColor provides c.onSurface, content = content) }
}

@Composable
private fun RowTexts(title: String, summary: String?, modifier: Modifier = Modifier, help: String? = null, muted: Boolean = false) {
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyLarge,
                color = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified)
            if (help != null) HelpButton(title, help)
        }
        if (!summary.isNullOrEmpty()) Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The long description, out of the way until asked for. */
@Composable
private fun HelpButton(title: String, help: String) {
    val tooltip = rememberTooltipState(isPersistent = true)
    val scope = rememberCoroutineScope()
    val c = MaterialTheme.colorScheme
    BackHandler(tooltip.isVisible) { tooltip.dismiss() }
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = {
            RichTooltip(
                title = { Text(title) }, shape = RoundedCornerShape(20.dp),
                colors = TooltipDefaults.richTooltipColors(c.secondaryContainer, c.onSecondaryContainer, c.onSecondaryContainer, c.primary)
            ) { Text(help) }
        },
        state = tooltip,
        enableUserInput = false
    ) {
        Box(
            Modifier.padding(start = 2.dp).size(24.dp).clip(CircleShape)
                .clickable(role = Role.Button) { scope.launch { tooltip.show() } },
            contentAlignment = Alignment.Center
        ) { Icon(Icons.Outlined.Info, t("Подробнее: $title", "More on $title"), Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
internal fun RowSwitch(checked: Boolean, onChange: ((Boolean) -> Unit)? = null, modifier: Modifier = Modifier) =
    Switch(checked, onChange, modifier, thumbContent = if (checked) ({ Icon(Icons.Rounded.Check, null, Modifier.size(SwitchDefaults.IconSize)) }) else null)

/** [muted]: something else has taken this setting's place, as its summary says; it can still be changed. */
@Composable
fun SwitchRow(
    title: String, summary: String?, checked: Boolean, place: Place, help: String? = null, flash: Boolean = false, muted: Boolean = false, onChange: (Boolean) -> Unit
) {
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    val haptics = LocalHapticFeedback.current
    Segment(place, flash, pressed) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = rowHeight(summary))
                .toggleable(checked, touch, ripple(), role = Role.Switch) { haptics.toggle(it); onChange(it) }
                .padding(ROW_PADDING),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RowTexts(title, summary, Modifier.weight(1f).padding(end = 16.dp), help, muted)
            RowSwitch(checked)
        }
    }
}

private fun androidx.compose.ui.hapticfeedback.HapticFeedback.toggle(on: Boolean) =
    performHapticFeedback(if (on) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)

/**
 * A row that opens a page. With [checked] it also has that page's switch, in a part of its own
 * behind a divider: the text opens, the switch toggles.
 */
@Composable
fun LinkRow(
    title: String, summary: String?, place: Place, icon: ImageVector? = null, checked: Boolean? = null, flash: Boolean = false, muted: Boolean = false,
    onChange: (Boolean) -> Unit = {}, trailing: (@Composable RowScope.() -> Unit)? = null, onClick: () -> Unit
) {
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    val haptics = LocalHapticFeedback.current
    Segment(place, flash, pressed) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).fillMaxHeight().heightIn(min = rowHeight(summary)).clickable(touch, ripple(), role = Role.Button, onClick = onClick).padding(ROW_PADDING),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (icon != null) { IconBadge(icon); Spacer(Modifier.width(16.dp)) }
                RowTexts(title, summary, Modifier.weight(1f), muted = muted)
                if (trailing != null) { Spacer(Modifier.width(12.dp)); trailing() }
            }
            if (checked != null) {
                VerticalDivider(Modifier.padding(vertical = 16.dp))
                Box(
                    Modifier.fillMaxHeight().semantics { contentDescription = title }.toggleable(checked, remember { MutableInteractionSource() }, ripple(), role = Role.Switch) { haptics.toggle(it); onChange(it) }
                        .padding(start = 16.dp, end = 20.dp),
                    contentAlignment = Alignment.Center
                ) { RowSwitch(checked) }
            }
        }
    }
}

/** Marks a row that opens a page and has no switch to show it. */
@Composable
fun Chevron() = RowMark(Icons.AutoMirrored.Rounded.KeyboardArrowRight)

/** What a tap on the row does, where it opens nothing. */
@Composable
fun RowMark(icon: ImageVector) = Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)

/** A section's icon: one shape and one colour for all of them. */
@Composable
fun IconBadge(icon: ImageVector, container: Color = MaterialTheme.colorScheme.secondaryContainer, content: Color = MaterialTheme.colorScheme.onSecondaryContainer) =
    Box(Modifier.size(40.dp).clip(CircleShape).background(container), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(22.dp), tint = content)
    }

/** The switch at the top of a page, the only thing there is to a page that is off. */
@Composable
fun MainSwitch(title: String, checked: Boolean, note: String? = null, flash: Boolean = false, onChange: (Boolean) -> Unit) {
    val c = MaterialTheme.colorScheme
    val spec = MaterialTheme.motionScheme.defaultEffectsSpec<Color>()
    // On, but with something else in its place (the note): not lit.
    val lit = checked && note == null
    val container by animateColorAsState(if (lit) c.primaryContainer else c.row, spec, label = "container")
    val content by animateColorAsState(if (lit) c.onPrimaryContainer else if (note != null) c.onSurfaceVariant else c.onSurface, spec, label = "content")
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    val corner by animateDpAsState(if (pressed) 16.dp else 28.dp, MaterialTheme.motionScheme.fastSpatialSpec(), label = "corner")
    val haptics = LocalHapticFeedback.current
    val glow = rememberFlash(flash)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(corner.coerceAtLeast(0.dp))).background(container)
            .drawWithContent { if (glow.value > 0f) drawRect(c.primary, alpha = glow.value * 0.24f); drawContent() }
            .semantics { contentDescription = listOfNotNull(title, note).joinToString(". ") }
            .toggleable(checked, touch, ripple(), role = Role.Switch) { haptics.toggle(it); onChange(it) }
            .heightIn(min = 64.dp).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(if (checked) t("Включено", "On") else t("Выключено", "Off"), style = MaterialTheme.typography.titleMedium, color = content)
            if (note != null) Text(note, style = MaterialTheme.typography.bodyMedium, color = content)
        }
        RowSwitch(checked)
    }
}

// ------------------------------------------------------------------ slider

/** Name and value on one line, the slider under them. */
@Composable
fun SliderRow(
    title: String, value: Int, default: Int, range: IntRange, typed: IntRange, unit: String, place: Place,
    help: String? = null, ends: Pair<String, String>? = null, flash: Boolean = false, live: Boolean = true, onChange: (Int) -> Unit
) = Segment(place, flash) { SliderBlock(title, value, default, range, typed, unit, help, ends, live, onChange) }

/** With [live] off the value is told only when the finger lifts: for a setting that would move the slider itself. */
@Composable
private fun SliderBlock(
    title: String, value: Int, default: Int, range: IntRange, typed: IntRange, unit: String,
    help: String?, ends: Pair<String, String>?, live: Boolean, onChange: (Int) -> Unit
) {
    var local by remember(value) { mutableFloatStateOf(value.toFloat()) }
    var typing by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val c = MaterialTheme.colorScheme
    val shown = local.roundToInt()
    val outside = shown !in range
    fun reset() {
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        local = default.toFloat()
        onChange(default)
    }
    if (typing) ValueDialog(title, shown, default, range, typed, unit, help, { typing = false }) { local = it.toFloat(); onChange(it) }
    Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = if (ends != null) 12.dp else 4.dp)) {
        Row(Modifier.heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            RowTexts(title, null, Modifier.weight(1f), help)
            // The reset button's place is always kept, so the name does not jump under the finger.
            Box(Modifier.size(36.dp)) { ResetButton(title, shown != default, ::reset) }
            // Tap the value to type one, hold it to put back the default.
            Box(
                Modifier.clip(CircleShape).background(if (outside) c.errorContainer else c.inset)
                    .combinedClickable(onClickLabel = t("Ввести число", "Type a number"), onClick = { typing = true }, onLongClick = ::reset)
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text("$shown$unit", style = MaterialTheme.typography.labelLarge, color = if (outside) c.onErrorContainer else c.onSurface)
            }
        }
        // A number typed past the slider's end leaves the thumb at that end.
        Slider(
            local.coerceIn(range.first.toFloat(), range.last.toFloat()),
            {
                // The default is easy to find again by hand.
                if (shown != default && it.roundToInt() == default) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                local = it
                if (live) onChange(it.roundToInt())
            },
            Modifier.semantics { contentDescription = title; stateDescription = "$shown$unit" },
            onValueChangeFinished = { if (!live) onChange(local.roundToInt()) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            track = { state -> SliderTrack(state, range, default) }
        )
        AnimatedVisibility(outside, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            RangeWarning(t("Вне диапазона ползунка: ${range.first}…${range.last}$unit", "Outside the slider: ${range.first}…${range.last}$unit"))
        }
        ends?.let { (low, high) ->
            Row {
                Text(low, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant)
                Text(high, style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ResetButton(title: String, shown: Boolean, onClick: () -> Unit) =
    AnimatedVisibility(shown, enter = fadeIn() + scaleIn(), exit = fadeOut() + scaleOut()) {
        Box(Modifier.size(36.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Replay, t("Сбросить: $title", "Reset $title"), Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

/**
 * Material's track, filled from zero where the range goes both ways, with a dot at the default.
 * The thumb stands clear of both parts, and the far ends keep their stop dots.
 */
@Composable
private fun SliderTrack(state: SliderState, range: IntRange, default: Int) {
    val c = MaterialTheme.colorScheme
    Canvas(Modifier.fillMaxWidth().height(16.dp)) {
        val span = (range.last - range.first).toFloat()
        fun place(value: Float) = ((value - range.first) / span).coerceIn(0f, 1f) * size.width
        val round = size.height / 2f
        val tight = 2.dp.toPx()
        val gap = 8.dp.toPx()
        val thumb = place(state.value)
        val zero = place(0f)
        fun part(from: Float, to: Float, color: Color) {
            if (to - from < 1f) return
            fun corner(x: Float) = CornerRadius((if (x < 1f || x > size.width - 1f) round else tight).coerceAtMost(to - from))
            val left = corner(from)
            val right = corner(to)
            drawPath(Path().apply { addRoundRect(RoundRect(Rect(from, 0f, to, size.height), left, right, right, left)) }, color)
        }
        part(0f, minOf(zero, thumb - gap), c.outlineVariant)
        part(maxOf(zero, thumb + gap), size.width, c.outlineVariant)
        part(zero, thumb - gap, c.primary)
        part(thumb + gap, zero, c.primary)
        val point = 2.dp.toPx()
        fun dot(x: Float) {
            val at = x.coerceIn(round, size.width - round)
            // Not in the thumb's gap.
            if (abs(at - thumb) < gap + point) return
            val filled = at > minOf(zero, thumb) && at < maxOf(zero, thumb)
            drawCircle(if (filled) c.onPrimary else c.primary, point, Offset(at, size.height / 2f))
        }
        dot(size.width)
        if (zero > 0f) dot(0f)
        // Zero shows as the start of the fill already.
        if (default > range.first && default < range.last && default != 0) dot(place(default.toFloat()))
    }
}

/** A line that says a number is not one the slider can stand at. */
@Composable
private fun RangeWarning(text: String) = Row(Modifier.padding(vertical = 4.dp)) {
    Icon(Icons.Rounded.WarningAmber, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
    Spacer(Modifier.width(8.dp))
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

/**
 * Typing a slider's value: any whole number of [typed], with a warning outside the slider's own
 * [range]; a number past [typed] becomes its end. Empty or "-" is not accepted.
 */
@Composable
private fun ValueDialog(
    title: String, value: Int, default: Int, range: IntRange, typed: IntRange, unit: String, help: String?, onDismiss: () -> Unit, onSet: (Int) -> Unit
) {
    // The number comes selected, so typing replaces it; the keyboard opens with the dialog.
    var field by remember { mutableStateOf(TextFieldValue(value.toString(), TextRange(0, value.toString().length))) }
    val text = field.text
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val parsed = text.trim().toIntOrNull()
    fun confirm() {
        parsed?.let { onSet(it.coerceIn(typed)) }
        onDismiss()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                if (help != null) {
                    Text(help, style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(16.dp))
                }
                OutlinedTextField(
                    field, { new -> field = new.copy(text = new.text.filter { it.isDigit() || it == '-' }.take(5)) },
                    Modifier.fillMaxWidth().focusRequester(focus),
                    singleLine = true,
                    suffix = if (unit.isNotEmpty()) ({ Text(unit.trim()) }) else null,
                    isError = parsed == null || parsed !in range,
                    supportingText = { Text(t("от ${range.first} до ${range.last}$unit, по умолчанию $default$unit", "${range.first} to ${range.last}$unit, $default$unit by default")) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { confirm() })
                )
                if (parsed != null && parsed !in range) {
                    RangeWarning(
                        t("Число выходит за диапазон ползунка: вид или анимация могут сломаться.",
                            "The number is outside the slider's range: the look or the animation may break.")
                    )
                    if (parsed !in typed) RangeWarning(
                        parsed.coerceIn(typed).let { t("Дальше $it$unit нельзя — поставится $it$unit.", "No further than $it$unit: $it$unit will be set.") }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(::confirm, enabled = parsed != null) {
                Text(if (parsed != null && parsed !in range) t("Всё равно поставить", "Set anyway") else t("Готово", "Done"))
            }
        },
        dismissButton = { TextButton(onDismiss) { Text(t("Отмена", "Cancel")) } }
    )
}

// ------------------------------------------------------------------ choices

@Composable
fun ChoiceRow(
    title: String, summary: String?, options: List<String>, selected: Int, place: Place, help: String? = null, flash: Boolean = false, onSelect: (Int) -> Unit
) = Segment(place, flash) {
    Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
        RowTexts(title, summary, help = help)
        Spacer(Modifier.height(12.dp))
        ConnectedChoice(options, selected, onSelect)
    }
}

/** A button's text: smaller letters, at a bigger scale of the app, before a cut-off word. */
@Composable
fun ButtonLabel(text: String) {
    val style = MaterialTheme.typography.labelLarge
    Text(text, maxLines = 1, style = style, autoSize = TextAutoSize.StepBased(10.sp, style.fontSize))
}

/** A connected button group: one choice of a few, the checked one turns round. */
@Composable
fun ConnectedChoice(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    val haptics = LocalHapticFeedback.current
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        options.forEachIndexed { i, label ->
            ToggleButton(
                checked = i == selected,
                onCheckedChange = { if (i != selected) { haptics.performHapticFeedback(HapticFeedbackType.SegmentTick); onSelect(i) } },
                modifier = Modifier.weight(1f).semantics { role = Role.RadioButton },
                colors = ToggleButtonDefaults.toggleButtonColors(containerColor = MaterialTheme.colorScheme.inset),
                contentPadding = PaddingValues(horizontal = 8.dp),
                shapes = when (i) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                }
            ) { ButtonLabel(label) }
        }
    }
}

private val TINTS = listOf(
    0 to Txt("Без оттенка", "No tint"), 0xFF8AB4F8.toInt() to Txt("Голубой", "Blue"), 0xFFA8DAB5.toInt() to Txt("Зелёный", "Green"),
    0xFFFDD663.toInt() to Txt("Жёлтый", "Yellow"), 0xFFF6AEA9.toInt() to Txt("Розовый", "Pink"), 0xFFD7AEFB.toInt() to Txt("Сиреневый", "Lilac"),
    0xFF78D9EC.toInt() to Txt("Бирюзовый", "Turquoise"), 0xFFFCAD70.toInt() to Txt("Оранжевый", "Orange")
)

/** A row of colours; 0 is "no tint". */
@Composable
fun TintBlock(title: String, value: Int, onSelect: (Int) -> Unit) = Column(Modifier.padding(vertical = 16.dp)) {
    Text(title, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodyLarge)
    Spacer(Modifier.height(12.dp))
    val swatches = if (TINTS.any { it.first == value }) TINTS else TINTS + (value to Txt("Свой цвет", "Your own colour"))
    // The chosen one is in sight from the start, even at the end of the row.
    val row = rememberLazyListState((swatches.indexOfFirst { it.first == value } - 2).coerceAtLeast(0))
    LazyRow(Modifier.selectableGroup(), row, horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(horizontal = 20.dp)) {
        items(swatches) { (color, name) ->
            val c = MaterialTheme.colorScheme
            Swatch(color == value, { onSelect(color) }, name.toString()) {
                Box(Modifier.fillMaxSize().background(if (color == 0) c.inset else Color(color)), contentAlignment = Alignment.Center) {
                    if (color == 0) Icon(Icons.Rounded.Block, null, Modifier.size(18.dp), tint = c.onSurfaceVariant)
                }
            }
        }
    }
}

/** A round 48 dp choice: the chosen one shrinks into a ring. */
@Composable
fun Swatch(chosen: Boolean, onClick: () -> Unit, label: String, content: @Composable () -> Unit) {
    val c = MaterialTheme.colorScheme
    val inset by animateDpAsState(if (chosen) 5.dp else 0.dp, MaterialTheme.motionScheme.fastSpatialSpec(), label = "inset")
    val haptics = LocalHapticFeedback.current
    Box(
        Modifier.size(48.dp).clip(CircleShape)
            .border(if (chosen) 2.dp else 1.dp, if (chosen) c.primary else c.outline, CircleShape)
            .semantics { contentDescription = label }
            .selectable(chosen, role = Role.RadioButton) { haptics.performHapticFeedback(HapticFeedbackType.SegmentTick); onClick() }
            .padding(inset.coerceAtLeast(0.dp)).clip(CircleShape),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

// ------------------------------------------------------------------ texts between lists

@Composable
fun SectionLabel(text: String, first: Boolean = false) =
    Text(text, Modifier.padding(start = 20.dp, end = 20.dp, top = if (first) 8.dp else 20.dp, bottom = 8.dp).semantics { heading() }, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)

@Composable
fun Footer(text: String) =
    Text(text, Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
fun Intro(text: String) =
    Text(text, Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
