package zrx.zeroxware

import android.app.Activity
import android.content.Context
import android.database.ContentObserver
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.atanh
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sign
import kotlin.math.tanh

/**
 * Icons that shift a little as the phone tilts, like the home screen of iOS 26: the icon layer
 * floats over the wallpaper and slides against the tilt, then eases back as the new angle becomes
 * the resting one.
 *
 * What moves is the cell container of every workspace page and of the dock
 * (ShortcutAndWidgetContainer), by its translation: icons, labels, folders and widgets go
 * together, one RenderNode property per page and nothing is drawn again. vivo's launcher does not
 * move these containers itself (it translates the pages and the dock around them), and should it
 * ever do so the container is left alone until it is back at rest. The dock's glass plate and the
 * search pill above it join in on switches of their own.
 *
 * Launch and close animations need no help. vivo flies a copy of the icon's picture in
 * SurfaceFlinger and keeps reading the grid icon's place through the view matrices while it does
 * (its own close springs the page and the dock under the copy), so the copy lands on the icon
 * wherever the shift has taken it; checked with the icons swinging 24 px each way. A launch pauses
 * the launcher within a few frames, and while it is paused or has no focus nothing moves;
 * afterwards the tilt it is held at becomes the starting point, so nothing jumps.
 */
internal object IconParallax : SensorEventListener {
    private const val TAG = "IconParallax"
    const val SETTING = "zeroxware_icon_parallax"
    /** Percent of the default travel. */
    const val SETTING_STRENGTH = "zeroxware_icon_parallax_strength"
    /** 1 = the dock's glass plate shifts with its icons. */
    const val SETTING_DOCK = "zeroxware_icon_parallax_dock"
    /** Percent of the icons' shift the dock's plate takes: under 100 it lags behind them, over 100 it leads. */
    const val SETTING_DOCK_STRENGTH = "zeroxware_icon_parallax_dock_strength"
    /** 1 = the search pill above the dock shifts too. */
    const val SETTING_SEARCH = "zeroxware_icon_parallax_search"

    private val installed = AtomicBoolean(false)
    private val handler = Handler(Looper.getMainLooper())
    private var home: WeakReference<Activity>? = null
    private var resumed = false
    private var watching = false
    private var enabled = false
    private var dockBar = false
    private var searchPill = false
    /** The plate's share of the icons' shift. */
    private var dockShare = 1f
    /** Farthest shift, px. */
    private var reach = 0f
    private var sensors: SensorManager? = null
    private var gravity: Sensor? = null
    private var listening = false

    /** World-up across the screen (gravity / g, x right, y to the top edge), smoothed. */
    private val tilt = FloatArray(2)
    /** The tilt that counts as rest; follows [tilt] slowly. */
    private val rest = FloatArray(2)
    private var haveTilt = false
    private var lastEvent = 0L
    private var wasHeld = true

    private var targetX = 0f
    private var targetY = 0f
    private var x = 0f
    private var y = 0f
    private var scheduled = false
    private var lastFrame = 0L

    private enum class Kind { CELLS, DOCK, SEARCH }

    /** A view that shifts and the translation this object gave it last. */
    private class Layer(val kind: Kind, var x: Float = 0f, var y: Float = 0f)

    private val layers = WeakHashMap<View, Layer>()
    private var layersAt = 0L

