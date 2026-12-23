@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package zrx.zeroxware.app

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import zrx.zeroxware.icons.IconLook

@Composable
internal fun HomeScreen(state: UiState, model: MainViewModel, open: (String) -> Unit) {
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
    val missing = state.scope.missing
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
        missing.isNotEmpty() -> Triple(t("Нужен доступ в Vector", "Vector access needed"),
            // The button adds through Vector's command line as root, with the service as without it.
            (if (state.scope.byCli || state.root == true) t("Нажмите, чтобы добавить в Vector: ", "Tap to add in Vector: ")
            else t("Разрешите в уведомлении Vector или отметьте в Vector → Модули → ZeroXWare: ", "Allow it in Vector's notification or tick in Vector → Modules → ZeroXWare: ")) +
                missing.joinToString { if (it == "android") framework else appLabel(context, it) }, model::requestVectorScope)
        !state.scope.complete -> Triple(t("Нужен доступ в Vector", "Vector access needed"), t("Разрешите его в уведомлении Vector", "Allow it in Vector's notification"), model::requestVectorScope)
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
                Button(ask, colors = ButtonDefaults.buttonColors(containerColor = content, contentColor = container)) { Text(t("Запросить", "Request")) }
            }
        }
    }
}

/** An app's name as the launcher shows it, or its package when it is gone. */
private fun appLabel(context: Context, pkg: String): String = runCatching {
    val pm = context.packageManager
    pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
}.getOrDefault(pkg)
