package zrx.zeroxware.launcher

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import de.robv.android.xposed.XC_MethodHook
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.math.sqrt
import zrx.zeroxware.app.dark
import zrx.zeroxware.app.on
import zrx.zeroxware.app.page
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.VivoPlugin

/**
 * "Shake to fall": a shake on the home screen lets every icon, folder, widget and dock icon drop
 * as a rigid body along the phone's real gravity ([PileView]). Another shake, a double tap on
 * empty space, Home or leaving the launcher sends everything back. vivo's control center does the
 * same with its tiles, on a switch of its own ([installControlCenter]).
 */
object ShakeToFall {
    const val SETTING_ENABLED = "zeroxware_shake_physics"
    const val SETTING_CONTROL_CENTER = "zeroxware_shake_control_center"
    /** Debug: any new value shakes for you. */
    internal const val SETTING_TEST = "zeroxware_shake_physics_test"
    /** Debug: "x,y" in m/s², screen axes, replaces the accelerometer for a phone lying flat. */
    internal const val SETTING_TEST_GRAVITY = "zeroxware_shake_physics_gravity"

    internal const val LAUNCHER = "com.bbk.launcher2"
    internal const val LAUNCHER_ACTIVITY = "com.bbk.launcher2.Launcher"
    /** OriginOS 7's launcher inlines Activity.onResume into this class, so the hooks go here. */
    private const val LAUNCHER_LIFECYCLE = "com.bbk.launcher2.LauncherMain"
    private const val PLUGIN = "com.vivo.systemuiplugin"
    private const val PANEL_WINDOW = "$PLUGIN.systemui.vivoqscenter.QSCenterWindowView"
    private const val PANEL_MONITOR = "$PLUGIN.VivoSystemUIUpdateMonitorDelegator"

    private val homeHooked = AtomicBoolean(false)
    private val panelHooked = AtomicBoolean(false)
    private val panelClasses: MutableSet<Class<*>> = Collections.newSetFromMap(WeakHashMap())
    private var home: HomeShaker? = null
    private var panel: PanelShaker? = null

    internal fun on(context: Context, key: String) = Settings.Global.getInt(context.contentResolver, key, 0) == 1

    /** The class whose onResume / onPause are the launcher activity's. */
    internal fun lifecycle(loader: ClassLoader): Class<*> =
        if (Build.VERSION.SDK_INT >= 37) HookDiagnostics.findClass(LAUNCHER_LIFECYCLE, false, loader) else Activity::class.java

    /** Whether icons lie in a pile on the home screen or are flying back from one. */
    internal fun homeBusy(): Boolean = home?.busy() == true

    /** The same for the tiles of the control center. */
    internal fun panelBusy(): Boolean = panel?.busy() == true

    fun install(loader: ClassLoader) {
        if (!homeHooked.compareAndSet(false, true)) return
        val lifecycle = lifecycle(loader)
        onLauncher(lifecycle, "onResume", after = true) { homeFor(it).resumed() }
        onLauncher(lifecycle, "onPause", after = false) { current(it)?.paused() }
        // Home pressed on the home screen arrives as a new intent, without a pause.
        onLauncher(Activity::class.java, "performNewIntent", after = false) { current(it)?.putBack(animated = true) }
        HookDiagnostics.event("ShakeToFall", "REGISTERED", "launcher lifecycle")
    }