    fun install(loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        val lifecycle = ShakeToFall.lifecycle(loader)
        HookBridge.hookAllMethods(lifecycle, "onResume", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                ShakeToFall.launcher(param)?.let(::resumed)
            }
        })
        HookBridge.hookAllMethods(lifecycle, "onPause", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                if (ShakeToFall.launcher(param) != null) paused()
            }
        })
    }

    private fun held(): Boolean = !resumed || ShakeToFall.homeBusy() || home?.get()?.hasWindowFocus() != true

    private fun resumed(activity: Activity) {
        if (home?.get() !== activity) {
            home = WeakReference(activity)
            layersAt = 0L
        }
        resumed = true
        if (!watching) watch(activity.applicationContext ?: activity)
        read(activity)
    }

    private fun paused() {
        resumed = false
        listen(false)
    }

    private fun watch(context: Context) {
        watching = true
        sensors = context.getSystemService(SensorManager::class.java)
        gravity = sensors?.getDefaultSensor(Sensor.TYPE_GRAVITY)
        if (gravity == null) HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "no gravity sensor")
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) = read(context)
        }
        listOf(SETTING, SETTING_STRENGTH, SETTING_DOCK, SETTING_DOCK_STRENGTH, SETTING_SEARCH).forEach {
            context.contentResolver.registerContentObserver(Settings.Global.getUriFor(it), false, observer)
        }
    }

    private fun read(context: Context) {
        val resolver = context.contentResolver
        fun on(key: String) = Settings.Global.getInt(resolver, key, 0) == 1
        enabled = gravity != null && on(SETTING)
        val strength = Settings.Global.getInt(resolver, SETTING_STRENGTH, 100).coerceIn(MIN_STRENGTH, MAX_STRENGTH) / 100f
        reach = REACH_DP * context.resources.displayMetrics.density * strength
        dockShare = Settings.Global.getInt(resolver, SETTING_DOCK_STRENGTH, 100).coerceIn(0, MAX_STRENGTH) / 100f
        val dock = on(SETTING_DOCK)
        val search = on(SETTING_SEARCH)
        if (dockBar && !dock) drop(Kind.DOCK)
        if (searchPill && !search) drop(Kind.SEARCH)
        if (dock != dockBar || search != searchPill) layersAt = 0L
        dockBar = dock
        searchPill = search
        listen(resumed && enabled)
        if (!enabled && (x != 0f || y != 0f)) {
            // Switched off: the icons ease back to their places.
            targetX = 0f
            targetY = 0f
        }
        schedule()
    }

    private fun listen(on: Boolean) {
        if (on == listening) return
        listening = on
        if (on) {
            lastEvent = 0L
            haveTilt = false
            wasHeld = true
            sensors?.registerListener(this, gravity, SensorManager.SENSOR_DELAY_GAME, handler)
            HookDiagnostics.event(TAG, "APPLIED", "gravity listener on")
        } else {
            sensors?.unregisterListener(this)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        val ux = event.values[0] / SensorManager.GRAVITY_EARTH
        val uy = event.values[1] / SensorManager.GRAVITY_EARTH
        val dt = if (lastEvent == 0L) 0f else ((event.timestamp - lastEvent) / 1e9f).coerceIn(0f, 0.1f)
        lastEvent = event.timestamp
        if (!haveTilt) {
            haveTilt = true
            tilt[0] = ux
            tilt[1] = uy
        } else {
            val k = blend(dt, TILT_S)
            tilt[0] += (ux - tilt[0]) * k
            tilt[1] += (uy - tilt[1]) * k
        }
        if (held()) {
            wasHeld = true
            return
        }
        if (wasHeld) {
            wasHeld = false
            rebase()
        } else {
            val k = blend(dt, REST_S)
            rest[0] += (tilt[0] - rest[0]) * k
            rest[1] += (tilt[1] - rest[1]) * k
        }
        // The layer floats over the wallpaper: seen from the right it slides left, seen from the
        // top edge it slides down (the screen's y axis points down, the sensor's up).
        targetX = -reach * tanh(calm(tilt[0] - rest[0]) / RANGE)
        targetY = reach * tanh(calm(tilt[1] - rest[1]) / RANGE)
        schedule()
    }

    /** The tilt the icons are held at becomes where they already are, so letting go moves nothing. */
    private fun rebase() {
        if (reach <= 0f) {
            rest[0] = tilt[0]
            rest[1] = tilt[1]
            return
        }
        fun lean(offset: Float): Float {
            val part = (offset / reach).coerceIn(-MAX_LEAN, MAX_LEAN)
            return if (part == 0f) 0f else RANGE * atanh(part) + sign(part) * STILL
        }
        rest[0] = tilt[0] + lean(x)
        rest[1] = tilt[1] - lean(y)
    }

    /** A hand's tremor is not a tilt: leans under [STILL] count as none. */
    private fun calm(lean: Float): Float = sign(lean) * max(0f, abs(lean) - STILL)

    private fun blend(dt: Float, seconds: Float): Float = 1f - exp(-dt / seconds)

    private val frame = Choreographer.FrameCallback { now ->
        scheduled = false
        val dt = if (lastFrame == 0L) 1f / 60f else ((now - lastFrame) / 1e9f).coerceIn(0.001f, 0.05f)
        lastFrame = now
        var more = false
        if (!held()) {
            val k = blend(dt, FOLLOW_S)
            var nx = x + (targetX - x) * k
            var ny = y + (targetY - y) * k
            val done = abs(targetX - nx) < SETTLED_PX && abs(targetY - ny) < SETTLED_PX
            if (done) {
                nx = targetX
                ny = targetY
            }
            x = nx
            y = ny
            move()
            more = !done
        } else if (!enabled && resumed && (x != 0f || y != 0f)) {
            // Switched off there is no sensor to wake the loop: the way back to zero waits here.
            handler.postDelayed(::schedule, HELD_POLL_MS)
        }
        if (more) schedule() else lastFrame = 0L
    }

    private fun schedule() {
        if (scheduled) return
        scheduled = true
        Choreographer.getInstance().postFrameCallback(frame)
    }

    private fun move() {
        val now = SystemClock.uptimeMillis()
        if (now - layersAt > LAYERS_MS) collect(now)
        for ((view, layer) in layers) {
            if (view.translationX != layer.x || view.translationY != layer.y) {
                // The launcher moved the view itself: hands off until it is back at rest.
                if (view.translationX != 0f || view.translationY != 0f) continue
                layer.x = 0f
                layer.y = 0f
            }
            val share = if (layer.kind == Kind.DOCK) dockShare else 1f
            val tx = x * share
            val ty = y * share
            if (layer.x == tx && layer.y == ty) continue
            view.translationX = tx
            view.translationY = ty
            layer.x = tx
            layer.y = ty
        }
    }

    /**
     * The cell containers of the workspace pages and of the dock (pages come and go), and with
     * their switches on the dock's glass plate and the search pill: its background and its label
     * are siblings, and vivo translates the indicator around them, not them.
     */
    private fun collect(now: Long) {
        layersAt = now
        val activity = home?.get() ?: return
        fun view(name: String): View? = activity.findViewById(activity.resources.getIdentifier(name, "id", ShakeToFall.LAUNCHER))
        val before = layers.size
        fun cells(layout: View) {
            val group = layout as? ViewGroup ?: return
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i)
                if (child is ViewGroup && child.javaClass.name.endsWith("ShortcutAndWidgetContainer")) {
                    layers.getOrPut(child) { Layer(Kind.CELLS) }
                    return
                }
            }
        }
        (view("workspace") as? ViewGroup)?.let { pages -> for (i in 0 until pages.childCount) cells(pages.getChildAt(i)) }
        (view("hotseat") as? ViewGroup)?.let { dock ->
            for (i in 0 until dock.childCount) dock.getChildAt(i).takeIf { "CellLayout" in it.javaClass.name }?.let(::cells)
        }
        if (dockBar) view("hotseat_background")?.let { layers.getOrPut(it) { Layer(Kind.DOCK) } }
        if (searchPill) listOf("slider_indicator_bg", "indicator_search_layout").forEach { name ->
            view(name)?.let { layers.getOrPut(it) { Layer(Kind.SEARCH) } }
        }
        if (layers.size != before) HookDiagnostics.event(TAG, "LAYERS", layers.values.groupingBy { it.kind }.eachCount().toSortedMap().toString())
    }

    /** A switched-off extra goes back to its place and is not moved again. */
    private fun drop(kind: Kind) {
        val gone = layers.filterValues { it.kind == kind }
        for ((view, layer) in gone) {
            if (view.translationX == layer.x && view.translationY == layer.y) {
                view.translationX = 0f
                view.translationY = 0f
            }
            layers.remove(view)
        }
    }

    /** Farthest shift at 100 %, dp. */
    private const val REACH_DP = 5f
    private const val MIN_STRENGTH = 25
    private const val MAX_STRENGTH = 300
    /** Lean (share of g across the screen, 0.2 is about 12°) at which the shift is at 3/4 of its reach. */
    private const val RANGE = 0.2f
    /** About half a degree. */
    private const val STILL = 0.01f
    private const val MAX_LEAN = 0.98f
    private const val TILT_S = 0.07f
    private const val FOLLOW_S = 0.07f
    /** How fast a new angle becomes the resting one. */
    private const val REST_S = 3f
    private const val SETTLED_PX = 0.05f
    private const val HELD_POLL_MS = 120L
    private const val LAYERS_MS = 1_000L
}
