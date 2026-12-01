@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package zrx.zeroxware

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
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
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/*
 * The rows every page is made of: segments of a rounded list, 2 dp apart, round at the list's ends
 * and tight between, which round up fully while pressed.
 */

/** Gap between two segments. */
val ROW_GAP = 2.dp
private val OUTER = 24.dp
private val INNER = 4.dp
private val ROW_PADDING = PaddingValues(horizontal = 20.dp, vertical = 14.dp)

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

/** A segment; [flash] turns true when search has brought the user to it. */
@Composable
fun Segment(place: Place, flash: Boolean = false, pressed: Boolean = false, content: @Composable () -> Unit) {
    val shape = segmentShape(place, pressed)
    val c = MaterialTheme.colorScheme
    val glow = remember { Animatable(0f) }
    LaunchedEffect(flash) {
        if (!flash) return@LaunchedEffect
        repeat(2) { glow.animateTo(1f, tween(300)); glow.animateTo(0f, tween(500)) }
    }
    Box(
        Modifier.fillMaxWidth().clip(shape).background(c.row).drawWithContent {
            if (glow.value > 0f) drawRect(c.primary, alpha = glow.value * 0.24f)
            drawContent()
        }
    ) { CompositionLocalProvider(LocalContentColor provides c.onSurface, content = content) }
}

@Composable
private fun RowTexts(title: String, summary: String?, modifier: Modifier = Modifier, help: String? = null) {
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyLarge)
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
                .clickable(onClickLabel = t("Подробнее", "More"), role = Role.Button) { scope.launch { tooltip.show() } },
            contentAlignment = Alignment.Center
        ) { Icon(Icons.Outlined.Info, t("Подробнее", "More"), Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun RowSwitch(checked: Boolean, onChange: ((Boolean) -> Unit)? = null, modifier: Modifier = Modifier) =
    Switch(checked, onChange, modifier, thumbContent = if (checked) ({ Icon(Icons.Rounded.Check, null, Modifier.size(SwitchDefaults.IconSize)) }) else null)

@Composable
fun SwitchRow(title: String, summary: String?, checked: Boolean, place: Place, help: String? = null, flash: Boolean = false, onChange: (Boolean) -> Unit) {
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    val haptics = LocalHapticFeedback.current
    Segment(place, flash, pressed) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 72.dp)
                .toggleable(checked, touch, ripple(), role = Role.Switch) { haptics.toggle(it); onChange(it) }
                .padding(ROW_PADDING),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RowTexts(title, summary, Modifier.weight(1f).padding(end = 16.dp), help)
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
    title: String, summary: String?, place: Place, icon: ImageVector? = null, checked: Boolean? = null, flash: Boolean = false,
    onChange: (Boolean) -> Unit = {}, trailing: (@Composable RowScope.() -> Unit)? = null, onClick: () -> Unit
) {
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    val haptics = LocalHapticFeedback.current
    Segment(place, flash, pressed) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).fillMaxHeight().heightIn(min = 72.dp).clickable(touch, ripple(), role = Role.Button, onClick = onClick).padding(ROW_PADDING),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (icon != null) { IconBadge(icon); Spacer(Modifier.width(16.dp)) }
                RowTexts(title, summary, Modifier.weight(1f))
                trailing?.invoke(this)
            }
            if (checked != null) {
                VerticalDivider(Modifier.padding(vertical = 18.dp))
                Box(
                    Modifier.fillMaxHeight().toggleable(checked, remember { MutableInteractionSource() }, ripple(), role = Role.Switch) { haptics.toggle(it); onChange(it) }
                        .padding(start = 16.dp, end = 20.dp),
                    contentAlignment = Alignment.Center
                ) { RowSwitch(checked) }
            }
        }
    }
}

/** A section's icon: one shape and one colour for all of them. */
@Composable
fun IconBadge(icon: ImageVector, container: Color = MaterialTheme.colorScheme.secondaryContainer, content: Color = MaterialTheme.colorScheme.onSecondaryContainer) =
    Box(Modifier.size(40.dp).clip(CircleShape).background(container), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(22.dp), tint = content)
    }

/** The switch at the top of a page, the only thing there is to a page that is off. */
@Composable
fun MainSwitch(checked: Boolean, onChange: (Boolean) -> Unit) {
    val c = MaterialTheme.colorScheme
    val spec = MaterialTheme.motionScheme.defaultEffectsSpec<Color>()
    val container by animateColorAsState(if (checked) c.primaryContainer else c.row, spec, label = "container")
    val content by animateColorAsState(if (checked) c.onPrimaryContainer else c.onSurface, spec, label = "content")
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    val corner by animateDpAsState(if (pressed) 20.dp else 36.dp, MaterialTheme.motionScheme.fastSpatialSpec(), label = "corner")
    val haptics = LocalHapticFeedback.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(corner.coerceAtLeast(0.dp))).background(container)
            .toggleable(checked, touch, ripple(), role = Role.Switch) { haptics.toggle(it); onChange(it) }
            .heightIn(min = 72.dp).padding(start = 24.dp, end = 20.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(if (checked) t("Включено", "On") else t("Выключено", "Off"), Modifier.weight(1f).padding(end = 16.dp), style = MaterialTheme.typography.titleMedium, color = content)
        RowSwitch(checked)
    }
}

