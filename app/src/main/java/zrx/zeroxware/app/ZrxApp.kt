@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package zrx.zeroxware.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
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
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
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
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import zrx.zeroxware.icons.IconLook
import zrx.zeroxware.system.RebootNoticeDialog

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

/** The widest a column of rows gets. */
private val COLUMN = 640.dp

/** Room at the sides of a screen: clear of the camera in landscape, and a column of rows no wider than [COLUMN]. */
@Composable
internal fun sideRoom(): Dp {
    val density = LocalDensity.current
    val cutout = WindowInsets.safeDrawing
    return with(density) {
        val edge = maxOf(cutout.getLeft(density, LayoutDirection.Ltr), cutout.getRight(density, LayoutDirection.Ltr)).toDp()
        maxOf(16.dp + edge, (LocalWindowInfo.current.containerSize.width.toDp() - COLUMN) / 2)
    }
}

/** Too low for a block pinned over the list: a phone on its side. */
@Composable
private fun lowScreen(): Boolean = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() < 480.dp }

/** The look of the icons that [focus] is or belongs to; null when there is none to choose. */
private fun lookOf(focus: String, state: UiState): String? {
    if (focus.startsWith(IconLook.FOCUS)) return focus.removePrefix(IconLook.FOCUS)
    val looks = FeatureCatalog.all.filter { it.option.key == focus }.mapNotNull { it.group?.look }
    val used = IconLook.used(state.values)
    if (looks.isEmpty() || looks.any { IconLook.covers(it, used) }) return null
    // The settings of a pack are the same with any of them.
    return looks.first().let { if (it == IconLook.PACK) it + (state.icons.packs.firstOrNull()?.packageName ?: return null) else it }
}

/** A message with what it says about the outcome. */
private class Notice(override val message: String, val failed: Boolean) : SnackbarVisuals {
    override val actionLabel: String? = null
    override val withDismissAction = failed
    override val duration = if (failed) SnackbarDuration.Long else SnackbarDuration.Short
}

@Composable
fun ZrxApp(state: UiState, model: MainViewModel) {
    val navigator = rememberNavigator(Routes.HOME)
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        val failed = state.success == false
        snackbar.showSnackbar(Notice(message.take(if (failed) 140 else 300), failed))
        model.dismissMessage()
    }
    var restartBar by remember { mutableStateOf(0.dp) }
    val density = LocalDensity.current
    Box(Modifier.fillMaxSize()) {
        // Not over the keyboard: there it would cover what is being typed.
        val asking = state.pendingRestart.isNotEmpty() && !state.restartLater && !WindowInsets.isImeVisible
        val open: (String) -> Unit = { route ->
            // The icon page opens at the look in use, or at the one that has the setting looked for.
            val page = route.removePrefix(Routes.page(FeatureCatalog.ICONS))
            if (page != route) model.showLook(lookOf(page.removePrefix("?"), state))
            navigator.open(route)
        }
        CompositionLocalProvider(LocalBottomRoom provides if (asking) restartBar else 0.dp) {
            NavigationHost(navigator) { route ->
                val back: () -> Unit = { navigator.back() }
                when (route) {
                    Routes.HOME -> HomeScreen(state, model, open)
                    Routes.SEARCH -> SearchScreen(state, model, back, open)
                    Routes.APP -> AppScreen(state, model, back, open)
                    Routes.HOOKS -> HooksScreen(state, model, back)
                    Routes.ABOUT -> AboutScreen(back)
                    else -> {
                        val target = route.removePrefix("page:")
                        val page = FeatureCatalog.page(target.substringBefore('?'))
                        if (page != null) PageScreen(page, target.substringAfter('?', "").ifEmpty { null }, state, model, back, open)
                    }
                }
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).imePadding().navigationBarsPadding()) {
            val c = MaterialTheme.colorScheme
            SnackbarHost(snackbar, Modifier.align(Alignment.CenterHorizontally)) { data ->
                if ((data.visuals as? Notice)?.failed == true) Snackbar(data, containerColor = c.errorContainer, contentColor = c.onErrorContainer, dismissActionContentColor = c.onErrorContainer)
                else Snackbar(data)
            }
            RestartBar(asking, state, model) { restartBar = with(density) { it.toDp() } }
        }
        state.rebootNotice?.let { RebootNoticeDialog(it, state.moduleActive == true && "android" !in state.grantedScope, model::dismissRebootNotice) }
    }
}

