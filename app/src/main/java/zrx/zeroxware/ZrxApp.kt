@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package zrx.zeroxware

import android.content.Intent
import android.content.res.AssetManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.aspectRatio
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.drawable.toBitmap
import androidx.graphics.shapes.RoundedPolygon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

// ------------------------------------------------------------------ theme

private const val FLEX_FONT = "fonts/GoogleSansFlex-VariableFont_GRAD,ROND,opsz,slnt,wdth,wght.ttf"

/** The system's Roboto Flex: the same variable axes as Google Sans Flex, and Cyrillic, which that lacks. */
private val ROBOTO_FLEX = java.io.File("/system/fonts/RobotoFlex-Regular.ttf")

/**
 * A flexible face at the given width and roundness, one instance per weight. Russian text needs
 * Roboto Flex: Google Sans Flex has Latin only, and mixing it with a fallback face breaks the type.
 */
private fun flexFamily(assets: AssetManager, width: Float, round: Float, weights: List<Int>): FontFamily? = runCatching {
    val roboto = ROBOTO_FLEX.canRead()
    FontFamily(weights.map { w ->
        if (roboto) Font(ROBOTO_FLEX, FontWeight(w), FontStyle.Normal,
            FontVariation.Settings(FontVariation.weight(w), FontVariation.width(width)))
        else Font(FLEX_FONT, assets, FontWeight(w), FontStyle.Normal,
            FontVariation.Settings(FontVariation.weight(w), FontVariation.width(width), FontVariation.Setting("ROND", round)))
    })
}.getOrNull()

/** Expressive type: wide, round display faces over a plain reading face. */
private fun expressiveType(assets: AssetManager): Typography {
    val base = Typography()
    val display = flexFamily(assets, 118f, 100f, listOf(500, 700, 800)) ?: return base
    val body = flexFamily(assets, 100f, 30f, listOf(400, 500, 600)) ?: FontFamily.Default
    return base.copy(
        displayLarge = base.displayLarge.copy(fontFamily = display, fontWeight = FontWeight(800)),
        displayMedium = base.displayMedium.copy(fontFamily = display, fontWeight = FontWeight(800)),
        displaySmall = base.displaySmall.copy(fontFamily = display, fontWeight = FontWeight(700)),
        headlineLarge = base.headlineLarge.copy(fontFamily = display, fontWeight = FontWeight(700)),
        headlineMedium = base.headlineMedium.copy(fontFamily = display, fontWeight = FontWeight(700)),
        headlineSmall = base.headlineSmall.copy(fontFamily = display, fontWeight = FontWeight(700)),
        titleLarge = base.titleLarge.copy(fontFamily = display, fontWeight = FontWeight(700)),
        titleMedium = base.titleMedium.copy(fontFamily = display, fontWeight = FontWeight(700)),
        titleSmall = base.titleSmall.copy(fontFamily = display, fontWeight = FontWeight(700)),
        bodyLarge = base.bodyLarge.copy(fontFamily = body),
        bodyMedium = base.bodyMedium.copy(fontFamily = body),
        bodySmall = base.bodySmall.copy(fontFamily = body),
        labelLarge = base.labelLarge.copy(fontFamily = display, fontWeight = FontWeight(700)),
        labelMedium = base.labelMedium.copy(fontFamily = display, fontWeight = FontWeight(700)),
        labelSmall = base.labelSmall.copy(fontFamily = display, fontWeight = FontWeight(700))
    )
}

/** ZeroXWare's own palette when wallpaper colours are off: violet with a lime accent. */
private val ZeroXLight = lightColorScheme(
    primary = Color(0xFF6A3FD8), onPrimary = Color.White, primaryContainer = Color(0xFFE6DAFF), onPrimaryContainer = Color(0xFF250066),
    secondary = Color(0xFF5E5A73), secondaryContainer = Color(0xFFE4DEF8), onSecondaryContainer = Color(0xFF1B182C),
    tertiary = Color(0xFF3F6A00), onTertiary = Color.White, tertiaryContainer = Color(0xFFC6F27A), onTertiaryContainer = Color(0xFF102000),
    background = Color(0xFFFCF8FF), surface = Color(0xFFFCF8FF), surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF6F1FD), surfaceContainer = Color(0xFFF0EBF8), surfaceContainerHigh = Color(0xFFEAE5F2),
    surfaceContainerHighest = Color(0xFFE4DFEC), onSurface = Color(0xFF1C1A23), onSurfaceVariant = Color(0xFF494553),
    outline = Color(0xFF7A7585), outlineVariant = Color(0xFFCAC4D5)
)

private val ZeroXDark = darkColorScheme(
    primary = Color(0xFFCBB8FF), onPrimary = Color(0xFF3A0092), primaryContainer = Color(0xFF5225C0), onPrimaryContainer = Color(0xFFE6DAFF),
    secondary = Color(0xFFC8C2DC), secondaryContainer = Color(0xFF47435A), onSecondaryContainer = Color(0xFFE4DEF8),
    tertiary = Color(0xFFABD561), onTertiary = Color(0xFF1F3700), tertiaryContainer = Color(0xFF2F5000), onTertiaryContainer = Color(0xFFC6F27A),
    background = Color(0xFF131119), surface = Color(0xFF131119), surfaceContainerLowest = Color(0xFF0E0C14),
    surfaceContainerLow = Color(0xFF1C1A22), surfaceContainer = Color(0xFF201E27), surfaceContainerHigh = Color(0xFF2B2832),
    surfaceContainerHighest = Color(0xFF36333D), onSurface = Color(0xFFE6E0EE), onSurfaceVariant = Color(0xFFCAC4D5),
    outline = Color(0xFF948E9F), outlineVariant = Color(0xFF494553)
)

@Composable
fun ZeroXTheme(dark: Boolean, wallpaperColours: Boolean, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val scheme: ColorScheme = when {
        wallpaperColours && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> ZeroXDark
        else -> ZeroXLight
    }
    val type = remember { expressiveType(context.assets) }
    MaterialExpressiveTheme(colorScheme = scheme, motionScheme = MotionScheme.expressive(), typography = type, content = content)
}

// ------------------------------------------------------------------ app

private class Tab(val title: Txt, val icon: ImageVector)