// ------------------------------------------------------------------ slider

/** Name and value on one line, the slider under them. */
@Composable
fun SliderRow(
    title: String, value: Int, default: Int, range: IntRange, typed: IntRange, unit: String, place: Place,
    help: String? = null, ends: Pair<String, String>? = null, flash: Boolean = false, onChange: (Int) -> Unit
) = Segment(place, flash) { SliderBlock(title, value, default, range, typed, unit, help, ends, onChange) }

@Composable
fun SliderBlock(
    title: String, value: Int, default: Int, range: IntRange, typed: IntRange, unit: String,
    help: String? = null, ends: Pair<String, String>? = null, onChange: (Int) -> Unit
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
            AnimatedVisibility(shown != default, enter = fadeIn() + scaleIn(), exit = fadeOut() + scaleOut()) {
                Box(Modifier.size(36.dp).clip(CircleShape).clickable(role = Role.Button, onClick = ::reset), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Replay, t("Сбросить", "Reset"), Modifier.size(18.dp), tint = c.onSurfaceVariant)
                }
            }
            // Tap the value to type one, hold it to put back the default (vivo's own look).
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
                onChange(it.roundToInt())
            },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            track = { state ->
                val colors = SliderDefaults.colors(inactiveTrackColor = c.inset)
                // A slider that goes both ways fills from its middle.
                if (range.first < 0 && range.last == -range.first) SliderDefaults.CenteredTrack(state, colors = colors)
                else SliderDefaults.Track(state, colors = colors)
            }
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
                    supportingText = { Text(t("${range.first}…${range.last}$unit, у vivo $default$unit", "${range.first}…${range.last}$unit, vivo's is $default$unit")) },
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
    Column(Modifier.padding(ROW_PADDING)) {
        RowTexts(title, summary, help = help)
        Spacer(Modifier.height(10.dp))
        ConnectedChoice(options, selected, onSelect)
    }
}

/** A connected button group: one choice of a few, the checked one turns round. */
@Composable
fun ConnectedChoice(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    val haptics = LocalHapticFeedback.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        options.forEachIndexed { i, label ->
            ToggleButton(
                checked = i == selected,
                onCheckedChange = { if (i != selected) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick); onSelect(i) },
                modifier = Modifier.weight(1f),
                colors = ToggleButtonDefaults.toggleButtonColors(containerColor = MaterialTheme.colorScheme.inset),
                contentPadding = PaddingValues(horizontal = 8.dp),
                shapes = when (i) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                }
            ) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}

private val TINTS = listOf(0, 0xFF8AB4F8.toInt(), 0xFFA8DAB5.toInt(), 0xFFFDD663.toInt(), 0xFFF6AEA9.toInt(), 0xFFD7AEFB.toInt(), 0xFF78D9EC.toInt(), 0xFFFCAD70.toInt())

/** A row of colours; 0 is "no tint". */
@Composable
fun TintBlock(title: String, value: Int, onSelect: (Int) -> Unit) = Column(Modifier.padding(vertical = 14.dp)) {
    Text(title, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodyLarge)
    Spacer(Modifier.height(12.dp))
    val swatches = if (value != 0 && value !in TINTS) TINTS + value else TINTS
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(horizontal = 18.dp)) {
        items(swatches) { color ->
            val c = MaterialTheme.colorScheme
            Swatch(color == value, { onSelect(color) }, if (color == 0) t("Без оттенка", "No tint") else "#%06X".format(color and 0xFFFFFF)) {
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
    val ring = MaterialTheme.colorScheme.primary
    val inset by animateDpAsState(if (chosen) 5.dp else 0.dp, MaterialTheme.motionScheme.fastSpatialSpec(), label = "inset")
    val haptics = LocalHapticFeedback.current
    Box(
        Modifier.size(44.dp).clip(CircleShape)
            .then(if (chosen) Modifier.border(2.dp, ring, CircleShape) else Modifier)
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
    Text(text, Modifier.padding(start = 20.dp, end = 20.dp, top = if (first) 8.dp else 20.dp, bottom = 10.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)

@Composable
fun Footer(text: String) =
    Text(text, Modifier.padding(start = 20.dp, end = 20.dp, top = 10.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
fun Intro(text: String) =
    Text(text, Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 10.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** A switch inside a block, without a segment of its own. */
@Composable
fun InlineSwitch(title: String, summary: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    val haptics = LocalHapticFeedback.current
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch) { haptics.toggle(it); onChange(it) }.padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RowTexts(title, summary, Modifier.weight(1f).padding(end = 16.dp))
        RowSwitch(checked)
    }
}
