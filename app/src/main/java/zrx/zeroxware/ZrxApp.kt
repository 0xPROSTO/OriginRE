@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package zrx.zeroxware

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

// ------------------------------------------------------------------ routes

/** Screens are named by short strings, so the stack survives the process: "page:glass", "page:glass?key". */
internal object Routes {
    const val HOME = "home"
    const val SEARCH = "search"
    const val APP = "app"
    const val HOOKS = "hooks"
    const val ABOUT = "about"
    fun page(id: String, focus: String? = null) = "page:$id" + (focus?.let { "?$it" } ?: "")
}

/** Room the lists leave at the bottom for what lies over them. */
private val LocalBottomRoom = compositionLocalOf { 0.dp }

@Composable
fun ZrxApp(state: UiState, model: MainViewModel) {
    val navigator = rememberNavigator(Routes.HOME)
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        snackbar.showSnackbar(message.take(300))
        model.dismissMessage()
    }
    var restartBar by remember { mutableStateOf(0.dp) }
    val density = LocalDensity.current
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalBottomRoom provides if (state.pendingRestart.isEmpty()) 0.dp else restartBar) {
            NavigationHost(navigator) { route ->
                val back: () -> Unit = { navigator.back() }
                when (route) {
                    Routes.HOME -> HomeScreen(state, model, navigator::open)
                    Routes.SEARCH -> SearchScreen(state, back, navigator::open)
                    Routes.APP -> AppScreen(state, model, back, navigator::open)
                    Routes.HOOKS -> HooksScreen(state, model, back)
                    Routes.ABOUT -> AboutScreen(back)
                    else -> {
                        val target = route.removePrefix("page:")
                        val page = FeatureCatalog.page(target.substringBefore('?'))
                        if (page != null) PageScreen(page, target.substringAfter('?', "").ifEmpty { null }, state, model, back, navigator::open)
                    }
                }
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).imePadding().navigationBarsPadding()) {
            SnackbarHost(snackbar)
            RestartBar(state, model) { restartBar = with(density) { it.toDp() } }
        }
    }
}