    private fun onLauncher(type: Class<*>, method: String, after: Boolean, action: (Activity) -> Unit) {
        HookBridge.hookAllMethods(type, method, object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                if (!after) launcher(param)?.let(action)
            }

            override fun afterSafe(param: MethodHookParam) {
                if (after) launcher(param)?.let(action)
            }
        })
    }

    internal fun launcher(param: XC_MethodHook.MethodHookParam): Activity? =
        (param.thisObject as? Activity)?.takeIf { it.packageName == LAUNCHER && it.javaClass.name == LAUNCHER_ACTIVITY }

    private fun current(activity: Activity) = home?.takeIf { it.owns(activity) }

    private fun homeFor(activity: Activity): HomeShaker = current(activity) ?: HomeShaker(activity).also {
        home?.release()
        home = it
    }

    /**
     * The same in vivo's control center: while the panel is open its tiles fall, and closing it
     * puts them back. The panel belongs to vivo's plugin, which SystemUI loads later with a class
     * loader of its own.
     */
    fun installControlCenter() {
        if (!panelHooked.compareAndSet(false, true)) return
        VivoPlugin.onLoaded { loader ->
            val window = VivoPlugin.find(loader, PANEL_WINDOW) ?: return@onLoaded
            if (panelClasses.add(window)) hookPanel(window)
        }
    }

    private fun hookPanel(window: Class<*>) {
        HookBridge.hookAllConstructors(window, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val view = param.thisObject as? FrameLayout ?: return
                panel?.release()
                panel = PanelShaker(view)
            }
        })
        // With tiles on the floor the panel's own swipes (up to close, sideways to the
        // notifications) would take every drag, so its touches go to the pile instead. The home
        // gesture from the screen's edge never reaches the window and still closes it.
        HookBridge.hookAllMethods(window, "dispatchTouchEvent", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val pile = panel?.takeIf { it.owns(param.thisObject) }?.pile() ?: return
                val event = param.args[0] as? MotionEvent ?: return
                param.result = pile.forward(event)
            }
        })
        val monitor = HookDiagnostics.findClass(PANEL_MONITOR, false, window.classLoader)
        HookBridge.hookAllMethods(monitor, "onQSCenterStateChanged", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val open = param.args.getOrNull(0) as? Boolean ?: return
                val shaker = panel ?: return
                val view = shaker.window.get() ?: return
                if (open && on(view.context, SETTING_CONTROL_CENTER)) shaker.listen(view.context)
                else {
                    shaker.stopListening()
                    shaker.putBack(animated = false)
                }
            }
        })
        HookDiagnostics.event("ShakeControlCenter", "REGISTERED", "panel window and its open state")
    }
}

/** What falls: [pieces] become bodies in a pile laid over [bounds] of [host], whose edges are the walls. */
internal class Stage(
    val host: FrameLayout,
    val pieces: List<View>,
    val bounds: Rect,
    /** Raised over everything else while the pile lies (the workspace over the dock's blur). */
    val lift: View? = null,
    /** Pushed back meanwhile (the page indicator, laid out after the dock). */
    val sink: List<View> = emptyList(),
)

/** Waits for a shake and runs the fall and the way home; a subclass says what falls. */
internal abstract class Shaker(context: Context, val feature: String) : SensorEventListener {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val accelerometer = sensors?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var listening = false
    private var quick = false
    /** Watches the test trigger setting; dropped in [release] so a replaced shaker frees its activity. */
    private var testWatch: Pair<ContentResolver, ContentObserver>? = null
    private var falling: PileView? = null
    private var homing: PileView? = null
    /** Apparent acceleration in screen axes, m/s² (x right, y down): what the pile falls along. */
    val gravity = floatArrayOf(0f, SensorManager.GRAVITY_EARTH)
    private var fixedGravity: FloatArray? = null
    private val peaks = ArrayDeque<Long>()
    private var lastToggle = 0L

    /** What may fall right now, or null (no focus, hidden). */
    protected abstract fun stage(): Stage?

    /** [view]'s body as one rounded rect in its own coordinates, where the generic outline is wrong. */
    open fun glass(view: View): Pair<RectF, Float>? = null

    /** Views that only look right upright slide without turning. */
    open fun upright(view: View): Boolean = false

    open fun beforeFall(views: List<View>) = Unit
    open fun afterReturn() = Unit

    /** The pile while things lie on the floor. */
    fun pile(): PileView? = falling

    /** A pile lies or is on its way home. */
    fun busy(): Boolean = falling != null || homing != null

    private fun register() {
        listening = sensors?.registerListener(this, accelerometer,
            if (quick) SensorManager.SENSOR_DELAY_GAME else SensorManager.SENSOR_DELAY_UI) == true
    }

