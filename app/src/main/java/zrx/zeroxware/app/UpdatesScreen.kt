package zrx.zeroxware.app

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Update
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.Date
import zrx.zeroxware.BuildConfig

@Composable
internal fun UpdateButton(open: () -> Unit) {
    val updates = (LocalContext.current.applicationContext as ZeroXWareApp).updates
    val check = {
        updates.checkNow()
        open()
    }
    if ((updates.comparison ?: 0) <= 0) {
        IconButton(check) {
            Icon(Icons.Rounded.Update, t("Проверить обновления", "Check for updates"))
        }
        return
    }
    val c = MaterialTheme.colorScheme
    Surface(check, Modifier.padding(start = 8.dp).width(76.dp).height(40.dp), shape = CircleShape,
        color = c.primary, contentColor = c.onPrimary) {
        Row(horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Download, t("Доступно обновление", "Update available"), Modifier.size(25.dp))
            Box(Modifier.size(22.dp).background(c.onPrimary, CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.PriorityHigh, null, Modifier.size(16.dp), tint = c.primary)
            }
        }
    }
}

@Composable
internal fun UpdatesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val updates = (context.applicationContext as ZeroXWareApp).updates
    val newer = (updates.comparison ?: 0) > 0
    ListScreen(t("Обновления", "Updates"), onBack) {
        item { ReleaseStatus(updates) }
        item {
            LinkRow(
                if (newer) t("Скачать на GitHub", "Download on GitHub") else t("Последний релиз на GitHub", "Latest release on GitHub"),
                "0xPROSTO/OriginRE", Place(1, 2), if (newer) Icons.Rounded.Download else null,
                trailing = { RowMark(Icons.AutoMirrored.Rounded.OpenInNew) }
            ) { context.openUrl("$PROJECT_URL/releases/latest") }
        }
        item { SectionLabel(t("Автоматическая проверка", "Automatic checks")) }
        item {
            SwitchRow(t("Проверять в фоне", "Check in the background"), null,
                updates.enabled, if (updates.enabled) Place(0, 2) else Place.ALONE) { updates.configure(it) }
        }
        if (updates.enabled) {
            item {
                var choosing by rememberSaveable { mutableStateOf(false) }
                LinkRow(t("Частота проверки", "Check frequency"), updates.interval.label.toString(), Place(1, 2),
                    Icons.Rounded.Schedule, trailing = { Chevron() }) { choosing = true }
                if (choosing) FrequencyDialog(updates) { choosing = false }
            }
            item {
                Text(
                    if (updates.scheduleFailed) t("Не удалось запланировать проверку. Включите автопроверку заново.",
                        "Could not schedule a check. Turn automatic checks off and on again.")
                    else t("Без сети или в режиме энергосбережения проверка может пройти позже.",
                        "Checks may run later when offline or in battery saver mode."),
                    Modifier.padding(horizontal = 20.dp, vertical = 10.dp), style = MaterialTheme.typography.bodySmall,
                    color = if (updates.scheduleFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun FrequencyDialog(updates: AppUpdates, dismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(t("Частота проверки", "Check frequency")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                CheckInterval.entries.forEach { interval ->
                    val selected = updates.interval == interval
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton) {
                        updates.configure(true, interval)
                        dismiss()
                    }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected, onClick = null)
                        Spacer(Modifier.width(14.dp))
                        Text(interval.label.toString(), style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = { TextButton(dismiss) { Text(t("Отмена", "Cancel")) } }
    )
}

@Composable
private fun ReleaseStatus(updates: AppUpdates) {
    val context = LocalContext.current
    val c = MaterialTheme.colorScheme
    val comparison = updates.comparison
    val title = when {
        updates.checking -> t("Проверяю обновления…", "Checking for updates…")
        updates.failed -> t("Не удалось проверить", "Check failed")
        comparison == null -> t("Проверок ещё не было", "No checks yet")
        comparison > 0 -> t("Доступно обновление", "Update available")
        comparison < 0 -> t("Ваша версия новее", "Your version is newer")
        else -> t("Установлена последняя версия", "You’re up to date")
    }
    Segment(Place(0, 2)) {
        Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(64.dp).background(c.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                if (updates.checking) CircularProgressIndicator(Modifier.size(30.dp), color = c.onPrimaryContainer, strokeWidth = 3.dp)
                else Icon(when {
                    updates.failed -> Icons.Rounded.PriorityHigh
                    comparison == null -> Icons.Rounded.Update
                    comparison > 0 -> Icons.Rounded.Download
                    else -> Icons.Rounded.Check
                }, null, Modifier.size(32.dp), tint = c.onPrimaryContainer)
            }
            Spacer(Modifier.height(14.dp))
            Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Spacer(Modifier.height(6.dp))
            val local = BuildConfig.VERSION_NAME
            val remote = updates.latest?.let { "  ·  GitHub $it" }.orEmpty()
            Text(t("Установлено $local", "Installed $local") + remote, color = c.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            if (updates.lastSuccess > 0) {
                val date = Date(updates.lastSuccess)
                val whenChecked = "${DateFormat.getDateFormat(context).format(date)} · ${DateFormat.getTimeFormat(context).format(date)}"
                Text(t("Проверено $whenChecked", "Last checked $whenChecked"), color = c.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
            }
            if (updates.failed && !updates.checking) {
                Text(t("Проверьте доступ к GitHub и повторите попытку.", "Check your connection to GitHub and try again."),
                    Modifier.padding(top = 8.dp), color = c.error, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(16.dp))
            Button({ updates.checkNow() }, enabled = !updates.checking) {
                Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(t("Проверить сейчас", "Check now"))
            }
        }
    }
}