/** Floats over the pages while changed settings wait for a restart of their process. */
@Composable
private fun RestartBar(state: UiState, model: MainViewModel, onHeight: (Int) -> Unit) {
    val spec = MaterialTheme.motionScheme
    // While the bar leaves it still shows what it was asking for.
    var shown by remember { mutableStateOf(emptySet<Restart>()) }
    if (state.pendingRestart.isNotEmpty()) shown = state.pendingRestart
    AnimatedVisibility(
        state.pendingRestart.isNotEmpty(),
        enter = slideInVertically(spec.defaultSpatialSpec()) { it } + fadeIn(spec.defaultEffectsSpec()),
        exit = slideOutVertically(spec.defaultSpatialSpec()) { it } + fadeOut(spec.fastEffectsSpec())
    ) {
        val c = MaterialTheme.colorScheme
        Surface(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).onSizeChanged { onHeight(it.height) },
            shape = RoundedCornerShape(28.dp), color = c.secondaryContainer, contentColor = c.onSecondaryContainer, shadowElevation = 6.dp
        ) {
            Column(Modifier.padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 12.dp)) {
                val targets = shown.sortedBy { it.ordinal }
                val single = targets.size == 1
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (single) t("Нужен перезапуск", "Restart needed") + "\n${targets.first().title}" else t("Нужен перезапуск", "Restart needed"),
                        Modifier.weight(1f), style = MaterialTheme.typography.titleSmall
                    )
                    if (single) RestartButton(targets.first(), t("Перезапустить", "Restart"), state, model)
                }
                if (!single) {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        targets.forEach { RestartButton(it, it.title.toString(), state, model, Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun RestartButton(target: Restart, label: String, state: UiState, model: MainViewModel, modifier: Modifier = Modifier) {
    val busy = state.restarting == target
    Button({ if (state.restarting == null) model.restart(target) }, modifier, contentPadding = PaddingValues(horizontal = 16.dp)) {
        if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = MaterialTheme.colorScheme.onPrimary, strokeWidth = 2.dp)
        else Icon(Icons.Rounded.RestartAlt, null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// ------------------------------------------------------------------ the frame of a screen

/** 0 while the list stands at its top, 1 once a little of it has gone under the bar. */
private fun LazyListState.under(): Float =
    if (firstVisibleItemIndex > 0) 1f else (firstVisibleItemScrollOffset / 48f).coerceIn(0f, 1f)

/** A low app bar that blurs what goes under it, with [below] pinned to it, over a list that fills the screen. */
@Composable
internal fun Frame(
    title: @Composable () -> Unit,
    onBack: (() -> Unit)? = null,
    centred: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
    below: (@Composable () -> Unit)? = null,
    strength: () -> Float,
    content: @Composable (PaddingValues) -> Unit
) {
    val c = MaterialTheme.colorScheme
    val blur = rememberBarBlur()
    Scaffold(
        containerColor = Color.Transparent,
        contentColor = c.onSurface,
        contentWindowInsets = WindowInsets(0),
        topBar = {
            Column(Modifier.blurBehind(blur, c.surfaceContainer, strength)) {
                val colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent)
                val back: @Composable () -> Unit = {
                    if (onBack != null) IconButton(onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, t("Назад", "Back")) }
                }
                if (centred) CenterAlignedTopAppBar(title, navigationIcon = back, actions = actions, colors = colors)
                else TopAppBar(title, navigationIcon = back, actions = actions, colors = colors)
                below?.invoke()
            }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().blurSource(blur, c.page)) {
            val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            content(PaddingValues(start = 16.dp, end = 16.dp, top = padding.calculateTopPadding() + 4.dp, bottom = bottom + 24.dp + LocalBottomRoom.current))
        }
    }
}

/** A screen with one list. */
@Composable
internal fun ListScreen(
    title: String, onBack: (() -> Unit)?, list: LazyListState = rememberLazyListState(), below: (@Composable () -> Unit)? = null,
    content: LazyListScope.() -> Unit
) = Frame({ Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) }, onBack, below = below, strength = list::under) { padding ->
    LazyColumn(Modifier.fillMaxSize(), list, padding, verticalArrangement = Arrangement.spacedBy(ROW_GAP), content = content)
}

// ------------------------------------------------------------------ home

@Composable
private fun HomeScreen(state: UiState, model: MainViewModel, open: (String) -> Unit) {
    val list = rememberLazyListState()
    Frame(
        { GlitchTitle("ZeroXWare") }, centred = true, strength = list::under,
        actions = { IconButton({ open(Routes.APP) }) { Icon(Icons.Rounded.Settings, t("Приложение", "App")) } }
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize(), list, padding, verticalArrangement = Arrangement.spacedBy(ROW_GAP)) {
            item(key = "search") { SearchPill { open(Routes.SEARCH) } }
            item(key = "status") { StatusCard(state, model) { open(Routes.APP) } }
            FeatureCatalog.home.forEachIndexed { g, sections ->
                item(key = "space:$g") { Spacer(Modifier.height(14.dp)) }
                itemsIndexed(sections, key = { _, s -> s.page.id }) { i, section ->
                    LinkRow(section.page.title.toString(), section.page.summary.toString(), Place(i, sections.size), section.icon) { open(Routes.page(section.page.id)) }
                }
            }
            item(key = "restart") {
                Column {
                    SectionLabel(t("Перезапустить", "Restart"))
                    Row(horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
                        Restart.entries.forEachIndexed { i, target ->
                            val outer = 28.dp
                            val inner = 8.dp
                            FilledTonalButton(
                                { model.restart(target) }, Modifier.weight(1f).height(56.dp), enabled = state.restarting == null,
                                shape = if (i == 0) RoundedCornerShape(outer, inner, inner, outer) else RoundedCornerShape(inner, outer, outer, inner)
                            ) { Text(target.title.toString()) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchPill(onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().height(56.dp).clip(CircleShape).background(c.row).clickable(onClick = onClick).padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Rounded.Search, null, tint = c.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Text(t("Найти настройку", "Find a setting"), style = MaterialTheme.typography.bodyLarge, color = c.onSurfaceVariant)
    }
}

/** One line when all is well; otherwise what is missing, with the button that asks for it. */
@Composable
private fun StatusCard(state: UiState, model: MainViewModel, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val scopeOk = state.scopeStatus.contains("предоставлен")
    val checking = state.root == null
    val problem: Triple<String, String, (() -> Unit)?>? = when {
        checking -> null
        state.root == false -> Triple(t("Нет root", "No root"), t("Без него настройки не записываются", "Settings cannot be written without it"), model::checkRoot)
        state.moduleActive != true -> Triple(t("Модуль не активен", "The module is off"), t("Включите ZeroXWare в Vector", "Enable ZeroXWare in Vector"), null)
        !scopeOk -> Triple(t("Не выдан scope", "Scope not granted"), t("Vector ждёт подтверждения", "Vector waits for your approval"), model::requestVectorScope)
        else -> null
    }
    val on = FeatureCatalog.features.count { state.values.on(it.key, it.default) && it.visible(state.values) }
    val container = if (problem != null) c.errorContainer else c.primaryContainer
    val content = if (problem != null) c.onErrorContainer else c.onPrimaryContainer
    Surface(onClick, Modifier.fillMaxWidth().padding(top = 10.dp), shape = RoundedCornerShape(28.dp), color = container, contentColor = content) {
        Row(Modifier.heightIn(min = 84.dp).padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(content), contentAlignment = Alignment.Center) {
                if (checking) CircularProgressIndicator(Modifier.size(22.dp), color = container, strokeWidth = 2.5.dp)
                else Icon(if (problem != null) Icons.Rounded.PriorityHigh else Icons.Rounded.Check, null, Modifier.size(24.dp), tint = container)
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(problem?.first ?: if (checking) t("Проверяю доступ", "Checking access") else t("Модуль работает", "The module is on"), style = MaterialTheme.typography.titleMedium)
                Text(problem?.second ?: t("Включено функций: $on", "Features on: $on"), style = MaterialTheme.typography.bodyMedium)
            }
            problem?.third?.let { ask ->
                Spacer(Modifier.width(8.dp))
                Button(ask, colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = content, contentColor = container)) { Text(t("Запросить", "Request")) }
            }
        }
    }
}

// ------------------------------------------------------------------ search

@Composable
private fun SearchScreen(state: UiState, onBack: () -> Unit, open: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val keyboard = LocalFocusManager.current
    // Not again on the way back from a found page.
    var asked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (!asked) { asked = true; focus.requestFocus() } }
    val list = rememberLazyListState()
    val found = remember(query) { find(query) }
    Frame(
        {
            TextField(
                query, { query = it }, Modifier.fillMaxWidth().focusRequester(focus),
                placeholder = { Text(t("Найти настройку", "Find a setting")) }, singleLine = true,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { keyboard.clearFocus() })
            )
        },
        onBack, strength = list::under,
        actions = { if (query.isNotEmpty()) IconButton({ query = "" }) { Icon(Icons.Rounded.Close, t("Очистить", "Clear")) } }
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().imePadding(), list, padding, verticalArrangement = Arrangement.spacedBy(ROW_GAP)) {
            if (query.isNotBlank() && found.isEmpty()) item {
                Text(t("Ничего не найдено", "Nothing found"), Modifier.padding(20.dp), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            itemsIndexed(found, key = { _, f -> f.option.key }) { i, item ->
                Box(Modifier.animateItem()) {
                    LinkRow(item.option.title.toString(), item.pages.joinToString(" › ") { it.title.toString() }, Place(i, found.size)) {
                        keyboard.clearFocus()
                        // A setting its page hides for now opens the page as it is.
                        open(Routes.page(item.page.id, item.option.key.takeIf { item.option.visible(state.values) }))
                    }
                }
            }
        }
    }
}

/** Settings with every word of [query] in their own texts or in the names of their pages, best first. */
private fun find(query: String): List<FeatureCatalog.Found> {
    val words = query.lowercase().split(' ').filter { it.isNotBlank() }
    if (words.isEmpty()) return emptyList()
    fun Txt?.has(word: String) = this != null && (word in ru.lowercase() || word in en.lowercase())
    return FeatureCatalog.all
        .filter { it.option !== FeatureCatalog.FLUX_COLOR && it.option !== FeatureCatalog.FLUX_SHAPE }
        .mapNotNull { found ->
            val scores = words.map { w ->
                when {
                    found.option.title.has(w) -> 4
                    found.page.master === found.option && found.page.title.has(w) -> 4
                    found.option.summary.has(w) -> 3
                    found.pages.any { it.title.has(w) } -> 2
                    found.option.help.has(w) || found.page.summary.has(w) -> 1
                    else -> 0
                }
            }
            if (scores.all { it > 0 }) found to scores.sum() else null
        }
        .sortedByDescending { it.second }.map { it.first }
}

// ------------------------------------------------------------------ a page of settings

/** A page laid out as the lines of its list. */
private sealed class Line(val key: String) {
    class Master(val option: SwitchOption) : Line(option.key)
    class Text(key: String, val kind: Kind, val text: Txt) : Line(key)
    class Setting(val option: Option, val place: Place) : Line(option.key)
    enum class Kind { INTRO, LABEL, FOOTER }
}

private fun lines(page: Page, groups: List<Group>, values: Values): List<Line> = buildList {
    page.master?.let { add(Line.Master(it)) }
    page.intro?.let { add(Line.Text("intro", Line.Kind.INTRO, it)) }
    groups.forEachIndexed { i, group ->
        val options = group.options.filter { it.visible(values) }
        if (options.isEmpty()) return@forEachIndexed
        group.title?.takeIf { !page.tabs }?.let { add(Line.Text("label:$i", Line.Kind.LABEL, it)) }
        options.forEachIndexed { at, option -> add(Line.Setting(option, Place(at, options.size))) }
        group.footer?.let { add(Line.Text("footer:$i", Line.Kind.FOOTER, it)) }
    }
}

@Composable
private fun PageScreen(page: Page, focus: String?, state: UiState, model: MainViewModel, onBack: () -> Unit, open: (String) -> Unit) {
    val header: (@Composable () -> Unit)? = page.header?.let { { PageHeader(it, state.values) } }
    if (page.tabs) TabsScreen(page, focus, state, model, header, onBack, open)
    else {
        val list = rememberLazyListState()
        ListScreenLines(page, page.groups, focus, list, state, model, header, onBack, open)
    }
}

@Composable
private fun ListScreenLines(
    page: Page, groups: List<Group>, focus: String?, list: LazyListState, state: UiState, model: MainViewModel,
    header: (@Composable () -> Unit)?, onBack: () -> Unit, open: (String) -> Unit
) = Frame({ Text(page.title.toString(), maxLines = 1, overflow = TextOverflow.Ellipsis) }, onBack, below = header, strength = list::under) { padding ->
    Lines(page, groups, focus, list, padding, state, model, open)
}

/** A page whose groups are tabs, a list each. */
@Composable
private fun TabsScreen(
    page: Page, focus: String?, state: UiState, model: MainViewModel, header: (@Composable () -> Unit)?, onBack: () -> Unit, open: (String) -> Unit
) {
    val start = page.groups.indexOfFirst { g -> g.options.any { it.key == focus } }.coerceAtLeast(0)
    val pager = rememberPagerState(start) { page.groups.size }
    val lists = page.groups.map { rememberLazyListState() }
    val scope = rememberCoroutineScope()
    Frame(
        { Text(page.title.toString(), maxLines = 1, overflow = TextOverflow.Ellipsis) }, onBack,
        strength = { lists[pager.currentPage].under() },
        below = {
            header?.invoke()
            PrimaryTabRow(pager.targetPage, containerColor = Color.Transparent, divider = {}) {
                page.groups.forEachIndexed { i, group ->
                    Tab(pager.targetPage == i, { scope.launch { pager.animateScrollToPage(i) } }, text = { Text(group.title.toString(), maxLines = 1) },
                        unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    ) { padding ->
        HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = page.groups.size) { i ->
            Lines(page, listOf(page.groups[i]), focus, lists[i], padding.lower(8.dp), state, model, open)
        }
    }
}

private fun PaddingValues.lower(by: Dp): PaddingValues = with(androidx.compose.ui.unit.LayoutDirection.Ltr) {
    PaddingValues(calculateLeftPadding(this), calculateTopPadding() + by, calculateRightPadding(this), calculateBottomPadding())
}

@Composable
private fun Lines(
    page: Page, groups: List<Group>, focus: String?, list: LazyListState, padding: PaddingValues, state: UiState, model: MainViewModel, open: (String) -> Unit
) {
    val lines = lines(page, groups, state.values)
    // Search opens a page at one of its rows: bring it into sight once, and flash it.
    var found by rememberSaveable { mutableStateOf(focus == null) }
    var flash by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        if (found) return@LaunchedEffect
        found = true
        val at = lines.indexOfFirst { it.key == focus }
        if (at < 0) return@LaunchedEffect
        if (at > 3) list.scrollToItem((at - 2).coerceAtLeast(0))
        flash = focus
    }
    LazyColumn(Modifier.fillMaxSize(), list, padding, verticalArrangement = Arrangement.spacedBy(ROW_GAP)) {
        items(lines, key = { it.key }) { line ->
            val spec = MaterialTheme.motionScheme
            Box(Modifier.animateItem(spec.defaultEffectsSpec(), spec.defaultSpatialSpec(), spec.fastEffectsSpec())) {
                when (line) {
                    is Line.Master -> MainSwitch(state.values.on(line.option.key, line.option.default)) {
                        model.set(line.option, if (it) "1" else "0")
                    }
                    is Line.Text -> when (line.kind) {
                        Line.Kind.INTRO -> Intro(line.text.toString())
                        Line.Kind.LABEL -> SectionLabel(line.text.toString(), first = line === lines.first())
                        Line.Kind.FOOTER -> Footer(line.text.toString())
                    }
                    is Line.Setting -> {
                        // A list right under the big switch keeps its distance.
                        val apart = line.place.first && page.master != null && page.intro == null && groups.first().title == null
                        Box(if (apart) Modifier.padding(top = 14.dp) else Modifier) { SettingRow(line.option, line.place, flash == line.key, state, model, open) }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingRow(option: Option, place: Place, flash: Boolean, state: UiState, model: MainViewModel, open: (String) -> Unit) {
    val values = state.values
    val title = option.title.toString()
    val summary = option.summary?.toString()
    val help = option.help?.toString()
    when (option) {
        is SwitchOption -> SwitchRow(title, summary, values.on(option.key, option.default), place, help, flash) { model.set(option, if (it) "1" else "0") }
        is SliderOption -> SliderRow(title, values.int(option.key, option.default), option.default, option.range, option.typed, option.unit, place, help,
            option.ends?.let { it.first.toString() to it.second.toString() }, flash) { model.set(option, it.toString()) }
        is ChoiceOption -> {
            val current = values.text(option.key, option.default)
            ChoiceRow(title, summary, option.choices.map { it.title.toString() }, option.choices.indexOfFirst { it.value == current }, place, help, flash) {
                model.set(option, option.choices[it].value)
            }
        }
        is TintOption -> Segment(place, flash) { TintBlock(title, values.int(option.key, 0)) { model.set(option, it.toString()) } }
        is PageOption -> {
            val master = option.page.master
            LinkRow(title, summary, place, checked = master?.let { values.on(it.key, it.default) }, flash = flash,
                onChange = { on -> master?.let { model.set(it, if (on) "1" else "0") } }) { open(Routes.page(option.page.id)) }
        }
        is BlockOption -> SettingBlock(option, place, flash, state, model)
    }
}
