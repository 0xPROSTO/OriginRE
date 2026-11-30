package zrx.zeroxware

import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** An installed app as the pickers show it. */
private class AppEntry(val packageName: String, val label: String, val icon: ImageBitmap?)

private fun loadApp(pm: PackageManager, packageName: String): AppEntry = runCatching {
    val info = pm.getApplicationInfo(packageName, 0)
    AppEntry(packageName, pm.getApplicationLabel(info).toString(), runCatching { pm.getApplicationIcon(info).toBitmap(96, 96).asImageBitmap() }.getOrNull())
}.getOrElse { AppEntry(packageName, packageName, null) }

/** Apps with a launcher entry, by label; the picker's choices. */
private fun launchableApps(pm: PackageManager): List<AppEntry> =
    pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        .map { it.activityInfo.packageName }.distinct()
        .map { loadApp(pm, it) }
        .sortedBy { it.label.lowercase() }

@Composable
private fun AppIcon(icon: ImageBitmap?) {
    if (icon != null) Image(icon, null, Modifier.size(36.dp).clip(CircleShape))
    else Box(Modifier.size(36.dp))
}

/**
 * The apps "Any progress" leaves alone: each with a button to bring it back, and a picker to add
 * more. [onChange] gets the new comma-separated list.
 */
@Composable
fun ProgressExclusionsBlock(values: Values, onChange: (String) -> Unit) {
    val context = LocalContext.current
    val excluded = ProgressExclusions.parse(values[ProgressExclusions.SETTING])
    val entries by produceState(emptyList<AppEntry>(), excluded) {
        value = withContext(Dispatchers.IO) { excluded.map { loadApp(context.packageManager, it) } }
    }
    var picking by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        Text(t("Без островка", "Kept out of the island"), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyLarge)
        Text(
            if (excluded.isEmpty()) t("Все приложения с прогрессом попадают в островок", "Every app with progress goes to the island")
            else t("Прогресс этих приложений остаётся обычным уведомлением", "These apps' progress stays a plain notification"),
            Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        entries.forEach { app ->
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                AppIcon(app.icon)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(app.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(app.packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                IconButton({ onChange(ProgressExclusions.format(excluded - app.packageName)) }) {
                    Icon(Icons.Rounded.Close, t("Вернуть в островок", "Back to the island"))
                }
            }
        }
        FilledTonalButton({ picking = true }, Modifier.padding(start = 16.dp, top = 10.dp)) {
            Icon(Icons.Rounded.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(t("Добавить приложение", "Add an app"))
        }
    }
    if (picking) AppPickerDialog(excluded, { picking = false }) { onChange(ProgressExclusions.format(it)) }
}

/** All launchable apps with a search field; checking one adds it to [selected]. */
@Composable
private fun AppPickerDialog(selected: Set<String>, onDismiss: () -> Unit, onChange: (Set<String>) -> Unit) {
    val context = LocalContext.current
    val apps by produceState<List<AppEntry>?>(null) { value = withContext(Dispatchers.IO) { launchableApps(context.packageManager) } }
    var query by rememberSaveable { mutableStateOf("") }
    var chosen by remember { mutableStateOf(selected) }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton({ onChange(chosen); onDismiss() }) { Text(t("Готово", "Done")) } },
        dismissButton = { TextButton(onDismiss) { Text(t("Отмена", "Cancel")) } },
        title = { Text(t("Приложения без островка", "Apps kept out")) },
        text = {
            Column {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                    leadingIcon = { Icon(Icons.Rounded.Search, null) }, placeholder = { Text(t("Поиск", "Search")) })
                Spacer(Modifier.size(8.dp))
                val list = apps
                if (list == null) Text(t("Загружаю…", "Loading…"), Modifier.padding(16.dp))
                else {
                    val q = query.trim().lowercase()
                    val shown = if (q.isEmpty()) list else list.filter { q in it.label.lowercase() || q in it.packageName.lowercase() }
                    LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        items(shown, key = { it.packageName }) { app ->
                            val on = app.packageName in chosen
                            Row(
                                Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
                                    .clickable { chosen = if (on) chosen - app.packageName else chosen + app.packageName }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AppIcon(app.icon)
                                Spacer(Modifier.width(12.dp))
                                Text(app.label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Checkbox(on, null)
                            }
                        }
                    }
                }
            }
        }
    )
}

/**
 * Bluetooth devices SystemUI has seen connect, each with a switch: off keeps it out of the
 * island. [onChange] gets the new comma-separated list of excluded addresses.
 */