private val tabs = listOf(
    Tab(Txt("Главная", "Home"), Icons.Rounded.Home),
    Tab(Txt("Приложение", "App"), Icons.Rounded.Settings)
)

/** Shapes the category icons sit in, one per category, so each section is recognisable. */
private val categoryShapes: List<RoundedPolygon> = listOf(
    MaterialShapes.Cookie9Sided, MaterialShapes.Clover4Leaf, MaterialShapes.Sunny, MaterialShapes.Cookie6Sided,
    MaterialShapes.SoftBurst, MaterialShapes.Puffy, MaterialShapes.Flower, MaterialShapes.Gem
)

@Composable
private fun containerColors(index: Int): Pair<Color, Color> {
    val c = MaterialTheme.colorScheme
    return when (index % 3) {
        0 -> c.primaryContainer to c.onPrimaryContainer
        1 -> c.tertiaryContainer to c.onTertiaryContainer
        else -> c.secondaryContainer to c.onSecondaryContainer
    }
}

@Composable
fun ZrxApp(state: UiState, model: MainViewModel) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    val open = openId?.let(FeatureCatalog::category)
    BackHandler(open != null) { openId = null }
    BackHandler(open == null && tab != 0) { tab = 0 }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        snackbar.showSnackbar(message.take(300))
        model.dismissMessage()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0),
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = { RestartButtons(state, model) },
        bottomBar = {
            AnimatedVisibility(open == null, enter = fadeIn(), exit = fadeOut()) {
                ShortNavigationBar {
                    tabs.forEachIndexed { index, item ->
                        ShortNavigationBarItem(
                            selected = tab == index,
                            onClick = { tab = index },
                            icon = { Icon(item.icon, null) },
                            label = { Text(item.title.toString()) }
                        )
                    }
                }
            }
        }
    ) { padding ->
        AnimatedContent(
            targetState = open?.id ?: "tab:$tab",
            modifier = Modifier.padding(bottom = padding.calculateBottomPadding()),
            transitionSpec = {
                val deeper = !targetState.startsWith("tab:")
                if (deeper) (slideInHorizontally { it / 3 } + fadeIn()) togetherWith (slideOutHorizontally { -it / 6 } + fadeOut())
                else (slideInHorizontally { -it / 6 } + fadeIn()) togetherWith (slideOutHorizontally { it / 3 } + fadeOut())
            },
            label = "screen"
        ) { target ->
            val category = FeatureCatalog.category(target)
            when {
                category != null -> CategoryScreen(category, state, model) { openId = null }
                target == "tab:1" -> AppScreen(state, model)
                else -> HomeScreen(state, model) { openId = it }
            }
        }
    }
}

@Composable
private fun RestartButtons(state: UiState, model: MainViewModel) {
    AnimatedVisibility(state.pendingRestart.isNotEmpty(), enter = scaleIn() + fadeIn(), exit = scaleOut() + fadeOut()) {
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            state.pendingRestart.sortedBy { it.ordinal }.forEach { target ->
                val busy = state.restarting == target
                ExtendedFloatingActionButton(
                    onClick = { if (state.restarting == null) model.restart(target) },
                    icon = { if (busy) LoadingIndicator(Modifier.size(24.dp)) else Icon(Icons.Rounded.RestartAlt, null) },
                    text = { Text(t("Перезапустить ${target.title}", "Restart ${target.title}")) }
                )
            }
        }
    }
}

/** A tab or a section: large flexible title that collapses as the list scrolls. */
@Composable
private fun Page(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    titleContent: (@Composable () -> Unit)? = null,
    titleCentered: Boolean = false,
    /** Extra height of the expanded app bar, for a title bigger than the headline style. */
    expandedExtra: Dp = 0.dp,
    content: LazyListScope.() -> Unit
) {
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            LargeFlexibleTopAppBar(
                title = { titleContent?.invoke() ?: Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                subtitle = subtitle?.let { { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis) } },
                navigationIcon = {
                    if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, t("Назад", "Back")) }
                },
                titleHorizontalAlignment = if (titleCentered) Alignment.CenterHorizontally else Alignment.Start,
                expandedHeight = (if (subtitle != null) TopAppBarDefaults.LargeFlexibleAppBarWithSubtitleExpandedHeight
                    else TopAppBarDefaults.LargeFlexibleAppBarWithoutSubtitleExpandedHeight) + expandedExtra,
                scrollBehavior = scroll,
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface, scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer)
            )
        }
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = padding.calculateTopPadding() + 4.dp, bottom = 120.dp),
            verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            content = content
        )
    }
}

