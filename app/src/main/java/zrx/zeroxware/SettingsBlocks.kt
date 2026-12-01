package zrx.zeroxware

import android.content.Intent
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.widget.ImageView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** The rows the catalog leaves to the screen. */
@Composable
internal fun SettingBlock(option: BlockOption, place: Place, flash: Boolean, state: UiState, model: MainViewModel) {
    val values = state.values
    when (option.key) {
        "icon_packs" -> IconPacksBlock(state, model, flash)
        "predictive_back" -> SwitchRow(option.title.toString(), t("Видно, куда вернётесь", "You see where you will return"), state.predictiveBack, place,
            flash = flash, onChange = model::setPredictiveBack)
        "pop_out_editor" -> PopOutEditorRow(place, flash, model)
        "about_banner" -> Segment(place, flash) { AboutBannerBlock(values, model) }
        "about_specs" -> Segment(place, flash) { AboutSpecsBlock(values, model) }
        "flux_colors" -> Segment(place, flash) {
            FluxColors(values.int(FluxIcons.SETTING_COLOR, 0)) { model.set(FeatureCatalog.FLUX_COLOR, it.toString()) }
        }
        "flux_shapes" -> Segment(place, flash) {
            FluxShapes(values.text(FluxIcons.SETTING_SHAPE, FluxIcons.SHAPE_DEFAULT), values.int(FluxIcons.SETTING_RADIUS, FluxIcons.RADIUS_DEFAULT)) {
                model.set(FeatureCatalog.FLUX_SHAPE, it)
            }
        }
        "progress_exclusions" -> Segment(place, flash) { ProgressExclusionsBlock(values) { model.setRaw(ProgressExclusions.SETTING, it) } }
        "bluetooth_devices" -> Segment(place, flash) { BluetoothDevicesBlock(values) { model.setRaw(BluetoothIsland.SETTING_EXCLUDED, it) } }
    }
}

/** A block pinned under the app bar of its page. */
@Composable
internal fun PageHeader(id: String, values: Values, modifier: Modifier) {
    Box(modifier.clip(RoundedCornerShape(28.dp))) {
        when (id) {
            "glass_preview" -> GlassPreview(values)
            "clock_preview" -> ClockPreview(values)
        }
    }
}

@Composable
private fun ClockPreview(values: Values) {
    val on = values.on(Keys.LOCK_CLOCK_ANIME)
    val scale = values.int(Keys.LOCK_CLOCK_SCALE, 100) / 100f
    val date = values.on(Keys.LOCK_CLOCK_DATE)
    val shift = (values.int(Keys.LOCK_CLOCK_OFFSET, 0) / CLOCK_SHIFT_MOST).coerceIn(-1f, 1f)
    Box(
        Modifier.fillMaxWidth().height(136.dp)
            .background(Brush.linearGradient(listOf(Color(0xFF2B2160), Color(0xFF7A4C9A), Color(0xFFF0A27A)))),
        contentAlignment = Alignment.Center
    ) {
        if (!on) Text(t("Системные часы OriginOS", "OriginOS clock"), color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.titleMedium)
        else AndroidView(
            factory = { LockClockView(it).apply { addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> centre() } } },
            update = { it.configure(scale * CLOCK_PREVIEW, date); it.tag = shift; it.centre() },
            modifier = Modifier.fillMaxSize()
        )
    }
}

/** The preview's scale to the lock screen. */
private const val CLOCK_PREVIEW = 0.46f

/** The end of the shift's slider, dp. */
private const val CLOCK_SHIFT_MOST = 120f

/** The clock grows from its top; here it stands in the middle of the preview, and the shift (its tag, -1..1) takes it to the edges. */
private fun LockClockView.centre() {
    val room = ((height - faceHeight - dateHeight) / 2f).coerceAtLeast(0f)
    translationY = room * (1f + 0.9f * (tag as? Float ?: 0f))
}

// ------------------------------------------------------------------ keys

@Composable
private fun PopOutEditorRow(place: Place, flash: Boolean, model: MainViewModel) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { model.refreshValues() }
    LinkRow(t("Настроить на экране", "Edit on screen"), t("Поставьте метки напротив кнопок", "Set the markers opposite the keys"),
        place, flash = flash, trailing = { Chevron() }) { launcher.launch(Intent(context, KeyCalibrationActivity::class.java)) }
}

// ------------------------------------------------------------------ About phone

/** Own texts for the About phone spec rows; an empty field keeps vivo's. */
@Composable
private fun AboutSpecsBlock(values: Values, model: MainViewModel) {
    val saved = AboutSpecs.rows.associate { it.key to (AboutSpecs.decode(values[it.key]) ?: "") }
    // What is typed but not applied outlives leaving the page and turning the phone.
    val texts = saved + model.specsDraft
    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AboutSpecs.rows.forEachIndexed { i, row ->
            OutlinedTextField(texts[row.key].orEmpty(), { model.specsDraft[row.key] = it }, Modifier.fillMaxWidth(),
                label = { Text(row.title.toString()) }, placeholder = { Text(t("Как в системе", "As in the system")) }, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = if (i < AboutSpecs.rows.lastIndex) ImeAction.Next else ImeAction.Done))
        }
        Button({ model.setAboutSpecs(texts) }, Modifier.padding(top = 4.dp).fillMaxWidth().height(48.dp), enabled = texts != saved) {
            Text(t("Применить", "Apply"))
        }
    }
}