@Composable
fun BluetoothDevicesBlock(values: Values, onChange: (String) -> Unit) {
    val devices = BluetoothIsland.seen(values[BluetoothIsland.SETTING_SEEN])
    val excluded = ProgressExclusions.parse(values[BluetoothIsland.SETTING_EXCLUDED])
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        Text(t("Устройства", "Devices"), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyLarge)
        if (devices.isEmpty()) Text(
            t("Здесь появятся устройства после первого подключения", "Devices appear here after they first connect"),
            Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        devices.forEach { device ->
            val shown = device.address !in excluded
            Row(
                Modifier.fillMaxWidth()
                    .clickable { onChange(ProgressExclusions.format(if (shown) excluded + device.address else excluded - device.address)) }
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(device.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(device.address, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                androidx.compose.material3.Switch(shown, null)
            }
        }
    }
}

/** The glass style the hooks would read from these values. */
internal fun glassStyle(values: Values) = GlassStyleHook.Style(
    values.on(GlassStyleHook.SETTING_HIGHLIGHTS, true),
    values.int(GlassStyleHook.SETTING_TINT, 0),
    values.int(GlassStyleHook.SETTING_TINT_STRENGTH, 40).coerceIn(0, TYPED_MAX) / 100f,
    values.int(GlassStyleHook.SETTING_TONE, 0).coerceIn(-TYPED_MAX, TYPED_MAX) / 100f,
    values.int(GlassStyleHook.SETTING_BLUR, 100).coerceIn(0, TYPED_MAX) / 100f,
    values.int(GlassStyleHook.SETTING_SHADE_BLUR, 100).coerceIn(0, TYPED_MAX) / 100f,
    values.int(GlassStyleHook.SETTING_REFRACTION, 100).coerceIn(0, TYPED_MAX) / 100f,
    values.int(GlassStyleHook.SETTING_LIQUID, 100).coerceIn(1, TYPED_MAX) / 100f,
    values.int(GlassStyleHook.SETTING_FROST, 100).coerceIn(0, TYPED_MAX) / 100f,
    values.int(GlassStyleHook.SETTING_STROKE_ALPHA, 100).coerceIn(0, TYPED_MAX) / 100f,
    values.int(GlassStyleHook.SETTING_STROKE_WIDTH, 100).coerceIn(1, TYPED_MAX) / 100f,
    values.int(GlassStyleHook.SETTING_SATURATION, 100).coerceIn(0, TYPED_MAX) / 100f
)

/** vivo's real glass on three plates over a busy backdrop, following the sliders live. */
@Composable
fun GlassPreview(values: Values) {
    val style = glassStyle(values)
    androidx.compose.ui.viewinterop.AndroidView(
        factory = { GlassPreviewView(it) },
        update = { it.setStyle(style) },
        modifier = Modifier.fillMaxWidth().height(150.dp)
    )
}

/** Hooked processes and their features; problems first, each with its last messages. */
@Composable
fun HookStatusBlock(status: HookStatus) {
    val c = MaterialTheme.colorScheme
    androidx.compose.material3.Surface(shape = MaterialTheme.shapes.large, color = c.surfaceContainer, modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            status.processes.forEach { process ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(process.packageName, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (process.alive) "pid ${process.pid}" else t("перезапущен", "restarted"), style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant)
                }
                process.features.forEach { feature ->
                    Column(Modifier.padding(start = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(if (feature.ok) c.tertiary else c.error))
                            Spacer(Modifier.width(8.dp))
                            Text(feature.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            Text(t("хуков ${feature.registered} · сработало ${feature.applied}", "${feature.registered} hooks · ${feature.applied} applied"),
                                style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant)
                        }
                        feature.problems.forEach { problem ->
                            Text(problem, Modifier.padding(start = 16.dp, top = 2.dp), style = MaterialTheme.typography.bodySmall, color = c.error, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                        feature.notes.forEach { note ->
                            Text(note, Modifier.padding(start = 16.dp, top = 2.dp), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

/** Save every setting to a JSON file, or load one back. */
@Composable
fun BackupItems(model: MainViewModel) {
    val save = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri?.let(model::exportSettings)
    }
    val load = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(model::importSettings)
    }
    val stamp = remember { java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date()) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ save.launch("zeroxware-$stamp.json") }, Modifier.weight(1f).heightIn(min = 56.dp)) {
            Icon(androidx.compose.material.icons.Icons.Rounded.Upload, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(t("Экспорт", "Export"))
        }
        FilledTonalButton({ load.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }, Modifier.weight(1f).heightIn(min = 56.dp)) {
            Icon(androidx.compose.material.icons.Icons.Rounded.Download, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(t("Импорт", "Import"))
        }
    }
}