@Composable
private fun SectionLabel(text: String) =
    Text(text, Modifier.padding(start = 8.dp, top = 20.dp, bottom = 8.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)

@Composable
private fun Footer(text: String) =
    Text(text, Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

// ------------------------------------------------------------------ home

@Composable
private fun HomeScreen(state: UiState, model: MainViewModel, open: (String) -> Unit) {
    val categories = FeatureCatalog.categories
    val enabled = FeatureCatalog.categories.sumOf { cat -> cat.features.count { state.values.on(it.key, it.default) && it.visible(state.values) } }
    val total = FeatureCatalog.categories.sumOf { it.features.size }
    var query by rememberSaveable { mutableStateOf("") }
    val shown = if (query.isBlank()) categories else categories.filter { cat ->
        val q = query.trim().lowercase()
        listOf(cat.title.ru, cat.title.en, cat.summary.ru, cat.summary.en).any { q in it.lowercase() } ||
            cat.options.any { q in it.title.ru.lowercase() || q in it.title.en.lowercase() }
    }
    Page("ZeroXWare", "v${BuildConfig.VERSION_NAME} · vivo X300 · OriginOS 7", titleContent = { GlitchTitle("ZeroXWare") },
        titleCentered = true, expandedExtra = 24.dp) {
        item { Hero(enabled, total) }
        item { Spacer(Modifier.height(8.dp)) }
        item { StatusRow(state, model) }
        item {
            OutlinedTextField(
                query, { query = it },
                Modifier.fillMaxWidth().padding(top = 16.dp),
                placeholder = { Text(t("Найти функцию", "Find a feature")) },
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                trailingIcon = { if (query.isNotEmpty()) IconButton({ query = "" }) { Icon(Icons.Rounded.Close, t("Очистить", "Clear")) } },
                singleLine = true,
                shape = CircleShape,
                keyboardOptions = KeyboardOptions.Default
            )
        }
        item { SectionLabel(t("Разделы", "Sections")) }
        shown.chunked(2).forEach { pair ->
            item(key = "row:${pair.first().id}") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                    pair.forEach { cat ->
                        CategoryCard(categories.indexOf(cat), cat, state, Modifier.weight(1f)) { open(cat.id) }
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        item { SectionLabel(t("Быстро", "Quick")) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
                FilledTonalButton({ model.restart(Restart.LAUNCHER) }, Modifier.weight(1f).height(56.dp),
                    shape = RoundedCornerShape(topStart = 28.dp, bottomStart = 28.dp, topEnd = 8.dp, bottomEnd = 8.dp)) {
                    Icon(Icons.Rounded.Home, null); Spacer(Modifier.width(8.dp)); Text(t("Рабочий стол", "Home screen"))
                }
                FilledTonalButton({ model.restart(Restart.SYSTEMUI) }, Modifier.weight(1f).height(56.dp),
                    shape = RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp, topEnd = 28.dp, bottomEnd = 28.dp)) {
                    Icon(Icons.Rounded.RestartAlt, null); Spacer(Modifier.width(8.dp)); Text("SystemUI")
                }
            }
        }
    }
}

@Composable
private fun Hero(enabled: Int, total: Int) {
    val c = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(36.dp), color = c.primaryContainer, contentColor = c.onPrimaryContainer, modifier = Modifier.fillMaxWidth()) {
        Box {
            // A large soft shape behind the numbers.
            Box(
                Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 6.dp).size(150.dp)
                    .clip(MaterialShapes.Cookie12Sided.toShape()).background(c.primary.copy(alpha = 0.14f))
            )
            Column(Modifier.padding(24.dp)) {
                Text(t("Включено", "Enabled"), style = MaterialTheme.typography.labelLarge)
                Row(verticalAlignment = Alignment.Bottom) {
                    Text("$enabled", style = MaterialTheme.typography.displayLarge, color = c.primary)
                    Spacer(Modifier.width(10.dp))
                    Text(t("из $total функций", "of $total features"), Modifier.padding(bottom = 12.dp), style = MaterialTheme.typography.titleMedium)
                }
                Spacer(Modifier.height(12.dp))
                LinearWavyProgressIndicator({ if (total == 0) 0f else enabled.toFloat() / total }, Modifier.fillMaxWidth(), color = c.primary, trackColor = c.primary.copy(alpha = 0.2f))
            }
        }
    }
}

@Composable
private fun StatusRow(state: UiState, model: MainViewModel) {
    val scopeOk = state.moduleActive == true && state.scopeStatus.contains("предоставлен")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusChip("Root", state.root, when (state.root) { true -> t("есть", "granted"); false -> t("нет", "denied"); null -> "…" },
            MaterialShapes.Cookie9Sided, Modifier.weight(1f)) { model.checkRoot() }
        StatusChip("Vector", state.moduleActive, if (state.moduleActive == true) t("активен", "active") else t("выключен", "off"),
            MaterialShapes.Clover4Leaf, Modifier.weight(1f), null)
        StatusChip("Scope", if (state.moduleActive == true) scopeOk else null, if (scopeOk) t("выдан", "granted") else t("запросить", "request"),
            MaterialShapes.Sunny, Modifier.weight(1f)) { model.requestVectorScope() }
    }
}