    /** Few samples while waiting for a shake, game rate while the pile follows gravity. */
    private fun rate(fast: Boolean) {
        if (quick == fast) return
        quick = fast
        if (listening && accelerometer != null) {
            sensors?.unregisterListener(this)
            register()
        }
    }

    fun listen(context: Context) {
        readFixedGravity(context)
        if (testWatch == null) watchTest(context)
        if (!listening && accelerometer != null) register()
        HookDiagnostics.event(feature, "SENSOR_REGISTERED", "listening=$listening accelerometer=${accelerometer != null}")
    }

    private fun watchTest(context: Context) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                readFixedGravity(context)
                HookDiagnostics.event(feature, "TEST_TRIGGER", "listening=$listening gravity=${fixedGravity?.joinToString()}")
                if (listening) toggle()
            }
        }
        val resolver = context.contentResolver
        resolver.registerContentObserver(Settings.Global.getUriFor(ShakeToFall.SETTING_TEST), false, observer)
        testWatch = resolver to observer
    }

    private fun readFixedGravity(context: Context) {
        fixedGravity = Settings.Global.getString(context.contentResolver, ShakeToFall.SETTING_TEST_GRAVITY)
            ?.split(',')?.mapNotNull { it.trim().toFloatOrNull() }?.takeIf { it.size == 2 }?.toFloatArray()
        fixedGravity?.copyInto(gravity)
    }

    fun stopListening() {
        if (listening) sensors?.unregisterListener(this)
        listening = false
    }

    fun release() {
        testWatch?.let { (resolver, observer) -> runCatching { resolver.unregisterContentObserver(observer) } }
        testWatch = null
        stopListening()
        putBack(animated = false)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        val (ax, ay, az) = event.values
        // The pile feels the opposite of what the sensor reads; the screen's y axis points down.
        gravity[0] += (-ax - gravity[0]) * SENSOR_WEIGHT
        gravity[1] += (ay - gravity[1]) * SENSOR_WEIGHT
        fixedGravity?.copyInto(gravity)
        onJolt(sqrt(ax * ax + ay * ay + az * az) / SensorManager.GRAVITY_EARTH)
    }

    /** [SHAKE_PEAKS] jolts over [SHAKE_G] within [SHAKE_WINDOW_MS] make a shake. */
    private fun onJolt(g: Float) {
        if (g < SHAKE_G) return
        val now = SystemClock.uptimeMillis()
        if (peaks.isNotEmpty() && now - peaks.last() < PEAK_GAP_MS) return
        peaks.addLast(now)
        while (now - peaks.first() > SHAKE_WINDOW_MS) peaks.removeFirst()
        if (peaks.size < SHAKE_PEAKS || now - lastToggle <= SHAKE_COOLDOWN_MS) return
        peaks.clear()
        lastToggle = now
        toggle()
    }

    private fun toggle() {
        runCatching { if (falling == null) fall() else putBack(animated = true) }.onFailure {
            HookDiagnostics.event(feature, "CALLBACK_ERROR", "shake", it)
            runCatching { putBack(animated = false) }
        }
    }

    private fun fall() {
        if (homing != null) return
        val stage = stage() ?: return
        if (stage.pieces.isEmpty()) return HookDiagnostics.event(feature, "NOT_APPLIED", "nothing to drop")
        val bounds = stage.bounds
        val pile = PileView(stage.host.context, this)
        stage.host.addView(pile, FrameLayout.LayoutParams(bounds.width(), bounds.height()).also { it.setMargins(bounds.left, bounds.top, 0, 0) })
        val hostAt = IntArray(2).also(stage.host::getLocationOnScreen)
        val origin = intArrayOf(hostAt[0] + bounds.left, hostAt[1] + bounds.top)
        pile.free(stage)
        rate(fast = true)
        beforeFall(stage.pieces)
        for (view in stage.pieces) pile.add(view, origin)
        pile.start()
        falling = pile
        HookDiagnostics.applied(feature, "pile of ${stage.pieces.size}")
        pile.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    fun putBack(animated: Boolean) {
        val pile = falling
        if (pile == null) {
            // Asked to snap while a pile is still flying home: that one ends now.
            if (!animated) homing?.let { homing = null; it.finish() }
            return
        }
        falling = null
        rate(fast = false)
        HookDiagnostics.applied(feature, "back home")
        if (!animated) return pile.finish()
        homing = pile
        pile.flyHome {
            pile.finish()
            if (homing === pile) homing = null
        }
    }

    private companion object {
        const val SHAKE_G = 2.1f
        const val SHAKE_PEAKS = 3
        const val SHAKE_WINDOW_MS = 700L
        const val SHAKE_COOLDOWN_MS = 1_200L
        /** Jolts closer than this are one jolt. */
        const val PEAK_GAP_MS = 90L
        /** How much each sensor sample moves the smoothed gravity. */
        const val SENSOR_WEIGHT = 0.65f
    }
}