/** Preview of the About phone banner with pick and reset buttons. */
@Composable
private fun AboutBannerBlock(values: Values, model: MainViewModel) {
    val context = LocalContext.current
    val stamp = values.text(Keys.ABOUT_BANNER, "0")
    val custom = stamp != "0"
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let(model::setAboutBanner) }
    // A drawable, not an ImageBitmap: a GIF keeps playing in the preview. Decoded off the main
    // thread: a big GIF would stall the screen while it opens.
    val picture by produceState<Drawable?>(null, stamp) {
        value = if (custom) withContext(Dispatchers.IO) { AboutBannerPicture.preview(context) } else null
    }
    Column(Modifier.fillMaxWidth().padding(12.dp)) {
        val frame = Modifier.fillMaxWidth().aspectRatio(AboutBannerHook.WIDTH / AboutBannerHook.HEIGHT.toFloat()).clip(RoundedCornerShape(16.dp))
        if (picture != null) AndroidView({ ImageView(it).apply { scaleType = ImageView.ScaleType.CENTER_CROP } }, frame,
            update = { view ->
                view.setImageDrawable(picture)
                (picture as? AnimatedImageDrawable)?.start()
            })
        else Box(frame.background(Brush.linearGradient(listOf(Color(0xFFE9A24A), Color(0xFF9A3F1E), Color(0xFF2A120B)))), contentAlignment = Alignment.Center) {
            Text(if (custom) t("Картинка задана", "Picture set") else "originOS 7", color = Color.White, style = MaterialTheme.typography.headlineSmall)
        }
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }, Modifier.weight(1f).height(48.dp)) {
                ButtonLabel(if (custom) t("Сменить", "Change") else t("Выбрать картинку", "Choose a picture"))
            }
            if (custom) FilledTonalButton(model::resetAboutBanner, Modifier.weight(1f).height(48.dp)) { ButtonLabel(t("Вернуть OriginOS", "Restore OriginOS")) }
        }
    }
}

// ------------------------------------------------------------------ Flux

/**
 * The Flux colours as OxygenOS's icon panel shows them ("Match wallpaper colour"): one swatch per
 * colour variant of the wallpaper, a circle split on the diagonal into the glyph colour (upper
 * left) and the plate colour (lower right), in the phone's current light or dark mode.
 */
@Composable
private fun FluxColors(value: Int, onSelect: (Int) -> Unit) {
    val context = LocalContext.current
    val dark = ThemedIconColors.isDark(context)
    val swatches = remember(dark) {
        (0 until FluxIcons.COLOR_COUNT).map { runCatching { FluxIcons.colors(context, it, dark) }.getOrDefault(0xFF888888.toInt() to 0xFF444444.toInt()) }
    }
    BlockFrame(t("Цвет", "Colour"), t("Под цвет обоев", "Match wallpaper colour")) {
        swatches.forEachIndexed { i, (plate, glyph) ->
            Swatch(i == value, { onSelect(i) }, "${t("Цвет", "Colour")} ${i + 1}") {
                Box(Modifier.fillMaxSize().drawBehind {
                    drawArc(Color(plate), -45f, 180f, true)
                    drawArc(Color(glyph), 135f, 180f, true)
                })
            }
        }
    }
}

/** OnePlus's shapes drawn as they are, the name of the chosen one under the title. */
@Composable
private fun FluxShapes(value: String, radius: Int, onSelect: (String) -> Unit) {
    val paths = remember(radius) {
        FluxIcons.SHAPES.associateWith { runCatching { FluxIcons.shape(it, radius).asComposePath() }.getOrNull() }
    }
    fun name(shape: String) = when (shape) {
        FluxIcons.SHAPE_SQUARE -> t("Скруглённый квадрат", "Rounded square")
        FluxIcons.SHAPE_OCTAGON -> t("Восьмиугольник", "Octagon")
        FluxIcons.SHAPE_LEAF -> t("Лист", "Leaf")
        FluxIcons.SHAPE_STICKER -> t("Наклейка", "Sticker")
        FluxIcons.SHAPE_PECULIAR -> t("Подушка", "Cushion")
        else -> t("Круг", "Circle")
    }
    val accent = MaterialTheme.colorScheme.primary
    val plain = MaterialTheme.colorScheme.outline
    BlockFrame(t("Форма", "Shape"), name(value)) {
        FluxIcons.SHAPES.forEach { kind ->
            val chosen = kind == value
            val path = paths[kind]
            Swatch(chosen, { onSelect(kind) }, name(kind)) {
                Box(Modifier.size(26.dp).drawBehind {
                    if (path != null) scale(size.width / 150f, size.height / 150f, pivot = Offset.Zero) {
                        drawPath(path, if (chosen) accent else plain)
                    }
                })
            }
        }
    }
}