@Composable
private fun StatusChip(title: String, ok: Boolean?, value: String, shape: RoundedPolygon, modifier: Modifier, onClick: (() -> Unit)?) {
    val c = MaterialTheme.colorScheme
    val (container, content) = when (ok) {
        true -> c.tertiaryContainer to c.onTertiaryContainer
        false -> c.errorContainer to c.onErrorContainer
        null -> c.surfaceContainerHigh to c.onSurfaceVariant
    }
    Surface(
        onClick = onClick ?: {}, enabled = onClick != null, modifier = modifier, shape = RoundedCornerShape(24.dp),
        color = container, contentColor = content
    ) {
        Column(Modifier.padding(14.dp)) {
            Box(Modifier.size(36.dp).clip(shape.toShape()).background(content), contentAlignment = Alignment.Center) {
                Icon(when (ok) { true -> Icons.Rounded.Check; false -> Icons.Rounded.Close; null -> Icons.Rounded.Security }, null, Modifier.size(20.dp), tint = container)
            }
            Spacer(Modifier.height(10.dp))
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(value, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun CategoryCard(index: Int, category: Category, state: UiState, modifier: Modifier, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val (container, content) = containerColors(index)
    val on = category.features.count { state.values.on(it.key, it.default) }
    Surface(onClick = onClick, modifier = modifier.height(196.dp), shape = RoundedCornerShape(32.dp), color = c.surfaceContainerHigh) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Box(Modifier.size(56.dp).clip(categoryShapes[index % categoryShapes.size].toShape()).background(container), contentAlignment = Alignment.Center) {
                    Icon(category.icon, null, Modifier.size(26.dp), tint = content)
                }
                Spacer(Modifier.weight(1f))
                if (category.features.isNotEmpty()) {
                    Surface(shape = CircleShape, color = if (on > 0) c.primary else c.surfaceContainerHighest, contentColor = if (on > 0) c.onPrimary else c.onSurfaceVariant) {
                        Text("$on/${category.features.size}", Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            Text(category.title.toString(), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            Text(category.summary.toString(), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

// ------------------------------------------------------------------ category

@Composable
private fun CategoryScreen(category: Category, state: UiState, model: MainViewModel, onBack: () -> Unit) {
    Page(category.title.toString(), category.summary.toString(), onBack) {
        categoryContent(category, state, model)
    }
}

private fun LazyListScope.categoryContent(category: Category, state: UiState, model: MainViewModel) {
    category.groups.forEachIndexed { groupIndex, group ->
        val options = group.options.filter { it.visible(state.values) }
        if (options.isEmpty()) return@forEachIndexed
        group.title?.let { title -> item(key = "${category.id}:title:$groupIndex") { SectionLabel(title.toString()) } }
        options.forEachIndexed { index, option ->
            item(key = "${category.id}:${option.key}") { OptionItem(option, index, options.size, state, model) }
        }
        group.footer?.let { footer -> item(key = "${category.id}:footer:$groupIndex") { Footer(footer.toString()) } }
    }
}

/** A segment of a grouped list: rounded ends for the first and last, tight corners between. */
@Composable
private fun segmentShape(index: Int, count: Int): Shape = ListItemDefaults.segmentedShapes(index, count).shape

@Composable
private fun OptionItem(option: Option, index: Int, count: Int, state: UiState, model: MainViewModel) {
    val values = state.values
    when (option) {
        is SwitchOption -> SwitchItem(option.title.toString(), option.summary?.toString(), values.on(option.key, option.default), index, count) {
            model.set(option, if (it) "1" else "0")
        }
        is SliderOption -> SliderItem(option.title.toString(), option.summary?.toString(), values.int(option.key, option.default), option.default,
            option.range, option.typed, option.unit, option.ends?.let { it.first.toString() to it.second.toString() }, index, count) {
            model.set(option, it.toString())
        }
        is ChoiceOption -> {
            val current = values.text(option.key, option.default)
            ChoiceItem(option.title.toString(), option.summary?.toString(), option.choices.map { it.title.toString() },
                option.choices.indexOfFirst { it.value == current }, index, count) { model.set(option, option.choices[it].value) }
        }
        is TintOption -> TintItem(option.title.toString(), values.int(option.key, 0), index, count) { model.set(option, it.toString()) }
        is BlockOption -> when (option.key) {
            "icon_packs" -> Segment(index, count) { IconPacksBlock(state, model) }
            "predictive_back" -> SwitchItem(t("Предиктивный жест «назад»", "Predictive back gesture"),
                t("Анимация предпросмотра при жесте назад; значение проверяется после записи", "Preview animation on the back gesture; verified after writing"),
                state.predictiveBack, index, count, model::setPredictiveBack)
            "pop_out_editor" -> PopOutEditorItem(index, count, model)
            "clock_preview" -> Segment(index, count) { ClockPreview(values) }
            "about_banner" -> Segment(index, count) { AboutBannerBlock(values, model) }
            "about_specs" -> Segment(index, count) { AboutSpecsBlock(values, model) }
            "glass_preview" -> Segment(index, count) { GlassPreview(values) }
            "flux_colors" -> FluxColorsItem(values.int(FluxIcons.SETTING_COLOR, 0), index, count) { model.set(FeatureCatalog.FLUX_COLOR, it.toString()) }
            "flux_shapes" -> FluxShapesItem(values.text(FluxIcons.SETTING_SHAPE, FluxIcons.SHAPE_DEFAULT), values.int(FluxIcons.SETTING_RADIUS, FluxIcons.RADIUS_DEFAULT), index, count) {
                model.set(FeatureCatalog.FLUX_SHAPE, it)
            }
            "progress_exclusions" -> Segment(index, count) { ProgressExclusionsBlock(values) { model.setRaw(ProgressExclusions.SETTING, it) } }
            "bluetooth_devices" -> Segment(index, count) { BluetoothDevicesBlock(values) { model.setRaw(BluetoothIsland.SETTING_EXCLUDED, it) } }
        }
    }
}

@Composable
private fun Segment(index: Int, count: Int, content: @Composable () -> Unit) =
    Surface(shape = segmentShape(index, count), color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth(), content = content)

@Composable
private fun SwitchItem(title: String, summary: String?, checked: Boolean, index: Int, count: Int, onChange: (Boolean) -> Unit) =
    SegmentedListItem(
        checked = checked,
        onCheckedChange = onChange,
        shapes = ListItemDefaults.segmentedShapes(index, count),
        supportingContent = summary?.let { { Text(it) } },
        trailingContent = {
            Switch(checked, null, thumbContent = {
                Icon(if (checked) Icons.Rounded.Check else Icons.Rounded.Close, null, Modifier.size(SwitchDefaults.IconSize))
            })
        }
    ) { Text(title) }

@Composable
private fun SliderItem(
    title: String, summary: String?, value: Int, default: Int, range: IntRange, typed: IntRange, unit: String, ends: Pair<String, String>?,
    index: Int, count: Int, onChange: (Int) -> Unit
) {
    var local by remember(value) { mutableFloatStateOf(value.toFloat()) }
    var typing by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val changed = local.toInt() != default
    val outside = local.toInt() !in range
    if (typing) ValueDialog(title, local.toInt(), default, range, typed, unit, { typing = false }) { local = it.toFloat(); onChange(it) }
    Segment(index, count) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = if (ends != null) 12.dp else 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.bodyLarge)
                    summary?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                Spacer(Modifier.width(12.dp))
                // Tap the value to type one, hold it to put back the default (vivo's own look).
                Surface(
                    Modifier.clip(CircleShape).combinedClickable(
                        onClick = { typing = true },
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            local = default.toFloat()
                            onChange(default)
                        }
                    ),
                    shape = CircleShape,
                    color = when {
                        outside -> MaterialTheme.colorScheme.errorContainer
                        changed -> MaterialTheme.colorScheme.primaryContainer
                        else -> MaterialTheme.colorScheme.secondaryContainer
                    }
                ) {
                    Text("${local.toInt()}$unit", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelLarge,
                        color = when {
                            outside -> MaterialTheme.colorScheme.onErrorContainer
                            changed -> MaterialTheme.colorScheme.onPrimaryContainer
                            else -> MaterialTheme.colorScheme.onSecondaryContainer
                        })
                }
            }
            // A number typed past the slider's end leaves the thumb at that end.
            Slider(local.coerceIn(range.first.toFloat(), range.last.toFloat()), { local = it; onChange(it.toInt()) },
                valueRange = range.first.toFloat()..range.last.toFloat())
            if (outside) RangeWarning(t("Вне диапазона ползунка: ${range.first}…${range.last}$unit", "Outside the slider: ${range.first}…${range.last}$unit"))
            ends?.let { (low, high) ->
                Row {
                    Text(low, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(high, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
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
    title: String, value: Int, default: Int, range: IntRange, typed: IntRange, unit: String, onDismiss: () -> Unit, onSet: (Int) -> Unit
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
                OutlinedTextField(
                    field, { new -> field = new.copy(text = new.text.filter { it.isDigit() || it == '-' }.take(5)) },
                    Modifier.fillMaxWidth().focusRequester(focus),
                    singleLine = true,
                    suffix = if (unit.isNotEmpty()) ({ Text(unit.trim()) }) else null,
                    isError = parsed == null || parsed !in range,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { confirm() })
                )
                Spacer(Modifier.height(8.dp))
                if (parsed != null && parsed !in range) {
                    RangeWarning(
                        t("Число выходит за диапазон ползунка (${range.first}…${range.last}$unit): вид или анимация могут сломаться.",
                            "The number is outside the slider's range (${range.first}…${range.last}$unit): the look or the animation may break.")
                    )
                    if (parsed !in typed) RangeWarning(
                        parsed.coerceIn(typed).let { t("Дальше $it$unit нельзя — поставится $it$unit.", "No further than $it$unit: $it$unit will be set.") }
                    )
                    Spacer(Modifier.height(4.dp))
                }
                Text(
                    t("Ползунок от ${range.first} до ${range.last}$unit, у vivo $default$unit. Удержание значения на ползунке сбрасывает его.",
                        "The slider goes from ${range.first} to ${range.last}$unit, vivo's is $default$unit. Hold the value on the slider to reset it."),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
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

@Composable
private fun ChoiceItem(title: String, summary: String?, options: List<String>, selected: Int, index: Int, count: Int, onSelect: (Int) -> Unit) =
    Segment(index, count) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            summary?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Spacer(Modifier.height(12.dp))
            ConnectedChoice(options, selected, onSelect)
        }
    }

/** A connected button group: one choice of a few, the checked one turns round. */
@Composable
private fun ConnectedChoice(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        options.forEachIndexed { i, label ->
            ToggleButton(
                checked = i == selected,
                onCheckedChange = { onSelect(i) },
                modifier = Modifier.weight(1f),
                colors = ToggleButtonDefaults.toggleButtonColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHighest),
                shapes = when (i) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
                // Three in a row: narrower sides, so a ten-letter label ("Прозрачная") fits.
                contentPadding = if (options.size < 3) ButtonDefaults.contentPaddingFor(ButtonDefaults.MinHeight) else PaddingValues(horizontal = 8.dp, vertical = 8.dp)
            ) {
                // A check leaves too little room for a label once three share the row.
                if (i == selected && options.size < 3) { Icon(Icons.Rounded.Check, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)) }
                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = MaterialTheme.typography.labelLarge.fontSize))
            }
        }
    }
}

private val TINTS = listOf(0, 0xFF8AB4F8.toInt(), 0xFFA8DAB5.toInt(), 0xFFFDD663.toInt(), 0xFFF6AEA9.toInt(), 0xFFD7AEFB.toInt(), 0xFF78D9EC.toInt(), 0xFFFCAD70.toInt())

@Composable
private fun TintItem(title: String, value: Int, index: Int, count: Int, onSelect: (Int) -> Unit) = Segment(index, count) {
    Column(Modifier.padding(vertical = 16.dp)) {
        Text(title, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(12.dp))
        val swatches = if (value != 0 && value !in TINTS) TINTS + value else TINTS
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(horizontal = 16.dp)) {
            items(swatches) { color ->
                val chosen = color == value
                val shape = if (chosen) MaterialShapes.Cookie9Sided.toShape() else CircleShape
                Box(
                    Modifier.size(44.dp).clip(shape)
                        .background(if (color == 0) MaterialTheme.colorScheme.surfaceContainerHighest else Color(color))
                        .border(if (chosen) 3.dp else 0.dp, MaterialTheme.colorScheme.primary, shape)
                        .clickable { onSelect(color) },
                    contentAlignment = Alignment.Center
                ) {
                    if (color == 0) Icon(Icons.Rounded.Block, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    else if (chosen) Icon(Icons.Rounded.Check, null, Modifier.size(18.dp), tint = Color.Black.copy(alpha = 0.7f))
                }
            }
        }
    }
}

/**
 * The Flux colours as OxygenOS's icon panel shows them ("Match wallpaper colour"): one swatch per
 * colour variant of the wallpaper, a circle split on the diagonal into the glyph colour (upper
 * left) and the plate colour (lower right), in the phone's current light or dark mode.
 */
@Composable
private fun FluxColorsItem(value: Int, index: Int, count: Int, onSelect: (Int) -> Unit) = Segment(index, count) {
    val context = LocalContext.current
    val dark = ThemedIconColors.isDark(context)
    val swatches = remember(dark) {
        (0 until FluxIcons.COLOR_COUNT).map { runCatching { FluxIcons.colors(context, it, dark) }.getOrDefault(0xFF888888.toInt() to 0xFF444444.toInt()) }
    }
    Column(Modifier.padding(vertical = 16.dp)) {
        Text(t("Цвет", "Colour"), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyLarge)
        Text(t("Под цвет обоев", "Match wallpaper colour"), Modifier.padding(horizontal = 16.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            swatches.forEachIndexed { i, (plate, glyph) ->
                val chosen = i == value
                Box(
                    Modifier.size(44.dp).clip(CircleShape)
                        .then(if (chosen) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, CircleShape) else Modifier)
                        .clickable { onSelect(i) }
                        .padding(if (chosen) 5.dp else 0.dp)
                        .drawBehind {
                            drawArc(Color(plate), -45f, 180f, true)
                            drawArc(Color(glyph), 135f, 180f, true)
                        }
                )
            }
        }
    }
}

/** OnePlus's shapes drawn as they are, the chosen one in the accent colour; the name of the chosen one below the title. */
@Composable
private fun FluxShapesItem(value: String, radius: Int, index: Int, count: Int, onSelect: (String) -> Unit) = Segment(index, count) {
    val paths = remember(radius) {
        FluxIcons.SHAPES.associateWith { runCatching { FluxIcons.shape(it, radius).asComposePath() }.getOrNull() }
    }
    val name = when (value) {
        FluxIcons.SHAPE_SQUARE -> t("Скруглённый квадрат", "Rounded square")
        FluxIcons.SHAPE_OCTAGON -> t("Восьмиугольник", "Octagon")
        FluxIcons.SHAPE_LEAF -> t("Лист", "Leaf")
        FluxIcons.SHAPE_STICKER -> t("Наклейка", "Sticker")
        FluxIcons.SHAPE_PECULIAR -> t("Подушка", "Cushion")
        else -> t("Круг", "Circle")
    }
    val accent = MaterialTheme.colorScheme.primary
    val plain = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.padding(vertical = 16.dp)) {
        Text(t("Форма", "Shape"), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyLarge)
        Text(name, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium, color = plain)
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            FluxIcons.SHAPES.forEach { kind ->
                val chosen = kind == value
                val path = paths[kind]
                Box(
                    Modifier.size(44.dp).clip(RoundedCornerShape(12.dp))
                        .then(if (chosen) Modifier.border(2.dp, accent, RoundedCornerShape(12.dp)) else Modifier)
                        .clickable { onSelect(kind) }
                        .padding(7.dp)
                        .drawBehind {
                            if (path != null) {
                                scale(size.width / 150f, size.height / 150f, pivot = Offset.Zero) {
                                    drawPath(path, if (chosen) accent else plain.copy(alpha = 0.55f))
                                }
                            }
                        }
                )
            }
        }
    }
}

@Composable
private fun ActionItem(title: String, summary: String?, icon: ImageVector, index: Int, count: Int, onClick: () -> Unit) =
    SegmentedListItem(
        onClick = onClick,
        shapes = ListItemDefaults.segmentedShapes(index, count),
        leadingContent = {
            Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
            }
        },
        supportingContent = summary?.let { { Text(it) } }
    ) { Text(title) }

@Composable
private fun PopOutEditorItem(index: Int, count: Int, model: MainViewModel) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { model.refreshValues() }
    ActionItem(t("Настроить на экране", "Edit on screen"), t("Перетащите выступы к физическим кнопкам", "Drag the bulges to the physical keys"), Icons.Rounded.Tune, index, count) {
        launcher.launch(Intent(context, KeyCalibrationActivity::class.java))
    }
}

/** Own texts for the About phone spec rows; an empty field keeps vivo's. */
@Composable
private fun AboutSpecsBlock(values: Values, model: MainViewModel) {
    val saved = AboutSpecs.rows.associate { it.key to (AboutSpecs.decode(values[it.key]) ?: "") }
    val texts = remember(saved) { mutableStateMapOf<String, String>().apply { putAll(saved) } }
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AboutSpecs.rows.forEach { row ->
            OutlinedTextField(texts[row.key].orEmpty(), { texts[row.key] = it }, Modifier.fillMaxWidth(),
                label = { Text(row.title.toString()) }, placeholder = { Text(t("Как в системе", "As in the system")) }, singleLine = true)
        }
        Spacer(Modifier.height(4.dp))
        Button({ model.setAboutSpecs(texts.toMap()) }, enabled = texts.toMap() != saved) { Text(t("Применить", "Apply")) }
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
    val picture by produceState<android.graphics.drawable.Drawable?>(null, stamp) {
        value = if (custom) withContext(Dispatchers.IO) { AboutBannerPicture.preview(context) } else null
    }
    Column(Modifier.fillMaxWidth().padding(16.dp)) {
        val shape = RoundedCornerShape(20.dp)
        val frame = Modifier.fillMaxWidth()
            .aspectRatio(AboutBannerHook.WIDTH / AboutBannerHook.HEIGHT.toFloat())
            .clip(shape)
        if (picture != null) AndroidView({ android.widget.ImageView(it).apply { scaleType = android.widget.ImageView.ScaleType.CENTER_CROP } }, frame,
            update = { view ->
                view.setImageDrawable(picture)
                (picture as? android.graphics.drawable.AnimatedImageDrawable)?.start()
            })
        else Box(frame.background(Brush.linearGradient(listOf(Color(0xFFE9A24A), Color(0xFF9A3F1E), Color(0xFF2A120B)))), contentAlignment = Alignment.Center) {
            Text(if (custom) t("Картинка задана", "Picture set") else "originOS 7", color = Color.White, style = MaterialTheme.typography.headlineSmall)
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                Text(if (custom) t("Сменить картинку", "Change picture") else t("Выбрать картинку", "Choose picture"))
            }
            if (custom) FilledTonalButton(model::resetAboutBanner) { Text(t("Вернуть OriginOS", "Restore OriginOS")) }
        }
    }
}