private fun ViewGroup.kids(): Sequence<View> = (0 until childCount).asSequence().map(::getChildAt)

/** The launcher: the page that shows and the dock. */
private class HomeShaker(activity: Activity) : Shaker(activity, "ShakeToFall") {
    private val activity = WeakReference(activity)

    fun owns(other: Activity) = activity.get() === other

    fun resumed() {
        val act = activity.get() ?: return
        if (ShakeToFall.on(act, ShakeToFall.SETTING_ENABLED)) listen(act) else release()
    }

    /** Swiping up to recents pauses the launcher while it still shows: the pile flies home rather than snapping. */
    fun paused() {
        stopListening()
        putBack(animated = true)
    }

    override fun stage(): Stage? {
        val act = activity.get()?.takeIf { it.hasWindowFocus() } ?: return null
        val host = act.findViewById<FrameLayout>(android.R.id.content) ?: return null
        fun view(name: String): View? = act.findViewById(act.resources.getIdentifier(name, "id", ShakeToFall.LAUNCHER))
        val workspace = view("workspace")
        val pieces = items(act, workspace as? ViewGroup, view("hotseat") as? ViewGroup)
        return Stage(host, pieces, Rect(0, 0, host.width, host.height), lift = workspace, sink = listOfNotNull(view("workspace_indicator")))
    }

    /** Icons, folders and widgets on the page that shows, and the dock's icons. */
    private fun items(act: Activity, workspace: ViewGroup?, dock: ViewGroup?): List<View> {
        val screen = act.resources.displayMetrics.widthPixels
        val at = IntArray(2)
        val page = workspace?.kids().orEmpty().filter { page ->
            if (page !is ViewGroup || page.visibility != View.VISIBLE) return@filter false
            page.getLocationOnScreen(at)
            at[0] + page.width / 2 in 0..screen
        }
        val docked = dock?.kids().orEmpty().filter { it is ViewGroup && "CellLayout" in it.javaClass.name }
        return (page + docked)
            .mapNotNull { layout -> (layout as ViewGroup).kids().firstOrNull { it is ViewGroup && it.javaClass.name.endsWith("ShortcutAndWidgetContainer") } as? ViewGroup }
            .flatMap { cells -> cells.kids().filter { it.visibility == View.VISIBLE && it.alpha >= 0.05f && it.width > 0 && it.height > 0 } }
            .toList()
    }
}

/** Tiles of vivo's control center; the tile area below the header holds the pile. */
private class PanelShaker(host: FrameLayout) : Shaker(host.context, "ShakeControlCenter") {
    val window = WeakReference(host)

    fun owns(view: Any?) = window.get() === view

