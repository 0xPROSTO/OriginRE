package zrx.zeroxware.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import zrx.zeroxware.icons.IconLook

@Composable
internal fun SearchScreen(state: UiState, model: MainViewModel, onBack: () -> Unit, open: (String) -> Unit) {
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