@Composable
private fun ClockPreview(values: Values) {
    val on = values.on(Keys.LOCK_CLOCK_ANIME)
    val scale = values.int(Keys.LOCK_CLOCK_SCALE, 100) / 100f
    val date = values.on(Keys.LOCK_CLOCK_DATE)
    Box(
        Modifier.fillMaxWidth().height(220.dp)
            .background(Brush.linearGradient(listOf(Color(0xFF2B2160), Color(0xFF7A4C9A), Color(0xFFF0A27A)))),
        contentAlignment = Alignment.Center
    ) {
        if (!on) Text(t("Системные часы OriginOS", "OriginOS clock"), color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.titleMedium)
        else AndroidView(
            factory = { LockClockView(it) },
            update = { it.configure(scale * 0.7f, date) },
            modifier = Modifier.fillMaxSize().padding(vertical = 18.dp)
        )
    }
}

// ------------------------------------------------------------------ icon packs

@Composable
private fun IconPacksBlock(state: UiState, model: MainViewModel) {
    val icons = state.icons
    val context = LocalContext.current
    val sources = buildList {
        add(Triple(t("Системные", "System"), IconSource.SYSTEM, null as IconPack?))
        add(Triple("AOSP", IconSource.AOSP_THEMED, null))
        icons.packs.forEach { add(Triple(it.label, IconSource.PACK, it)) }
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(horizontal = 16.dp)) {
            items(sources) { (label, source, pack) ->
                val on = icons.source == source && (pack == null || icons.selected?.packageName == pack.packageName)
                ToggleButton(on, {
                    when (source) {
                        IconSource.SYSTEM -> model.selectSystem()
                        IconSource.AOSP_THEMED -> model.selectAospThemed()
                        IconSource.PACK -> pack?.let(model::select)
                    }
                }) { Text(label) }
            }
        }
        val preview = icons.coverage?.preview.orEmpty()
        if (preview.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(horizontal = 16.dp)) {
                items(preview.take(10)) { drawable ->
                    val bitmap = remember(drawable) { runCatching { drawable.toBitmap(144, 144).asImageBitmap() }.getOrNull() }
                    if (bitmap != null) Image(bitmap, null, Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)))
                }
            }
            icons.coverage?.let {
                Text(t("Покрытие: ${it.mapped} из ${it.total}", "Coverage: ${it.mapped} of ${it.total}"), Modifier.padding(start = 16.dp, top = 8.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        @Composable
        fun inlineSlider(title: String, value: Int, default: Int, range: IntRange, typed: IntRange, unit: String, onChange: (Int) -> Unit) {
            var local by remember(value) { mutableFloatStateOf(value.toFloat()) }
            var typing by remember { mutableStateOf(false) }
            if (typing) ValueDialog(title, local.toInt(), default, range, typed, unit, { typing = false }) { local = it.toFloat(); onChange(it) }
            Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                Text("$title · ${local.toInt()}$unit", Modifier.clip(CircleShape).clickable { typing = true }.padding(vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
                Slider(local.coerceIn(range.first.toFloat(), range.last.toFloat()), { local = it; onChange(it.toInt()) },
                    valueRange = range.first.toFloat()..range.last.toFloat())
                if (local.toInt() !in range) RangeWarning(t("Вне диапазона ползунка: ${range.first}…${range.last}$unit", "Outside the slider: ${range.first}…${range.last}$unit"))
            }
        }
        @Composable
        fun inlineSwitch(title: String, summary: String, checked: Boolean, onChange: (Boolean) -> Unit) {
            Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.bodyLarge)
                    Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked, null)
            }
        }
        when (icons.source) {
            IconSource.AOSP_THEMED -> {
                TintItem(t("Цвет", "Colour"), icons.aospTint ?: 0, 0, 1) { model.setAospTint(it.takeIf { c -> c != 0 }) }
                inlineSlider(t("Размер", "Size"), (icons.aospScale * 100).roundToInt(), 100, ThemedIcons.SCALES, ThemedIcons.SCALES_TYPED, "%") { model.setAospScale(it / 100f) }
                inlineSwitch(t("Инверсия", "Invert"), t("Тёмная подложка и светлый глиф", "Dark plate and light glyph"), icons.aospInverted, model::setAospInverted)
            }
            else -> Unit
        }
        inlineSwitch(t("Докрашивать недостающие", "Colour missing icons"), t("Значки без пары получают средний цвет набора", "Icons the pack lacks get its average colour"), icons.autoRecolor, model::setAutoRecolor)
        if (icons.source == IconSource.PACK) inlineSwitch(t("Заменять подложки", "Replace backgrounds"), t("Передний план адаптивных значков на iconmask.png набора", "Adaptive foregrounds on the pack's iconmask.png"), icons.replaceIconBackground, model::setReplaceIconBackground)
        else if (icons.source != IconSource.SYSTEM) inlineSwitch(t("Полная конвертация", "Full conversion"), t("Включая приложения, которых нет на телефоне", "Including apps that are not installed"), icons.fullConversion, model::setFullConversion)
        Row(Modifier.padding(horizontal = 16.dp).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(model::applyIcons, Modifier.weight(1f).height(52.dp), enabled = !icons.loading && !icons.applying) {
                if (icons.applying) { LoadingIndicator(Modifier.size(24.dp)); Spacer(Modifier.width(8.dp)) }
                Text(if (icons.applying) t("Применяю…", "Applying…") else t("Применить", "Apply"))
            }
            FilledTonalButton({
                runCatching { context.startActivity(Intent().setClassName("com.bbk.launcher2", "com.bbk.launcher2.settings.iconstyle.IconStyleDeformSetting")) }
            }, Modifier.height(52.dp)) { Icon(Icons.Rounded.Palette, null); Spacer(Modifier.width(6.dp)); Text(t("Стиль vivo", "vivo style")) }
        }
        if (icons.applying) LinearWavyProgressIndicator({ icons.progress }, Modifier.padding(horizontal = 16.dp, vertical = 12.dp).fillMaxWidth())
    }
}