@Composable
private fun BlockFrame(title: String, summary: String, content: @Composable () -> Unit) = Column(Modifier.padding(vertical = 16.dp)) {
    Text(title, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodyLarge)
    Text(summary, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    // Six of them fill a phone's width; at a bigger scale they scroll.
    Row(Modifier.padding(top = 12.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

// ------------------------------------------------------------------ icon packs

/** Where the icons come from, what that look can change, and the button that puts it on the home screen. */
@Composable
private fun IconPacksBlock(state: UiState, model: MainViewModel, flash: Boolean) {
    val icons = state.icons
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(ROW_GAP)) {
        val rows = when (icons.source) { IconSource.SYSTEM -> 1; IconSource.AOSP_THEMED -> 4; IconSource.PACK -> 3 }
        Segment(Place(0, rows), flash) { IconSourceBlock(icons, model) }
        when (icons.source) {
            IconSource.SYSTEM -> Unit
            IconSource.AOSP_THEMED -> {
                Segment(Place(1, rows)) { TintBlock(t("Цвет", "Colour"), icons.aospTint ?: 0) { model.setAospTint(it.takeIf { c -> c != 0 }) } }
                SliderRow(t("Размер", "Size"), (icons.aospScale * 100).roundToInt(), 100, ThemedIcons.SCALES, ThemedIcons.SCALES_TYPED, "%", Place(2, rows)) { model.setAospScale(it / 100f) }
                SwitchRow(t("Инверсия", "Invert"), t("Тёмная подложка и светлый глиф", "Dark plate and light glyph"), icons.aospInverted, Place(3, rows), onChange = model::setAospInverted)
            }
            IconSource.PACK -> {
                SwitchRow(t("Докрашивать недостающие", "Colour missing icons"), t("Средним цветом набора", "In the pack's average colour"), icons.autoRecolor, Place(1, rows), onChange = model::setAutoRecolor)
                SwitchRow(t("Заменять подложки", "Replace backgrounds"), t("На iconmask.png набора", "With the pack's iconmask.png"), icons.replaceIconBackground, Place(2, rows), onChange = model::setReplaceIconBackground)
            }
        }
        // AOSP icons are pictures of the apps there were: they are drawn again for new ones.
        val ready = icons.source == IconSource.AOSP_THEMED || icons.look != icons.applied
        Button(model::applyIcons, Modifier.padding(top = 16.dp).fillMaxWidth().height(56.dp), enabled = !icons.loading && !icons.applying && ready) {
            if (icons.applying) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)) }
            Text(if (icons.applying) t("Применяю…", "Applying…") else t("Применить", "Apply"))
        }
        if (icons.applying) LinearProgressIndicator({ icons.progress }, Modifier.padding(vertical = 12.dp).fillMaxWidth())
        Spacer(Modifier.height(16.dp))
        LinkRow(t("Стиль значков vivo", "vivo icon style"), t("Настройки рабочего стола", "Home screen settings"), Place.ALONE, trailing = { RowMark(Icons.AutoMirrored.Rounded.OpenInNew) }) {
            runCatching { context.startActivity(Intent().setClassName("com.bbk.launcher2", "com.bbk.launcher2.settings.iconstyle.IconStyleDeformSetting")) }
        }
    }
}

@Composable
private fun IconSourceBlock(icons: IconPackState, model: MainViewModel) {
    val sources = buildList {
        add(Triple(t("Системные", "System"), IconSource.SYSTEM, null as IconPack?))
        add(Triple("AOSP", IconSource.AOSP_THEMED, null))
        icons.packs.forEach { add(Triple(it.label, IconSource.PACK, it)) }
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        LazyRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(horizontal = 20.dp)) {
            items(sources) { (label, source, pack) ->
                val on = icons.source == source && (pack == null || icons.selected?.packageName == pack.packageName)
                FilterChip(on, {
                    when (source) {
                        IconSource.SYSTEM -> model.selectSystem()
                        IconSource.AOSP_THEMED -> model.selectAospThemed()
                        IconSource.PACK -> pack?.let(model::select)
                    }
                }, { Text(label) })
            }
        }
        val preview = icons.coverage?.preview.orEmpty()
        if (preview.isNotEmpty()) {
            LazyRow(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(horizontal = 20.dp)) {
                items(preview.take(10)) { drawable ->
                    val bitmap = remember(drawable) { runCatching { drawable.toBitmap(144, 144).asImageBitmap() }.getOrNull() }
                    if (bitmap != null) Image(bitmap, null, Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)))
                }
            }
            icons.coverage?.let {
                Text(t("Покрытие: ${it.mapped} из ${it.total}", "Coverage: ${it.mapped} of ${it.total}"), Modifier.padding(start = 20.dp, top = 8.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
