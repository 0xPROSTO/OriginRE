package zrx.zeroxware

import android.content.ContentResolver
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Lines the Pop Out dents up with the physical keys. While it is open SystemUI keeps every dent
 * out ([EdgeKeys.SETTING_EDIT]), so moving a marker moves the real dent. Positions are
 * percentages of the display height. Leaving any way other than Save puts the old ones back.
 */
class KeyCalibrationActivity : ComponentActivity() {
    private class Key(val setting: String, val fallback: Float, val ru: String, val en: String)

    private val keys = listOf(
        Key(EdgeKeys.SETTING_VOLUME_UP_Y, EdgeKeys.DEFAULT_VOLUME_UP_Y, "Громкость +", "Volume +"),
        Key(EdgeKeys.SETTING_VOLUME_DOWN_Y, EdgeKeys.DEFAULT_VOLUME_DOWN_Y, "Громкость −", "Volume −"),
        Key(EdgeKeys.SETTING_POWER_Y, EdgeKeys.DEFAULT_POWER_Y, "Питание", "Power"),
    )
    private val writer by lazy { GlobalWriter(contentResolver, packageName) }
    private lateinit var before: List<Float>
    private var finished = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fullScreen()
        before = keys.map { Settings.Global.getString(contentResolver, it.setting)?.toFloatOrNull() ?: it.fallback }
        writer.start(EdgeKeys.SETTING_EDIT, "1")
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = leave(keep = false)
        })
        AppLanguage.init(this)
        val leftEdge = Settings.Global.getInt(contentResolver, EdgeKeys.SETTING_LEFT_SIDE, 0) == 1
        val heightPx = windowManager.currentWindowMetrics.bounds.height().toFloat()
        setContent {
            ZrxTheme(zrxMonet(dynamicDarkColorScheme(this), dark = true), zrxType(assets)) {
                Calibration(
                    labels = keys.map { t(it.ru, it.en) },
                    start = before,
                    displayHeight = heightPx,
                    leftEdge = leftEdge,
                    onChange = { i, percent -> writer.put(keys[i].setting, text(percent)) },
                    defaults = { keys.map { it.fallback }.onEachIndexed { i, v -> writer.put(keys[i].setting, text(v)) } },
                    onDone = { keep -> leave(keep) },
                )
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // Home or screen off ends the session too, so the dents never stay out.
        if (!isChangingConfigurations) leave(keep = false)
    }

    private fun leave(keep: Boolean) {
        if (finished) return
        finished = true
        val restore = if (keep) emptyList() else keys.mapIndexed { i, key -> key.setting to text(before[i]) }
        writer.finish(restore + (EdgeKeys.SETTING_EDIT to "0"))
        setResult(RESULT_OK)
        finish()
    }

    private fun text(percent: Float) = String.format(Locale.US, "%.1f", percent)

    private fun fullScreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        WindowInsetsControllerCompat(window, window.decorView).run {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}

/**
 * Settings.Global writes in order on one background thread. The app grants itself
 * WRITE_SECURE_SETTINGS through su once; until then, or if that fails, each write goes
 * through su.
 */
private class GlobalWriter(private val resolver: ContentResolver, private val packageName: String) {
    private val queue: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile private var direct = false

    fun start(key: String, value: String) = queue.execute {
        su("pm grant $packageName android.permission.WRITE_SECURE_SETTINGS 2>/dev/null; settings put global $key $value")
        direct = tryPut(key, value)
    }

    fun put(key: String, value: String) {
        if (queue.isShutdown) return
        queue.execute { if (!(direct && tryPut(key, value))) su("settings put global $key $value") }
    }

    /** Writes [last] and stops taking writes. */
    fun finish(last: List<Pair<String, String>>) {
        if (queue.isShutdown) return
        queue.execute {
            val left = if (direct) last.filterNot { (k, v) -> tryPut(k, v) } else last
            if (left.isNotEmpty()) su(left.joinToString("; ") { (k, v) -> "settings put global $k $v" })
        }
        queue.shutdown()
    }

    private fun tryPut(key: String, value: String) = runCatching { Settings.Global.putString(resolver, key, value) }.getOrDefault(false)

    private fun su(command: String) {
        runCatching { ProcessBuilder("su", "-c", command).redirectErrorStream(true).start().waitFor() }
    }
}

@Composable
private fun Calibration(
    labels: List<String>,
    start: List<Float>,
    displayHeight: Float,
    leftEdge: Boolean,
    onChange: (Int, Float) -> Unit,
    defaults: () -> List<Float>,
    onDone: (Boolean) -> Unit,
) {
    val c = zrx
    val percents = remember { start.map { mutableFloatStateOf(it) } }
    val held = remember { mutableIntStateOf(-1) }
    val markerHeight = 48.dp
    val markerPx = with(LocalDensity.current) { markerHeight.toPx() }
    BoxWithConstraints(Modifier.fillMaxSize().background(c.bg)) {
        // The activity is full screen, so its height is the display's; scale anyway in case it is not.
        val toLocal = constraints.maxHeight / displayHeight
        Column(Modifier.align(Alignment.Center).padding(horizontal = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Headline(t("Кнопки на краю", "Edge keys"), size = 28)
            Body(
                t("Ведите каждую метку вдоль края, пока вмятина не окажется напротив своей кнопки.", "Slide each marker along the edge until its dent sits opposite its key."),
                Modifier.padding(top = 8.dp), size = 14
            )
        }
        percents.forEachIndexed { i, percent ->
            val drag = rememberDraggableState { dy ->
                val next = (percent.floatValue + dy / toLocal / displayHeight * 100f).coerceIn(0f, 100f)
                percent.floatValue = next
                onChange(i, next)
            }
            val active = held.intValue == i
            val y = percent.floatValue / 100f * displayHeight * toLocal - markerPx / 2f
            Row(
                Modifier
                    .align(if (leftEdge) Alignment.TopStart else Alignment.TopEnd)
                    .offset { IntOffset(0, y.roundToInt()) }
                    .height(markerHeight)
                    .draggable(drag, Orientation.Vertical, onDragStarted = { held.intValue = i }, onDragStopped = { held.intValue = -1 }),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val tag: @Composable () -> Unit = {
                    Box(
                        Modifier
                            .background(if (active) c.accent else c.raised, RoundedCornerShape(14.dp))
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Figure("${labels[i]} · ${String.format(Locale.US, "%.1f", percent.floatValue)}%", color = if (active) c.onAccent else c.text)
                    }
                }
                val rule: @Composable () -> Unit = {
                    Box(Modifier.width(56.dp).height(3.dp).background(if (active) c.accent else c.dim.copy(alpha = 0.6f)))
                }
                if (leftEdge) { rule(); tag() } else { tag(); rule() }
            }
        }
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 36.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ZrxButton(t("Отмена", "Cancel"), { onDone(false) }, Modifier.weight(1f), primary = false)
            ZrxButton(t("По умолчанию", "Defaults"), { defaults().forEachIndexed { i, v -> percents[i].floatValue = v } }, Modifier.weight(1f), primary = false)
            ZrxButton(t("Готово", "Done"), { onDone(true) }, Modifier.weight(1f))
        }
    }
}