// ------------------------------------------------------------------ app settings

@Composable
private fun AppScreen(state: UiState, model: MainViewModel) {
    val context = LocalContext.current
    fun openUrl(url: String) = runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    Page(t("Приложение", "App"), t("Вид, модуль и автор", "Look, module and author")) {
        item { SectionLabel(t("Вид", "Look")) }
        item {
            Segment(0, 4) {
                Column(Modifier.padding(16.dp)) {
                    Text(t("Тема", "Theme"), style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(12.dp))
                    ConnectedChoice(listOf(t("Система", "System"), t("Тёмная", "Dark"), t("Светлая", "Light")), state.appThemeMode, model::setAppThemeMode)
                }
            }
        }
        item { SwitchItem(t("Цвета обоев", "Wallpaper colours"), t("Палитра Material You вместо фиолетовой ZeroXWare", "Material You palette instead of ZeroXWare's violet"), state.monetColors, 1, 4, model::setMonetColors) }
        item { SliderItem(t("Масштаб интерфейса", "Interface scale"), null, state.uiScale.toInt(), 100, UI_SCALES, UI_SCALES_TYPED, "%", null, 2, 4) { model.setUiScale(it.toFloat()) } }
        item {
            Segment(3, 4) {
                Column(Modifier.padding(16.dp)) {
                    Text(t("Язык", "Language"), style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(12.dp))
                    ConnectedChoice(listOf("Русский", "English"), if (state.language == AppLanguage.RUSSIAN) 0 else 1) {
                        model.setLanguage(if (it == 0) AppLanguage.RUSSIAN else AppLanguage.ENGLISH)
                    }
                }
            }
        }
        item { SectionLabel(t("Модуль", "Module")) }
        item { ActionItem(t("Запросить scope заново", "Request scope again"), state.scopeStatus.ifEmpty { null }, Icons.Rounded.Extension, 0, 3) { model.requestVectorScope() } }
        item {
            ActionItem(t("Проверить root", "Check root"), when (state.root) { true -> t("Доступ есть", "Granted"); false -> t("Нет доступа", "Denied"); null -> null },
                Icons.Rounded.Security, 1, 3) { model.checkRoot() }
        }
        item {
            val status = state.hookStatus
            ActionItem(t("Состояние хуков", "Hook status"),
                when {
                    state.hookStatusLoading -> t("Читаю журналы процессов…", "Reading process logs…")
                    status == null -> t("Что зарегистрировалось и что сломалось после обновления прошивки", "What registered and what broke after a firmware update")
                    status.error != null -> status.error
                    status.problemCount == 0 -> t("Проблем нет · процессов: ${status.processes.size}", "No problems · ${status.processes.size} processes")
                    else -> t("Функций с проблемами: ${status.problemCount}", "Features with problems: ${status.problemCount}")
                },
                Icons.Rounded.WarningAmber, 2, 3) { model.loadHookStatus() }
        }
        state.hookStatus?.takeIf { it.processes.isNotEmpty() }?.let { status -> item { HookStatusBlock(status) } }
        item { SectionLabel(t("Настройки", "Settings")) }
        item { BackupItems(model) }
        item { SectionLabel(t("О приложении", "About")) }
        item { AboutCard(::openUrl) }
        item { LicensesFooter() }
    }
}