    override fun stage(): Stage? {
        val root = window.get() ?: return null
        // The panel view stays shown behind the keyguard: only a fully pulled-down panel drops.
        if (!root.isShown || !root.hasWindowFocus() || !fullyExpanded(root)) return null
        val tiles = ArrayList<View>()
        collectTiles(root, tiles)
        val area = tiles.firstOrNull()?.let { tileArea(it, root) } ?: Rect(0, 0, root.width, root.height)
        val rootAt = IntArray(2).also { root.getLocationOnScreen(it) }
        val at = IntArray(2)
        // Scrolled-off tiles stay put: only those whose centre is in the visible area drop.
        val visible = tiles.filter {
            it.getLocationOnScreen(at)
            area.contains(at[0] - rootAt[0] + it.width / 2, at[1] - rootAt[1] + it.height / 2)
        }
        // Like icons on the home screen, the tiles fall to the edges of the screen, not of their grid.
        return Stage(root, visible, Rect(0, 0, root.width, root.height))
    }

    /**
     * A tile's body is its glass: tiles are padded past it (a small tile keeps room for a
     * label) and vivo rounds the glass with G2 corners, which sit as far in as a circle of
     * [G2_ROUND] times their radius. A slider's glass is its seekbar; its fill view only
     * covers the current level. Big tiles stack glass views of their full size; the tightest
     * corner among them counts.
     */
    override fun glass(view: View): Pair<RectF, Float>? {
        val tile = view as? ViewGroup ?: return null
        val layers = find(tile) { isSeekBar(it) }?.let { listOf(it) } ?: largestEffects(tile)
        val glass = layers.firstOrNull() ?: return null
        val rect = Rect(0, 0, glass.width, glass.height)
        if (glass !== tile) tile.offsetDescendantRectToMyCoords(glass, rect)
        if (rect.width() < tile.width * 0.4f || rect.height() < tile.height * 0.4f) return null
        val own = layers.mapNotNull { cornerRadius(it) }.minOrNull()
        val radius = own ?: (min(rect.width(), rect.height()) * 0.36f)
        HookDiagnostics.event("ShakeControlCenter", "GLASS", "${tile.javaClass.simpleName} ${rect.width()}x${rect.height()} r=${radius.toInt()}" + if (own == null) " estimated" else "")
        return RectF(rect) to radius * G2_ROUND
    }

    /** Slider fills drawn by the module while they turn, with the background they had. */
    private val fills = ArrayList<Pair<View, Drawable?>>()

    /**
     * vivo draws a slider's fill (the effect view inside its seekbar) as a material region in
     * screen space: turned, it shows as the upright box around the fill (an empty vertical fill
 * keeps the region of its last level). While the tiles fall
     * the fill's material is faded out and a plain fill of its colour, clipped like the track,
     * turns with the slider instead.
     */
    override fun beforeFall(views: List<View>) {
        for (tile in views) {
            val bar = (tile as? ViewGroup)?.let { find(it) { v -> isSeekBar(v) } } as? ViewGroup ?: continue
            val radius = cornerRadius(bar) ?: (bar.width / 2f)
            for (i in 0 until bar.childCount) {
                val fill = bar.getChildAt(i)
                // An empty fill (volume 0) still counts: vivo shrinks the view but keeps the
                // material region of the last non-zero level, which shows once the slider turns.
                if (fill.visibility != View.VISIBLE || !fill.javaClass.simpleName.startsWith("VivoEffect")) continue
                // The part of the track's top corners the fill reaches into.
                val top = (radius - (bar.height - fill.bottom) - fill.top).coerceIn(0f, radius)
                fills += fill to fill.background
                fill.background = GradientDrawable().apply {
                    setColor(if (dark(fill)) SLIDER_FILL_DARK else SLIDER_FILL_LIGHT)
                    cornerRadii = floatArrayOf(top, top, top, top, radius, radius, radius, radius)
                }
                materialAlpha(fill, 0f)
            }
        }
        HookDiagnostics.event("ShakeControlCenter", "SLIDER_FILL", "replaced ${fills.size}")
    }

    override fun afterReturn() {
        for ((fill, background) in fills) {
            materialAlpha(fill, 1f)
            fill.background = background
        }
        fills.clear()
    }