/** Floats over the pages while changed settings wait for a restart of their processes. */
@Composable
private fun RestartBar(asking: Boolean, state: UiState, model: MainViewModel, onHeight: (Int) -> Unit) {
    val spec = MaterialTheme.motionScheme
    // While the bar leaves it still shows what it was asking for.
    var shown by remember { mutableStateOf(emptySet<Restart>()) }
    if (state.pendingRestart.isNotEmpty()) shown = state.pendingRestart
    AnimatedVisibility(
        asking,
        enter = slideInVertically(spec.defaultSpatialSpec()) { it } + fadeIn(spec.defaultEffectsSpec()),
        exit = slideOutVertically(spec.defaultSpatialSpec()) { it } + fadeOut(spec.fastEffectsSpec())
    ) {
        val c = MaterialTheme.colorScheme
        Surface(
            Modifier.fillMaxWidth().padding(horizontal = sideRoom(), vertical = 12.dp).onSizeChanged { onHeight(it.height) },
            shape = RoundedCornerShape(28.dp), color = c.secondaryContainer, contentColor = c.onSecondaryContainer, shadowElevation = 6.dp
        ) {
            Row(Modifier.heightIn(min = 72.dp).padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(t("Нужен перезапуск", "Restart needed"), style = MaterialTheme.typography.titleSmall)
                    Text(shown.sortedBy { it.ordinal }.joinToString { it.title.toString() }, style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.width(8.dp))
                val busy = state.restarting != null
                Button(model::restartPending, contentPadding = PaddingValues(horizontal = 16.dp), enabled = !busy) {
                    Box(contentAlignment = Alignment.Center) {
                        // The label keeps the button's width while the ring turns in its place.
                        Text(t("Перезапустить", "Restart"), Modifier.alpha(if (busy) 0f else 1f), maxLines = 1)
                        if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                }
                IconButton(model::restartLater) { Icon(Icons.Rounded.Close, t("Позже", "Later")) }
            }
        }
    }
}

// ------------------------------------------------------------------ the frame of a screen

/** 0 while the list stands at its top, 1 once a little of it has gone under the bar. */
private fun LazyListState.under(): Float =
    if (firstVisibleItemIndex > 0) 1f else (firstVisibleItemScrollOffset / 48f).coerceIn(0f, 1f)

/** A low app bar that blurs what goes under it, with [below] pinned to it, over a list that fills the screen. */
@Composable
internal fun Frame(
    /** What a screen reader says as the screen comes. */
    name: String,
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
        Modifier.semantics { paneTitle = name },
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
            val side = sideRoom()
            content(PaddingValues(start = side, end = side, top = padding.calculateTopPadding() + 4.dp, bottom = bottom + 24.dp + LocalBottomRoom.current))
        }
    }
}

@Composable
private fun BarTitle(text: String) = Text(text, Modifier.semantics { heading() }, maxLines = 1, overflow = TextOverflow.Ellipsis)

/** A screen with one list. */
@Composable
internal fun ListScreen(
    title: String, onBack: (() -> Unit)?, list: LazyListState = rememberLazyListState(), below: (@Composable () -> Unit)? = null,
    content: LazyListScope.() -> Unit
) = Frame(title, { BarTitle(title) }, onBack, below = below, strength = list::under) { padding ->
    LazyColumn(Modifier.fillMaxSize().imePadding(), list, padding, verticalArrangement = Arrangement.spacedBy(ROW_GAP), content = content)
}

// ------------------------------------------------------------------ home