private const val FORUM_THREAD = "https://forum.zeroxware.cc/threads/20"

@Composable
private fun AboutCard(openUrl: (String) -> Unit) {
    val c = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(36.dp), color = c.secondaryContainer, contentColor = c.onSecondaryContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(64.dp).clip(MaterialShapes.Cookie12Sided.toShape()).background(c.primary), contentAlignment = Alignment.Center) {
                    Text("0X", style = MaterialTheme.typography.titleLarge, color = c.onPrimary)
                }
                Spacer(Modifier.width(16.dp))
                Column {
                    Text("ZeroXWare", style = MaterialTheme.typography.headlineSmall)
                    Text("${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", style = MaterialTheme.typography.bodyMedium)
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(t("Системные твики для vivo X300 на OriginOS 7: стекло, рабочий стол, пункт управления, островок, экран блокировки и кнопки.",
                "System tweaks for the vivo X300 on OriginOS 7: glass, home screen, control center, island, lock screen and buttons."),
                style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(16.dp))
            AboutLine(Icons.Rounded.Person, t("Автор", "Author"), "ZeroX")
            AboutLine(Icons.Rounded.Code, "GitHub", "0xPROSTO", t("исходники проекта не публикуются", "the project's sources are not published"))
            AboutLine(Icons.Rounded.Send, "Telegram", "@ProjectEVA02")
            AboutLine(Icons.Rounded.Verified, t("Источник", "Source"), "zeroxware.cc",
                t("или личные сообщения автору в Telegram. Других источников модуля нет", "or a direct message to the author on Telegram. The module has no other sources"))
            AboutLine(Icons.Rounded.Forum, t("Тред", "Thread"), "forum.zeroxware.cc/threads/20")
            Spacer(Modifier.height(16.dp))
            Button({ openUrl(FORUM_THREAD) }, Modifier.fillMaxWidth().height(52.dp)) {
                Icon(Icons.Rounded.Forum, null); Spacer(Modifier.width(8.dp)); Text(t("Тред на форуме", "Forum thread"))
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
                FilledTonalButton({ openUrl("https://t.me/ProjectEVA02") }, Modifier.weight(1f).height(52.dp),
                    shape = RoundedCornerShape(topStart = 26.dp, bottomStart = 26.dp, topEnd = 8.dp, bottomEnd = 8.dp)) {
                    Icon(Icons.Rounded.Send, null); Spacer(Modifier.width(8.dp)); Text("Telegram")
                }
                FilledTonalButton({ openUrl("https://github.com/0xPROSTO") }, Modifier.weight(1f).height(52.dp),
                    shape = RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp, topEnd = 26.dp, bottomEnd = 26.dp)) {
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, null); Spacer(Modifier.width(8.dp)); Text("GitHub")
                }
            }
        }
    }
}

