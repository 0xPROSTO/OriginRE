package zrx.zeroxware.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import zrx.zeroxware.BuildConfig

private const val FORUM_THREAD = "https://forum.zeroxware.cc/threads/20"

private fun Context.openUrl(url: String) {
    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/** The app's own settings: its look, the module's access, backup. */
@Composable
internal fun AppScreen(state: UiState, model: MainViewModel, onBack: () -> Unit, open: (String) -> Unit) {
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri -> uri?.let(model::exportSettings) }
    var loaded by rememberSaveable { mutableStateOf<Uri?>(null) }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> loaded = uri }
    loaded?.let { uri ->
        AlertDialog(
            onDismissRequest = { loaded = null },
            title = { Text(t("Заменить настройки?", "Replace the settings?")) },
            text = { Text(t("Значения из файла перезапишут текущие. Отменить нельзя — сначала сделайте экспорт.", "The file's values replace the current ones. There is no undo: export first.")) },
            confirmButton = { TextButton({ loaded = null; model.importSettings(uri) }) { Text(t("Заменить", "Replace")) } },
            dismissButton = { TextButton({ loaded = null }) { Text(t("Отмена", "Cancel")) } }
        )
    }
    ListScreen(t("Приложение", "App"), onBack) {
        item { SectionLabel(t("Вид", "Look"), first = true) }
        item {
            ChoiceRow(t("Тема", "Theme"), null, listOf(t("Системная", "System"), t("Тёмная", "Dark"), t("Светлая", "Light")), state.appThemeMode, Place(0, 4), onSelect = model::setAppThemeMode)
        }
        item { SwitchRow(t("Цвета обоев", "Wallpaper colours"), t("Вместо палитры ZeroXWare", "Instead of ZeroXWare's palette"), state.monetColors, Place(1, 4), onChange = model::setMonetColors) }
        item { SliderRow(t("Масштаб интерфейса", "Interface scale"), state.uiScale.toInt(), 100, UI_SCALES, UI_SCALES_TYPED, "%", Place(2, 4), live = false) { model.setUiScale(it.toFloat()) } }
        item {
            ChoiceRow(t("Язык", "Language"), null, listOf("Русский", "English"), if (state.language == AppLanguage.RUSSIAN) 0 else 1, Place(3, 4)) {
                model.setLanguage(if (it == 0) AppLanguage.RUSSIAN else AppLanguage.ENGLISH)
            }
        }
        item { SectionLabel(t("Модуль", "Module")) }
        item {
            LinkRow(t("Доступ root", "Root access"), when (state.root) { true -> t("Выдан", "Granted"); false -> t("Нет, нажмите для проверки", "Denied, tap to check"); null -> t("Проверяю…", "Checking…") },
                Place(0, 3), trailing = { RowMark(Icons.Rounded.Refresh) }) { model.checkRoot() }
        }
        item {
            LinkRow(t("Доступ Vector", "Vector access"), vectorAccess(state), Place(1, 3), trailing = { RowMark(Icons.Rounded.Refresh) }) { model.requestVectorScope() }
        }
        item {
            LinkRow(t("Состояние хуков", "Hook status"), t("Что работает и что сломала прошивка", "What works and what a firmware broke"), Place(2, 3), trailing = { Chevron() }) { open(Routes.HOOKS) }
        }
        item { SectionLabel(t("Резервная копия", "Backup")) }
        item {
            LinkRow(t("Экспорт", "Export"), t("Все настройки в один файл", "Every setting in one file"), Place(0, 2), trailing = { RowMark(Icons.Rounded.Upload) }) {
                save.launch("zeroxware-${SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())}.json")
            }
        }
        item {
            LinkRow(t("Импорт", "Import"), t("Из сохранённого файла", "From a saved file"), Place(1, 2), trailing = { RowMark(Icons.Rounded.Download) }) {
                load.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
        item {
            LinkRow(t("О приложении", "About"), "ZeroXWare ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", Place.ALONE, trailing = { Chevron() }) { open(Routes.ABOUT) }
        }
    }
}

/** What the hooked processes say of themselves, read when the screen opens. */
@Composable
internal fun HooksScreen(state: UiState, model: MainViewModel, onBack: () -> Unit) {
    LaunchedEffect(Unit) { model.loadHookStatus() }
    val status = state.hookStatus
    ListScreen(t("Состояние хуков", "Hook status"), onBack) {
        when {
            state.hookStatusLoading || status == null -> item {
                Column(Modifier.fillMaxWidth().padding(top = 96.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Text(t("Читаю журналы процессов…", "Reading process logs…"), Modifier.padding(top = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            else -> {
                item {
                    LinkRow(
                        when {
                            status.error != null -> t("Журналы не прочитаны", "The logs could not be read")
                            status.processes.isEmpty() -> t("Журналов нет", "No logs yet")
                            status.problemCount == 0 -> t("Проблем нет", "No problems")
                            else -> t("Функций с проблемами: ${status.problemCount}", "Features with problems: ${status.problemCount}")
                        },
                        status.error ?: t("Процессов: ${status.processes.size}", "Processes: ${status.processes.size}"),
                        Place.ALONE, Icons.Rounded.MonitorHeart, trailing = { RowMark(Icons.Rounded.Refresh) }
                    ) { model.loadHookStatus() }
                }
                status.processes.forEach { process ->
                    item(key = process.packageName + process.pid) { HookProcess(process) }
                }
            }
        }
    }
}

@Composable
internal fun AboutScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    ListScreen(t("О приложении", "About"), onBack) {
        item {
            Column(Modifier.fillMaxWidth().padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Wordmark()
                Text("${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · vivo X300 · OriginOS 7", Modifier.padding(top = 8.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item { InfoRow(t("Автор", "Author"), "ZeroX", Icons.Rounded.Person, Place(0, 2)) }
        item {
            InfoRow(t("Источник", "Source"), t("zeroxware.cc или личные сообщения автору в Telegram. Других источников модуля нет",
                "zeroxware.cc or a direct message to the author on Telegram. The module has no other sources"), Icons.Rounded.Verified, Place(1, 2))
        }
        item { Spacer(Modifier.height(16.dp)) }
        val links = listOf(
            Triple(t("Тред на форуме", "Forum thread"), "forum.zeroxware.cc", Icons.Rounded.Forum) to FORUM_THREAD,
            Triple("Telegram", "@ProjectEVA02", Icons.AutoMirrored.Rounded.Send) to "https://t.me/ProjectEVA02",
            Triple("GitHub", t("0xPROSTO, исходный код под GPLv3", "0xPROSTO, source code under GPLv3"), Icons.Rounded.Code) to "https://github.com/0xPROSTO"
        )
        links.forEachIndexed { i, (texts, url) ->
            item {
                LinkRow(texts.first, texts.second, Place(i, links.size), texts.third,
                    trailing = { RowMark(Icons.AutoMirrored.Rounded.OpenInNew) }) { context.openUrl(url) }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
        item { LicensesRow(Place.ALONE) }
    }
}

@Composable
private fun InfoRow(title: String, text: String, icon: ImageVector, place: Place) = Segment(place) {
    Row(Modifier.heightIn(min = 72.dp).padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        IconBadge(icon)
        Column(Modifier.padding(start = 16.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The app's name in full, as wide as the page allows. */
@Composable
private fun Wordmark() = ProvideTextStyle(MaterialTheme.typography.displaySmall) { GlitchTitle("ZeroXWare") }

// ------------------------------------------------------------------ intro

/** First start: what the module needs before it can do anything. */
@Composable
fun IntroScreen(model: MainViewModel) {
    val c = MaterialTheme.colorScheme
    // Touches stop here: the screens lie right below.
    Column(Modifier.fillMaxSize().background(c.page).pointerInput(Unit) {}.statusBarsPadding().navigationBarsPadding().padding(horizontal = maxOf(24.dp, sideRoom()))) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center) {
            Spacer(Modifier.height(48.dp))
            Wordmark()
            Text(t("Системные твики для vivo X300", "System tweaks for the vivo X300"), Modifier.padding(top = 4.dp, bottom = 40.dp),
                style = MaterialTheme.typography.titleMedium, color = c.onSurfaceVariant)
            val steps = listOf(
                Triple(Icons.Rounded.Security, "Root", t("Записывает настройки. Подтвердите запрос доступа", "Writes the settings. Approve the access prompt")),
                Triple(Icons.Rounded.Extension, "Vector", t("Меняет SystemUI и рабочий стол. Включите модуль и подтвердите scope", "Changes SystemUI and the home screen. Enable the module and approve the scope")),
                Triple(Icons.Rounded.Tune, t("Разделы", "Sections"), t("Функции включаются по одной, ничего не меняется само", "Features turn on one by one, nothing changes by itself"))
            )
            Column(verticalArrangement = Arrangement.spacedBy(ROW_GAP)) {
                steps.forEachIndexed { i, (icon, title, text) -> InfoRow(title, text, icon, Place(i, steps.size)) }
            }
            Spacer(Modifier.height(24.dp))
        }
        Button(model::acceptIntro, Modifier.fillMaxWidth().padding(vertical = 24.dp).height(56.dp)) { Text(t("Начать", "Start"), style = MaterialTheme.typography.titleMedium) }
    }
}

/** What Vector has granted. */
private fun vectorAccess(state: UiState): String = when {
    state.moduleActive == null -> t("Проверяю…", "Checking…")
    state.moduleActive == false -> t("Включите ZeroXWare в Vector", "Enable ZeroXWare in Vector")
    state.scope.problem != null -> state.scope.problem.toString()
    state.scope.complete -> t("Предоставлен", "Granted")
    else -> t("Не хватает: ", "Missing: ") + state.scope.missing.joinToString()
}