    private fun dark(view: View) =
        view.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    private fun materialAlpha(view: View, alpha: Float) {
        runCatching { View::class.java.getMethod("setMaterialAlpha", Float::class.javaPrimitiveType).invoke(view, alpha) }
            .onFailure { HookDiagnostics.event("ShakeControlCenter", "UNSUPPORTED_SIGNATURE", "View.setMaterialAlpha", it) }
    }

    private fun isSeekBar(view: View) = view is ViewGroup && view.javaClass.simpleName.endsWith("SeekBar")

    private fun find(group: ViewGroup, match: (View) -> Boolean): View? {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child.visibility != View.VISIBLE) continue
            if (match(child)) return child
            if (child is ViewGroup) find(child, match)?.let { return it }
        }
        return null
    }

    /** vivo's glass views (VivoEffectSimpleView, VivoEffectRelativeLayout) of the largest size: the tile's own glass. */
    private fun largestEffects(group: ViewGroup): List<View> {
        val found = ArrayList<View>()
        fun visit(g: ViewGroup) {
            for (i in 0 until g.childCount) {
                val child = g.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                if (child.javaClass.simpleName.startsWith("VivoEffect") && child.width > 0 && child.height > 0) found += child
                if (child is ViewGroup) visit(child)
            }
        }
        visit(group)
        val area = found.maxOfOrNull { it.width.toLong() * it.height } ?: return found
        return found.filter { it.width.toLong() * it.height == area }
    }

    /**
     * The seekbar's own radius, or the one vivo's effect helper gives a glass view. The helper
     * returns a kotlin Pair that the plugin's shrinker left with public fields and no getters.
     */
    private fun cornerRadius(glass: View): Float? {
        runCatching { return (glass.javaClass.getMethod("getRadius").invoke(glass) as Number).toFloat() }
        return runCatching {
            val helper = glass.javaClass.getField("mEffectHelper").get(glass)!!
            val pair = helper.javaClass.getMethod("getRadius").invoke(helper)!!
            val first = runCatching { pair.javaClass.getField("first").get(pair) }.getOrNull()
                ?: pair.javaClass.getMethod("getFirst").invoke(pair)
            (first as Number).toFloat()
        }.getOrNull()?.takeIf { it > 0f }
    }

    private fun fullyExpanded(root: View) =
        runCatching { root.javaClass.getMethod("isFullyExpanded").invoke(root) as Boolean }.getOrDefault(true)

    /** A tile is the vivo tile view a grid cell holds; the small tiles sit in a nested grid. */
    private fun collectTiles(group: ViewGroup, out: MutableList<View>) {
        val cell = group.javaClass.simpleName == "GridItemContainer"
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child.visibility != View.VISIBLE || child.alpha < 0.05f || child.width <= 0 || child.height <= 0) continue
            val name = child.javaClass.simpleName
            if (cell && name.startsWith("VivoSuperQS") && name.endsWith("Impl")) out += child
            else if (child is ViewGroup) collectTiles(child, out)
        }
    }

    /** The scrolling tile container in [root] coordinates; it fades its edges, so tiles stay inside it. */
    private fun tileArea(tile: View, root: ViewGroup): Rect? {
        var parent = tile.parent
        while (parent is ViewGroup && parent !== root) {
            if (parent.javaClass.simpleName == "FadingEdgeNestedScrollLayout") {
                val rect = Rect(0, 0, parent.width, parent.height)
                root.offsetDescendantRectToMyCoords(parent, rect)
                return rect
            }
            parent = parent.parent
        }
        return null
    }

    private companion object {
        /** Circle radius matching a G2 corner of radius 1 at the diagonal (measured: 58–60 px for tiles and a slider of r 61). */
        const val G2_ROUND = 0.95f
        /** Slider fill as it shows over the dark glass (measured 205–210 grey); light mode not measured. */
        const val SLIDER_FILL_DARK = 0xFFCFD0D0.toInt()
        const val SLIDER_FILL_LIGHT = 0xFFFFFFFF.toInt()
    }
}