@Composable
private fun AboutLine(icon: ImageVector, label: String, value: String, note: String? = null) {
    Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, Modifier.width(92.dp), style = MaterialTheme.typography.labelLarge)
        Column {
            Text(value, style = MaterialTheme.typography.bodyLarge)
            note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

// ------------------------------------------------------------------ intro

@Composable
fun IntroScreen(state: UiState, model: MainViewModel) {
    val c = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().background(c.surface).statusBarsPadding().navigationBarsPadding().padding(24.dp)) {
        Spacer(Modifier.height(24.dp))
        Box(Modifier.size(120.dp).clip(MaterialShapes.Cookie12Sided.toShape()).background(c.primaryContainer), contentAlignment = Alignment.Center) {
            Text("0X", style = MaterialTheme.typography.displayMedium, color = c.onPrimaryContainer)
        }
        Spacer(Modifier.height(24.dp))
        Text("ZeroXWare", style = MaterialTheme.typography.displayMedium, color = c.onSurface)
        Spacer(Modifier.height(12.dp))
        Text(t("Системные твики для vivo X300. Модулю нужны root для записи настроек и Vector — для хуков в SystemUI и рабочем столе.",
            "System tweaks for the vivo X300. The module needs root to write settings and Vector to hook SystemUI and the launcher."),
            style = MaterialTheme.typography.bodyLarge, color = c.onSurfaceVariant)
        Spacer(Modifier.weight(1f))
        listOf(
            Triple(MaterialShapes.Cookie9Sided, "Root", t("Подтвердите запрос доступа", "Approve the access prompt")),
            Triple(MaterialShapes.Clover4Leaf, "Vector", t("Включите модуль и подтвердите scope", "Enable the module and approve the scope")),
            Triple(MaterialShapes.Sunny, t("Разделы", "Sections"), t("Включайте функции по разделам", "Turn features on by section"))
        ).forEachIndexed { i, (shape, title, summary) ->
            Surface(shape = segmentShape(i, 3), color = c.surfaceContainer, modifier = Modifier.fillMaxWidth().padding(bottom = ListItemDefaults.SegmentedGap)) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    val (container, content) = containerColors(i)
                    Box(Modifier.size(44.dp).clip(shape.toShape()).background(container), contentAlignment = Alignment.Center) {
                        Text("${i + 1}", style = MaterialTheme.typography.titleMedium, color = content)
                    }
                    Spacer(Modifier.width(16.dp))
                    Column { Text(title, style = MaterialTheme.typography.titleMedium); Text(summary, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant) }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Button(model::acceptIntro, Modifier.fillMaxWidth().height(60.dp)) { Text(t("Начать", "Start"), style = MaterialTheme.typography.titleMedium) }
    }
}