@Composable
private fun HomeScreen(state: UiState, model: MainViewModel, open: (String) -> Unit) {
    val list = rememberLazyListState()
    Frame(
        "ZeroXWare", { GlitchTitle("ZeroXWare") }, centred = true, strength = list::under,
        actions = { IconButton({ open(Routes.APP) }) { Icon(Icons.Rounded.Settings, t("Приложение", "App")) } }
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize(), list, padding, verticalArrangement = Arrangement.spacedBy(ROW_GAP)) {
            item(key = "search") { SearchPill { open(Routes.SEARCH) } }
            item(key = "status") { StatusCard(state, model) { open(Routes.APP) } }
            FeatureCatalog.home.forEachIndexed { g, sections ->
                item(key = "space:$g") { Spacer(Modifier.height(16.dp)) }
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

/** A quiet row when all is well; otherwise what is missing, with the button that asks for it. */
@Composable
private fun StatusCard(state: UiState, model: MainViewModel, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val scopeOk = state.scopeStatus.contains("предоставлен")
    val context = LocalContext.current
    val checking = state.root == null || state.root == true && state.moduleActive == null
    // Vector names system_server's row so; Android's own label for it is no help here.
    val framework = t("Системный фреймворк", "System framework")
    val problem: Triple<String, String, (() -> Unit)?>? = when {
        checking -> null
        state.root == false -> Triple(t("Нет root", "No root"), t("Без него настройки не записываются", "Settings cannot be written without it"), model::checkRoot)
        state.moduleActive != true -> Triple(t("Модуль не активен", "The module is off"), t("Включите ZeroXWare в Vector", "Enable ZeroXWare in Vector"), null)
        // On vivo Vector's daemon can fail to post its request (vivo's Notification.Builder reads a
        // setting through a null context there): the card names what to tick in Vector by hand.
        !scopeOk && state.missingScope.isNotEmpty() -> Triple(t("Нужен доступ в Vector", "Vector access needed"),
            // The button adds through Vector's command line as root, with the service as without it.
            (if (state.scopeByCli || state.root == true) t("Нажмите, чтобы добавить в Vector: ", "Tap to add in Vector: ")
            else t("Разрешите в уведомлении Vector или отметьте в Vector → Модули → ZeroXWare: ", "Allow it in Vector's notification or tick in Vector → Modules → ZeroXWare: ")) +
                state.missingScope.joinToString { if (it == "android") framework else appLabel(context, it) }, model::requestVectorScope)
        !scopeOk -> Triple(t("Нужен доступ в Vector", "Vector access needed"), t("Разрешите его в уведомлении Vector", "Allow it in Vector's notification"), model::requestVectorScope)
        else -> null
    }
    val on = FeatureCatalog.features.count { state.values.on(it.key) && it.visible(state.values) } + if (IconLook.used(state.values) == IconLook.SYSTEM) 0 else 1
    val container = if (problem != null) c.errorContainer else c.row
    val content = if (problem != null) c.onErrorContainer else c.onSurface
    Surface(onClick, Modifier.fillMaxWidth().padding(top = 8.dp), shape = RoundedCornerShape(28.dp), color = container, contentColor = content) {
        Row(Modifier.heightIn(min = 72.dp).padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            val badge = if (problem != null) content else c.primaryContainer
            val mark = if (problem != null) container else c.onPrimaryContainer
            Box(Modifier.size(40.dp).clip(CircleShape).background(badge), contentAlignment = Alignment.Center) {
                if (checking) CircularProgressIndicator(Modifier.size(22.dp), color = mark, strokeWidth = 2.5.dp)
                else Icon(if (problem != null) Icons.Rounded.PriorityHigh else Icons.Rounded.Check, null, Modifier.size(22.dp), tint = mark)
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(problem?.first ?: if (checking) t("Проверяю доступ", "Checking access") else t("Модуль работает", "The module is on"), style = MaterialTheme.typography.bodyLarge)
                Text(problem?.second ?: t("Включено функций: $on", "Features on: $on"), style = MaterialTheme.typography.bodyMedium,
                    color = if (problem != null) content else c.onSurfaceVariant)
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
private fun SearchScreen(state: UiState, model: MainViewModel, onBack: () -> Unit, open: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val keyboard = LocalFocusManager.current
    // Not again on the way back from a found page.
    var asked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (!asked) { asked = true; focus.requestFocus() } }
    val list = rememberLazyListState()
    val found = remember(query, state.icons.packs) { find(query, state, model) }
    val c = MaterialTheme.colorScheme
    val hint = t("Найти настройку", "Find a setting")
    Frame(
        hint,
        {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) Text(hint, style = MaterialTheme.typography.bodyLarge, color = c.onSurfaceVariant)
                BasicTextField(
                    query, { query = it }, Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = hint },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = c.onSurface), singleLine = true, cursorBrush = SolidColor(c.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { keyboard.clearFocus() })
                )
            }
        },
        onBack, strength = list::under,
        actions = { if (query.isNotEmpty()) IconButton({ query = "" }) { Icon(Icons.Rounded.Close, t("Очистить", "Clear")) } }
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().imePadding(), list, padding, verticalArrangement = Arrangement.spacedBy(ROW_GAP)) {
            if (query.isNotBlank() && found.isEmpty()) item {
                Text(t("Ничего не найдено", "Nothing found"), Modifier.padding(20.dp), style = MaterialTheme.typography.bodyLarge, color = c.onSurfaceVariant)
            }
            itemsIndexed(found, key = { _, hit -> hit.key }) { i, hit ->
                Box(Modifier.animateItem()) {
                    LinkRow(hit.title, hit.path, Place(i, found.size), trailing = { if (hit.route != null) Chevron() else RowMark(Icons.Rounded.RestartAlt) }) {
                        keyboard.clearFocus()
                        if (hit.route != null) open(hit.route) else hit.action()
                    }
                }
            }
        }
    }
}

/** Something search has found: a place to open, or a thing to do. */
private class Hit(val key: String, val title: String, val path: String, val score: Int, val route: String? = null, val action: () -> Unit = {})

private val ICON_WORDS = Regex("(знач(ок|к)|икон)[а-я]*")

/** Search is blind to ё and takes any form of both words people use for icons. */
private fun plain(text: String) = text.lowercase().replace('ё', 'е').replace(ICON_WORDS, "значк")

private fun Txt?.has(word: String) = this != null && (word in plain(ru) || word in plain(en))

/** What has every word of [query] in its own texts or in the names of its pages, best first. */
private fun find(query: String, state: UiState, model: MainViewModel): List<Hit> {
    val words = plain(query).split(' ').filter { it.isNotBlank() }
    if (words.isEmpty()) return emptyList()
    val settings = FeatureCatalog.all
        .filter { it.option !== FeatureCatalog.FLUX_COLOR && it.option !== FeatureCatalog.FLUX_SHAPE }
        // Without an icon pack there is no place to show its settings.
        .filter { it.group?.look != IconLook.PACK || state.icons.packs.isNotEmpty() }
        // One that two looks of the icons share is listed once.
        .distinctBy { it.option.key }
        .mapNotNull { found ->
            val tab = found.group?.title?.takeIf { found.page.tabs } ?: found.group?.look?.takeIf { it != IconLook.PACK }?.let { IconLook.title(it) }
            val scores = words.map { w ->
                when {
                    found.option.title.has(w) -> 4
                    found.page.master === found.option && found.page.title.has(w) -> 4
                    found.option.summary.has(w) -> 3
                    found.pages.any { it.title.has(w) } || tab.has(w) -> 2
                    found.option.help.has(w) || found.page.summary.has(w) -> 1
                    else -> 0
                }
            }
            if (scores.any { it == 0 }) return@mapNotNull null
            // A page's own switch is not inside itself, nor is a page of one thing that has its name.
            val above = if (found.group == null || found.page.title.ru == found.option.title.ru) found.pages.dropLast(1) else found.pages
            val path = above.map { it.title.toString() } + listOfNotNull(tab?.toString())
            Hit(found.option.key, found.option.title.toString(), path.joinToString(" › "), scores.sum(), Routes.page(found.page.id, found.option.key))
        }
    val icons = Txt("Значки", "Icons")
    val iconsAt = Txt("Рабочий стол › Значки", "Home screen › Icons")
    val looks = IconLook.own.map { it to IconLook.title(it) }.mapNotNull { (look, title) ->
        val scores = words.map { w -> if (title.has(w)) 4 else if (IconLook.summary(look, null).has(w)) 3 else if (icons.has(w) || iconsAt.has(w)) 2 else 0 }
        if (scores.any { it == 0 }) null
        else Hit(IconLook.FOCUS + look, "$title", iconsAt.toString(), scores.sum(), Routes.page(FeatureCatalog.ICONS, IconLook.FOCUS + look))
    }
    val app = Txt("Приложение", "App")
    // A restart is an action behind one tap: only for who asks for it by name.
    val asks = words.any { w -> w.length > 2 && listOf("перезапустить", "перезапуск", "restart").any { it.startsWith(w) } }
    val restart = Txt("перезапустить перезапуск", "restart")
    val rest = listOf(
        Triple(Txt("Тема", "Theme"), app, Routes.APP), Triple(Txt("Тёмная тема", "Dark theme"), app, Routes.APP),
        Triple(Txt("Цвета обоев", "Wallpaper colours"), app, Routes.APP), Triple(Txt("Масштаб интерфейса", "Interface scale"), app, Routes.APP),
        Triple(Txt("Язык", "Language"), app, Routes.APP), Triple(Txt("Доступ root", "Root access"), app, Routes.APP),
        Triple(Txt("Доступ Vector", "Vector access"), app, Routes.APP), Triple(Txt("Экспорт настроек", "Export settings"), app, Routes.APP),
        Triple(Txt("Импорт настроек", "Import settings"), app, Routes.APP), Triple(Txt("Состояние хуков", "Hook status"), app, Routes.HOOKS),
        Triple(Txt("О приложении", "About"), app, Routes.ABOUT)
    ).filter { (title, _, _) -> words.all { title.has(it) } }.map { (title, path, route) -> Hit("app:${title.en}", title.toString(), path.toString(), 3 * words.size, route) } +
        Restart.entries.map { target -> target to Txt("Перезапустить: ${target.title.ru}", "Restart: ${target.title.en}") }
            .filter { (_, title) -> asks && words.all { title.has(it) || restart.has(it) } }
            .map { (target, title) -> Hit("restart:$target", title.toString(), t("Действие", "Action"), 3 * words.size) { model.restart(target) } }
    return (looks + settings + rest).sortedByDescending { it.score }
}

// ------------------------------------------------------------------ a page of settings

/** A page laid out as the lines of its list. */
private sealed class Line(val key: String) {
    class Master(val option: SwitchOption) : Line(option.key)
    class Text(key: String, val kind: Kind, val text: Txt) : Line(key)
    class Setting(val option: Option, val place: Place) : Line(option.key)
    class Header(val id: String) : Line("header:$id")
    enum class Kind { INTRO, LABEL, FOOTER }
}

private fun lines(page: Page, groups: List<Group>, values: Values, header: Boolean): List<Line> = buildList {
    if (header) page.header?.let { add(Line.Header(it)) }
    page.master?.let { add(Line.Master(it)) }
    page.intro?.let { add(Line.Text("intro", Line.Kind.INTRO, it)) }
    groups.forEachIndexed { i, group ->
        if (group.look != null && !IconLook.covers(group.look, IconLook.shown(values))) return@forEachIndexed
        val options = group.options.filter { it.visible(values) }
        if (options.isEmpty()) return@forEachIndexed
        group.title?.takeIf { !page.tabs }?.let { add(Line.Text("label:$i", Line.Kind.LABEL, it)) }
        options.forEachIndexed { at, option -> add(Line.Setting(option, Place(at, options.size))) }
        group.footer?.let { add(Line.Text("footer:$i", Line.Kind.FOOTER, it)) }
    }
}

@Composable
private fun PageScreen(page: Page, focus: String?, state: UiState, model: MainViewModel, onBack: () -> Unit, open: (String) -> Unit) {
    // On a low screen the preview goes with the list instead of standing over it.
    val header: (@Composable () -> Unit)? = page.header?.takeIf { !lowScreen() }?.let { { PageHeader(it, state.values, Modifier.padding(horizontal = sideRoom()).padding(bottom = 12.dp)) } }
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
) = Frame(page.title.toString(), { BarTitle(page.title.toString()) }, onBack, below = header, strength = list::under) { padding ->
    Lines(page, groups, focus, list, padding, state, model, open)
}

/** A page whose groups are tabs, a list each. */
@Composable
private fun TabsScreen(
    page: Page, focus: String?, state: UiState, model: MainViewModel, header: (@Composable () -> Unit)?, onBack: () -> Unit, open: (String) -> Unit
) {
    // A hidden setting's tab too: there is what hides it.
    val start = page.groups.indexOfFirst { g -> g.options.any { it.key == focus } }.coerceAtLeast(0)
    val pager = rememberPagerState(start) { page.groups.size }
    val lists = page.groups.map { rememberLazyListState() }
    val scope = rememberCoroutineScope()
    Frame(
        page.title.toString(), { BarTitle(page.title.toString()) }, onBack,
        strength = { lists[pager.currentPage].under() },
        below = {
            header?.invoke()
            PrimaryTabRow(pager.targetPage, Modifier.padding(horizontal = sideRoom() - 16.dp), containerColor = Color.Transparent, divider = {}) {
                page.groups.forEachIndexed { i, group ->
                    Tab(pager.targetPage == i, { scope.launch { pager.animateScrollToPage(i) } }, unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant) {
                        // Four names share the width at any scale: less padding than Material's 16 dp, and smaller letters before a cut-off word.
                        Box(Modifier.height(48.dp).padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
                            Text(group.title.toString(), maxLines = 1, style = MaterialTheme.typography.titleSmall, autoSize = TextAutoSize.StepBased(10.sp, MaterialTheme.typography.titleSmall.fontSize))
                        }
                    }
                }
            }
        }
    ) { padding ->
        // Swiping is the sliders': a finger that misses one must not turn the page.
        HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = page.groups.size, userScrollEnabled = false) { i ->
            Lines(page, listOf(page.groups[i]), focus, lists[i], padding.lower(8.dp), state, model, open)
        }
    }
}

