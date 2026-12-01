package zrx.zeroxware

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp

/** The notice and every license text the APK ships, in the order they are shown. */
private val LICENSE_FILES = listOf("NOTICE.txt", "Apache-2.0.txt", "OFL-1.1-GoogleSansFlex.txt")

/** The About screen's last line: open-source components, and their licenses on a tap. */
@Composable
internal fun LicensesFooter() {
    var open by rememberSaveable { mutableStateOf(false) }
    Text(
        t("Использует открытый код: libxposed, AndroidX, miuix, Backdrop, Material Icons и шрифты Google Sans Flex и Montserrat. Лицензии",
            "Uses open-source code: libxposed, AndroidX, miuix, Backdrop, Material Icons and the Google Sans Flex and Montserrat fonts. Licenses"),
        Modifier.fillMaxWidth().clickable { open = true }.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 8.dp),
        style = MaterialTheme.typography.bodySmall.copy(textDecoration = TextDecoration.Underline),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (open) LicensesDialog { open = false }
}

@Composable
private fun LicensesDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val text = remember {
        LICENSE_FILES.joinToString("\n\n" + "─".repeat(24) + "\n\n") { name ->
            runCatching { context.assets.open("licenses/$name").bufferedReader().use { it.readText().trimEnd() } }
                .getOrElse { "licenses/$name: ${it.message}" }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(t("Лицензии открытого кода", "Open-source licenses")) },
        text = {
            Text(
                text,
                Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            )
        },
        confirmButton = { TextButton(onDismiss) { Text(t("Закрыть", "Close")) } },
    )
}