private fun PaddingValues.lower(by: Dp): PaddingValues = with(LayoutDirection.Ltr) {
    PaddingValues(calculateLeftPadding(this), calculateTopPadding() + by, calculateRightPadding(this), calculateBottomPadding())
}

@Composable
private fun Lines(
    page: Page, groups: List<Group>, focus: String?, list: LazyListState, padding: PaddingValues, state: UiState, model: MainViewModel, open: (String) -> Unit
) {
    val low = lowScreen()
    val lines = lines(page, groups, state.values, low)
    // Search opens a page at one of its rows: bring it into sight once, and flash it.
    var found by rememberSaveable { mutableStateOf(focus == null) }
    var flash by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        if (found) return@LaunchedEffect
        found = true
        // A tab that does not have it has nothing to show.
        if (page.master?.key != focus && groups.none { g -> g.options.any { it.key == focus } }) return@LaunchedEffect
        // Hidden for now: the switch of a page that is off, or else the row before it, which is what it hangs on.
        val master = lines.firstOrNull { it is Line.Master }
        val before = groups.firstOrNull { g -> g.options.any { it.key == focus } }?.options.orEmpty().takeWhile { it.key != focus }
            .lastOrNull { it.visible(state.values) }
        val target = lines.firstOrNull { it.key == focus }
            ?: master?.takeUnless { page.master?.let { state.values.on(it.key, it.default) } == true }
            ?: lines.firstOrNull { it.key == before?.key } ?: master ?: return@LaunchedEffect
        val at = lines.indexOf(target)
        if (low) list.scrollToItem(at) else if (at > 3) list.scrollToItem(at - 2)
        flash = target.key
    }
    LazyColumn(Modifier.fillMaxSize().imePadding(), list, padding, verticalArrangement = Arrangement.spacedBy(ROW_GAP)) {
        itemsIndexed(lines, key = { _, line -> line.key }) { i, line ->
            val spec = MaterialTheme.motionScheme
            Box(Modifier.animateItem(spec.defaultEffectsSpec(), spec.defaultSpatialSpec(), spec.fastEffectsSpec())) {
                when (line) {
                    is Line.Header -> PageHeader(line.id, state.values, Modifier.padding(bottom = 12.dp))
                    is Line.Master -> MainSwitch(
                        page.title.toString(), state.values.on(line.option.key, line.option.default), flash == line.key
                    ) { model.set(line.option, line.option.value(it)) }
                    is Line.Text -> when (line.kind) {
                        Line.Kind.INTRO -> Intro(line.text.toString())
                        Line.Kind.LABEL -> SectionLabel(line.text.toString(), first = line === lines.first())
                        Line.Kind.FOOTER -> Footer(line.text.toString())
                    }
                    is Line.Setting -> {
                        // A list keeps its distance from the big switch, and from the list before it where no name stands between them.
                        val before = lines.getOrNull(i - 1)
                        val apart = line.place.first && (before is Line.Master || before is Line.Setting || before is Line.Text && before.kind == Line.Kind.FOOTER)
                        Box(if (apart) Modifier.padding(top = 16.dp) else Modifier) { SettingRow(line.option, line.place, flash == line.key, state, model, open) }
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
        is SwitchOption -> SwitchRow(title, summary, values.on(option.key, option.default), place, help, flash) { model.set(option, option.value(it)) }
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
            val now = if (option.page.id == FeatureCatalog.ICONS) t("Сейчас: ", "Now: ") + IconLook.title(IconLook.used(values), state.icons.packs) else summary
            LinkRow(title, now, place, checked = master?.let { values.on(it.key, it.default) }, flash = flash,
                trailing = if (master == null) ({ Chevron() }) else null,
                onChange = { on -> master?.let { model.set(it, it.value(on)) } }) { open(Routes.page(option.page.id)) }
        }
        is ShortcutOption -> LinkRow(title, summary, place, trailing = { Chevron() }) { open(Routes.page(option.page, option.focus)) }
        is BlockOption -> SettingBlock(option, place, flash, state, model)
    }
}

/** An app's name as the launcher shows it, or its package when it is gone. */
private fun appLabel(context: android.content.Context, pkg: String): String = runCatching {
    val pm = context.packageManager
    pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
}.getOrDefault(pkg)
