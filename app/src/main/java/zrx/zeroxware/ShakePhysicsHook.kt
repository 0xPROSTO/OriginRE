package zrx.zeroxware

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.ViewOutlineProvider
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Choreographer
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import zrx.zeroxware.HookBridge as XposedBridge
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * "Shake to fall": shaking the phone on the home screen turns every icon, folder, widget and
 * dock icon into a rigid body that falls with the real gravity vector. Shake again (or double tap
 * empty space, press Home, leave the launcher) and everything flies back into place. The control
 * center's tiles can do the same ([installControlCenter]).
 */
class ShakePhysicsHook {

    fun install(classLoader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        // Hook the APK's concrete lifecycle owner on OriginOS 7: an inlined call
        // to Activity.onResume would otherwise bypass a framework-only hook.
        val lifecycle = if (android.os.Build.VERSION.SDK_INT >= 37)
            HookDiagnostics.findClass("com.bbk.launcher2.LauncherMain", false, classLoader) else Activity::class.java
        XposedBridge.hookAllMethods(lifecycle, "onResume", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val activity = param.thisObject as? Activity ?: return
                if (!isLauncher(activity)) return
                controllerFor(activity).onResume()
            }
        })
        XposedBridge.hookAllMethods(lifecycle, "onPause", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val activity = param.thisObject as? Activity ?: return
                if (!isLauncher(activity)) return
                controller?.takeIf { it.activity.get() === activity }?.onPause()
            }
        })
        // Home press while already on the launcher arrives as a new intent, not a pause.
        XposedBridge.hookAllMethods(Activity::class.java, "performNewIntent", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val activity = param.thisObject as? Activity ?: return
                if (!isLauncher(activity)) return
                controller?.takeIf { it.activity.get() === activity }?.restore(animated = true)
            }
        })
        XposedBridge.log("OriginShake: launcher hooks installed")
    }

    /**
     * The same drop in vivo's control center, on its own switch: while the panel is open its
     * tiles fall inside the tile area. Closing the panel puts them back. The panel comes from the
     * vivo plugin, which SystemUI loads with a class loader of its own, so the hooks wait for it.
     */
    fun installControlCenter() {
        if (!controlCenterInstalled.compareAndSet(false, true)) return
        VivoPlugin.onLoaded { loader ->
            val window = VivoPlugin.find(loader, CONTROL_CENTER_WINDOW) ?: return@onLoaded
            if (controlCenterWindows.add(window)) hookControlCenter(window)
        }
    }

    private fun hookControlCenter(windowClass: Class<*>) {
        XposedBridge.hookAllConstructors(windowClass, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val window = param.thisObject as? FrameLayout ?: return
                controlCenter?.release()
                controlCenter = ControlCenterController(window)
            }
        })
        // While tiles lie dropped the panel's own swipes (up to close, sideways to notifications)
        // would steal every drag: its dispatchTouchEvent runs those gestures, so the events go
        // straight to the drop instead. The system home gesture from the edge never reaches the
        // window and still closes it; a shake or a double tap puts the tiles back first.
        XposedBridge.hookAllMethods(windowClass, "dispatchTouchEvent", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val window = param.thisObject as? View ?: return
                val drop = controlCenter?.takeIf { it.window.get() === window }?.dropped() ?: return
                val event = param.args[0] as? MotionEvent ?: return
                val at = IntArray(2).also(drop::getLocationOnScreen)
                val copy = MotionEvent.obtain(event)
                copy.setLocation(event.rawX - at[0], event.rawY - at[1])
                drop.dispatchTouchEvent(copy)
                copy.recycle()
                param.result = true
            }
        })
        val monitor = HookDiagnostics.findClass("$PLUGIN_PACKAGE.VivoSystemUIUpdateMonitorDelegator", false, windowClass.classLoader)
        XposedBridge.hookAllMethods(monitor, "onQSCenterStateChanged", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val shown = param.args.getOrNull(0) as? Boolean ?: return
                val center = controlCenter ?: return
                val window = center.window.get() ?: return
                if (shown && isControlCenterEnabled(window.context)) {
                    center.startSensors(window.context)
                } else {
                    center.stopSensors()
                    center.restore(animated = false)
                }
            }
        })
        HookDiagnostics.event("ShakeControlCenter", "REGISTERED", "QSCenterWindowView and onQSCenterStateChanged")
    }

    private fun isLauncher(activity: Activity) =
        activity.packageName == LAUNCHER_PACKAGE && activity.javaClass.name == "com.bbk.launcher2.Launcher"

    private fun controllerFor(activity: Activity): LauncherController {
        controller?.let { if (it.activity.get() === activity) return it; it.release() }
        return LauncherController(activity).also { controller = it }
    }

    // ------------------------------------------------------------------ controllers

    /** What drops: [views] become bodies in an overlay added to [root] over [frame], whose edges are the walls. */
    private class Scene(val root: FrameLayout, val views: List<View>, val frame: Rect, val raised: View? = null, val lowered: List<View> = emptyList())

    /** Shake detection and the drop / fly-home cycle; a subclass says what drops and where. */
    private abstract class Controller(context: Context, private val feature: String) : SensorEventListener {
        private val sensorManager = context.getSystemService(SensorManager::class.java)
        private val accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        private var listening = false
        private var testObserverRegistered = false
        private var overlay: PhysicsOverlay? = null
        private var returning: PhysicsOverlay? = null

        // Screen-space apparent acceleration in m/s^2 (x right, y down).
        val accel = FloatArray(2).also { it[1] = SensorManager.GRAVITY_EARTH }
        private var peakCount = 0
        private var firstPeakAt = 0L
        private var lastPeakAt = 0L
        private var lastToggleAt = 0L

        /** The scene to drop right now, or null when nothing may drop (no focus, hidden). */
        protected abstract fun scene(): Scene?

        /** The body of [view] as one rounded rect in view coordinates, when the launcher outline does not fit it. */
        open fun glass(view: View): Pair<RectF, Float>? = null

        /** Views that only draw right upright fall without turning. */
        open fun upright(view: View): Boolean = false

        /** Called before [views] start to fall and after they are back home. */
        open fun prepare(views: List<View>) = Unit
        open fun finish() = Unit

        /** The overlay while things lie dropped, or null. */
        fun dropped(): View? = overlay

        private var fast = false

        /**
         * Waiting for a shake needs few samples; a running drop follows the real gravity vector,
         * so it reads the sensor at game rate only while bodies are out.
         */
        fun sensorRate(fast: Boolean) {
            if (this.fast == fast || !listening || accelerometer == null) { this.fast = fast; return }
            this.fast = fast
            sensorManager?.unregisterListener(this)
            listening = sensorManager?.registerListener(this, accelerometer, if (fast) SensorManager.SENSOR_DELAY_GAME else SensorManager.SENSOR_DELAY_UI) == true
        }

        fun startSensors(context: Context) {
            readDebugGravity(context)
            if (!testObserverRegistered) {
                testObserverRegistered = true
                // Debug trigger: `settings put global zeroxware_shake_physics_test <n>` toggles the drop.
                context.contentResolver.registerContentObserver(
                    Settings.Global.getUriFor(SETTING_TEST), false,
                    object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
                        override fun onChange(selfChange: Boolean) {
                            readDebugGravity(context)
                            HookDiagnostics.event(feature, "TEST_TRIGGER", "listening=$listening gravity=${debugGravity?.joinToString()}")
                            if (listening) toggle()
                        }
                    }
                )
            }
            if (!listening && accelerometer != null) {
                listening = sensorManager.registerListener(this, accelerometer, if (fast) SensorManager.SENSOR_DELAY_GAME else SensorManager.SENSOR_DELAY_UI)
            }
            HookDiagnostics.event(feature, "SENSOR_REGISTERED", "listening=$listening accelerometer=${accelerometer != null}")
        }

        fun stopSensors() {
            if (listening) sensorManager?.unregisterListener(this)
            listening = false
        }

        fun release() {
            stopSensors()
            restore(animated = false)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

        override fun onSensorChanged(event: SensorEvent) {
            val fx = event.values[0]
            val fy = event.values[1]
            val fz = event.values[2]
            // Bodies feel -f in the device frame; device y points up, screen y points down.
            accel[0] = accel[0] * 0.35f + (-fx) * 0.65f
            accel[1] = accel[1] * 0.35f + fy * 0.65f
            debugGravity?.let { accel[0] = it[0]; accel[1] = it[1] }
            detectShake(sqrt(fx * fx + fy * fy + fz * fz) / SensorManager.GRAVITY_EARTH)
        }

        /**
         * Debug only: `settings put global zeroxware_shake_physics_gravity "x,y"` (m/s^2, screen
         * axes) replaces the accelerometer, so a phone lying on the desk can be tested.
         */
        private var debugGravity: FloatArray? = null

        private fun readDebugGravity(context: Context) {
            debugGravity = Settings.Global.getString(context.contentResolver, SETTING_TEST_GRAVITY)
                ?.split(',')?.mapNotNull { it.trim().toFloatOrNull() }?.takeIf { it.size == 2 }?.toFloatArray()
            debugGravity?.let { accel[0] = it[0]; accel[1] = it[1] }
        }

        private fun detectShake(gForce: Float) {
            val now = SystemClock.uptimeMillis()
            if (gForce < SHAKE_THRESHOLD_G) return
            if (now - lastPeakAt < 90L) return
            if (now - firstPeakAt > SHAKE_WINDOW_MS) {
                firstPeakAt = now
                peakCount = 0
            }
            lastPeakAt = now
            peakCount++
            if (peakCount >= SHAKE_PEAKS && now - lastToggleAt > SHAKE_COOLDOWN_MS) {
                peakCount = 0
                lastToggleAt = now
                toggle()
            }
        }

        private fun toggle() {
            runCatching {
                if (overlay != null) restore(animated = true) else drop()
            }.onFailure {
                HookDiagnostics.event(feature, "CALLBACK_ERROR", "physics toggle", it)
                runCatching { restore(animated = false) }
            }
        }

        private fun drop() {
            if (returning != null) return
            val scene = scene() ?: return
            if (scene.views.isEmpty()) { HookDiagnostics.event(feature, "NOT_APPLIED", "nothing visible to drop"); return }
            val root = scene.root
            val frame = scene.frame
            val o = PhysicsOverlay(root.context, this)
            root.addView(o, FrameLayout.LayoutParams(frame.width(), frame.height()).apply {
                leftMargin = frame.left
                topMargin = frame.top
            })
            val origin = IntArray(2).also { root.getLocationOnScreen(it) }
            origin[0] += frame.left
            origin[1] += frame.top
            o.unclip(scene.views, root, scene.raised, scene.lowered)
            sensorRate(fast = true)
            prepare(scene.views)
            scene.views.forEach { o.addBody(it, origin) }
            o.start()
            overlay = o
            HookDiagnostics.applied(feature, "physics overlay started items=${scene.views.size}")
            o.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }

        fun restore(animated: Boolean) {
            val o = overlay
            if (o == null) {
                // A fly-home already in progress must still finish instantly when asked to.
                if (!animated) returning?.let { it.detach(); returning = null }
                return
            }
            overlay = null
            sensorRate(fast = false)
            HookDiagnostics.applied(feature, "restoration requested")
            if (animated) {
                returning = o
                o.flyHome {
                    o.detach()
                    if (returning === o) returning = null
                }
            } else {
                o.detach()
            }
        }
    }

    private class LauncherController(host: Activity) : Controller(host, "ShakePhysicsHook") {
        val activity = WeakReference(host)

        fun onResume() {
            val act = activity.get() ?: return
            if (!isEnabled(act)) {
                stopSensors()
                restore(animated = false)
                return
            }
            startSensors(act)
        }

        fun onPause() {
            stopSensors()
            // Swipe-up / recents gestures pause the launcher while it is still on screen,
            // so fly home with the same animation instead of snapping.
            restore(animated = true)
        }

        override fun scene(): Scene? {
            val act = activity.get() ?: return null
            if (!act.hasWindowFocus()) return null
            val content = act.findViewById<FrameLayout>(android.R.id.content) ?: return null
            val workspace = act.findViewById<View>(act.resources.getIdentifier("workspace", "id", LAUNCHER_PACKAGE))
            // The page indicator / search pill is laid out after the dock in the drag layer, so
            // falling dock icons would pass behind it: it steps back while the drop lasts.
            val indicator = act.findViewById<View>(act.resources.getIdentifier("workspace_indicator", "id", LAUNCHER_PACKAGE))
            return Scene(content, collectViews(act), Rect(0, 0, content.width, content.height), workspace, listOfNotNull(indicator))
        }

        /** Icons, folders and widgets of the visible workspace page plus the dock icons. */
        private fun collectViews(act: Activity): List<View> {
            val res = act.resources
            fun id(name: String) = res.getIdentifier(name, "id", LAUNCHER_PACKAGE)
            val result = ArrayList<View>()
            val screenWidth = res.displayMetrics.widthPixels
            val loc = IntArray(2)

            act.findViewById<ViewGroup>(id("workspace"))?.let { workspace ->
                for (i in 0 until workspace.childCount) {
                    val page = workspace.getChildAt(i) as? ViewGroup ?: continue
                    if (page.visibility != View.VISIBLE) continue
                    page.getLocationOnScreen(loc)
                    val center = loc[0] + page.width / 2
                    if (center !in 0..screenWidth) continue
                    itemContainer(page)?.let { addItems(it, result) }
                }
            }
            act.findViewById<ViewGroup>(id("hotseat"))?.let { hotseat ->
                for (i in 0 until hotseat.childCount) {
                    val child = hotseat.getChildAt(i) as? ViewGroup ?: continue
                    if (!child.javaClass.name.contains("CellLayout")) continue
                    itemContainer(child)?.let { addItems(it, result) }
                }
            }
            return result
        }

        private fun itemContainer(cellLayout: ViewGroup): ViewGroup? {
            for (i in 0 until cellLayout.childCount) {
                val child = cellLayout.getChildAt(i)
                if (child is ViewGroup && child.javaClass.name.endsWith("ShortcutAndWidgetContainer")) return child
            }
            return null
        }

        private fun addItems(container: ViewGroup, out: MutableList<View>) {
            for (i in 0 until container.childCount) {
                val v = container.getChildAt(i)
                if (v.visibility != View.VISIBLE || v.alpha < 0.05f || v.width <= 0 || v.height <= 0) continue
                out += v
            }
        }
    }

    /** Tiles of vivo's control center; the tile area below the header holds the pile. */
    private class ControlCenterController(host: FrameLayout) : Controller(host.context, "ShakeControlCenter") {
        val window = WeakReference(host)

        override fun scene(): Scene? {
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
            return Scene(root, visible, Rect(0, 0, root.width, root.height))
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
        override fun prepare(views: List<View>) {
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

        override fun finish() {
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
    }

    // ------------------------------------------------------------------ physics

    /** Rounded rectangle in body space: a core box with half extents (hx, hy) grown by [r]. */
    private class Shape(val cx: Float, val cy: Float, val hx: Float, val hy: Float, val r: Float)

    /** World-space core box of a [Shape]: vertices v0..v3 and the outward normal of edge vi -> vi+1. */
    private class WorldBox {
        val v = FloatArray(8)
        val n = FloatArray(8)
        var r = 0f
    }

    /**
     * A rigid body made of the item's visible parts (icon tile, label pill, folder, widget card).
     * (x, y) is the center of mass; the real view follows through translation and rotation.
     */
    private class Body(
        val view: View,
        val id: Int,
        val shapes: Array<Shape>,
        val homeX: Float,
        val homeY: Float,
        /** Visual center of the view relative to the center of mass, in body space. */
        private val viewDx: Float,
        private val viewDy: Float
    ) {
        // Original transform, restored when the pile flies home.
        val tx0 = view.translationX
        val ty0 = view.translationY
        val rot0 = view.rotation
        // Offset from the pivot to the visual center (scaled), used to rotate around the center.
        private val dx = (view.width / 2f - view.pivotX) * view.scaleX
        private val dy = (view.height / 2f - view.pivotY) * view.scaleY
        val world = Array(shapes.size) { WorldBox() }

        var x = homeX
        var y = homeY
        var vx = 0f
        var vy = 0f
        var angle = 0f
        var omega = 0f
        var invMass = 0f
        var invInertia = 0f
        var bound = 0f              // bounding radius for the broad phase

        /** Moves the real view so the body sits at (x, y) rotated by angle. */
        fun apply() {
            val c = cos(angle)
            val s = sin(angle)
            val cx = x + viewDx * c - viewDy * s
            val cy = y + viewDx * s + viewDy * c
            val rdx = dx * c - dy * s
            val rdy = dx * s + dy * c
            view.translationX = tx0 + (cx - homeX - viewDx) + dx - rdx
            view.translationY = ty0 + (cy - homeY - viewDy) + dy - rdy
            view.rotation = rot0 + angle * 180f / PI.toFloat()
        }

        fun reset() {
            view.translationX = tx0
            view.translationY = ty0
            view.rotation = rot0
        }

        fun setup(density: Float) {
            var area = 0f
            var second = 0f
            var reach = 0f
            for (sh in shapes) {
                val w = 2f * (sh.hx + sh.r)
                val h = 2f * (sh.hy + sh.r)
                val a = w * h
                area += a
                second += a * ((w * w + h * h) / 12f + sh.cx * sh.cx + sh.cy * sh.cy)
                reach = max(reach, hypot(abs(sh.cx) + sh.hx + sh.r, abs(sh.cy) + sh.hy + sh.r))
            }
            // Mass grows with the square root of the area: a 4x2 widget is ~4 icons heavy, not ~17.
            // Large mass ratios are what sequential impulses cannot hold up, so a widget lying on
            // icons used to crush them into each other.
            val mass = sqrt(area / (density * density * 1000f))
            invMass = 1f / mass
            invInertia = 1f / (mass * second / area)
            bound = reach
        }

        fun updateWorld() {
            val c = cos(angle)
            val s = sin(angle)
            for (i in shapes.indices) {
                val sh = shapes[i]
                val box = world[i]
                val px = x + sh.cx * c - sh.cy * s
                val py = y + sh.cx * s + sh.cy * c
                val ux = c * sh.hx; val uy = s * sh.hx
                val wx = -s * sh.hy; val wy = c * sh.hy
                val v = box.v
                v[0] = px - ux - wx; v[1] = py - uy - wy
                v[2] = px + ux - wx; v[3] = py + uy - wy
                v[4] = px + ux + wx; v[5] = py + uy + wy
                v[6] = px - ux + wx; v[7] = py - uy + wy
                val n = box.n
                n[0] = s; n[1] = -c
                n[2] = c; n[3] = s
                n[4] = -s; n[5] = c
                n[6] = -c; n[7] = -s
                box.r = sh.r
            }
        }

        fun contains(px: Float, py: Float): Boolean {
            val dx = px - x
            val dy = py - y
            val c = cos(-angle)
            val s = sin(-angle)
            val lx = dx * c - dy * s
            val ly = dx * s + dy * c
            return shapes.any { abs(lx - it.cx) <= it.hx + it.r && abs(ly - it.cy) <= it.hy + it.r }
        }
    }

    /** One contact point; n points from a to b, a == null is a static wall. */
    private class Contact {
        var a: Body? = null
        lateinit var b: Body
        var px = 0f; var py = 0f
        var nx = 0f; var ny = 0f
        var pen = 0f
        var rax = 0f; var ray = 0f; var rbx = 0f; var rby = 0f
        var tx = 0f; var ty = 0f
        var massN = 0f; var massT = 0f
        /** Normal velocity the solver aims for: bounce when touching, gap / dt when speculative. */
        var target = 0f
        var jn = 0f; var jt = 0f
        /** Identifies the same touching feature across steps for warm starting. */
        var key = 0L
    }

    /** Last step's accumulated impulses by contact key (open addressing, no boxing per step). */
    private class ImpulseCache {
        private var keys = LongArray(256)
        private var normal = FloatArray(256)
        private var tangent = FloatArray(256)
        private var used = BooleanArray(256)
        private var size = 0

        fun clear() {
            if (size == 0) return
            used.fill(false)
            size = 0
        }

        private fun slot(key: Long): Int {
            val mask = keys.size - 1
            var i = ((key * -0x61c8864680b583ebL) ushr 40).toInt() and mask
            while (used[i] && keys[i] != key) i = (i + 1) and mask
            return i
        }

        fun put(key: Long, jn: Float, jt: Float) {
            if ((size + 1) * 2 > keys.size) grow()
            val i = slot(key)
            if (!used[i]) { used[i] = true; keys[i] = key; size++ }
            normal[i] = jn
            tangent[i] = jt
        }

        /** Index of [key] or -1; read the values with [normal] / [tangent]. */
        fun find(key: Long): Int {
            if (size == 0) return -1
            val i = slot(key)
            return if (used[i]) i else -1
        }

        fun normal(i: Int) = normal[i]
        fun tangent(i: Int) = tangent[i]

        private fun grow() {
            val oldKeys = keys; val oldN = normal; val oldT = tangent; val oldUsed = used
            keys = LongArray(oldKeys.size * 2); normal = FloatArray(keys.size)
            tangent = FloatArray(keys.size); used = BooleanArray(keys.size)
            size = 0
            for (i in oldKeys.indices) if (oldUsed[i]) put(oldKeys[i], oldN[i], oldT[i])
        }
    }

    private class PhysicsOverlay(context: Context, private val controller: Controller) : View(context) {
        private val density = resources.displayMetrics.density
        private val bodies = ArrayList<Body>()
        private var running = false
        private var lastFrame = 0L
        private var flyingHome = false
        private var lastHaptic = 0L
        private val contacts = ArrayList<Contact>()
        private var contactCount = 0
        /**
         * Overlap a pair already had where it was laid out (labels, widget margins). Contacts of
         * that pair only count penetration beyond it and the allowance shrinks over time, so the
         * pair eases apart instead of jumping in the first frame or sinking further.
         */
        private val allowance = HashMap<Long, Float>()
        private var penOffset = 0f
        private var deepest = 0f
        private val clip = FloatArray(4)
        private var bestEdge = 0
        /** Nearest points on a and b found by [closest]. */
        private val near = FloatArray(4)
        private var nearGap = 0f
        private var nearCorner = false
        private var nearFeature = 0
        private val cache = ImpulseCache()
        private var stepDt = 0f
        private var cachedDt = 0f
        /**
         * Contacts are created this far before touching so fast bodies stop at the surface. Set
         * per pair from how far the two can close in one sub-step, so even a thrown icon meets
         * the contact before it overlaps.
         */
        private var speculative = 0f
        private var minSpeculative = 0f
        private var elapsed = 0f
        private var peakAt = 0f
        private var peakInfo = ""
        private var frameMax = 0f
        private val series = StringBuilder()
        /** Thinnest part of any body, the yardstick for sub-stepping. */
        private var minThickness = Float.MAX_VALUE
        private var peakOverlap = 0f

        private var grabbed: Body? = null
        private var grabX = 0f
        private var grabY = 0f
        private var grabLocalX = 0f
        private var grabLocalY = 0f

        private val frame = Choreographer.FrameCallback { now -> onFrame(now) }

        private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (bodies.none { it.contains(e.x, e.y) }) {
                    controller.restore(animated = true)
                    return true
                }
                return false
            }
        })

        private val clipState = ArrayList<Triple<ViewGroup, BooleanArray, Any?>>()
        private var raisedView: View? = null
        private var raisedZ = 0f
        private var raisedOutline: ViewOutlineProvider? = null
        private val loweredState = ArrayList<Pair<View, Float>>()

        /**
         * Lets the real views leave their cells: disables clipping on every ancestor and lifts the
         * workspace above the dock so falling icons are not hidden behind the dock blur.
         */
        fun unclip(views: List<View>, root: ViewGroup, workspace: View?, behind: List<View>) {
            behind.forEach { view ->
                loweredState += view to view.translationZ
                view.translationZ = view.translationZ - 4f
            }
            val seen = HashSet<ViewGroup>()
            for (v in views) {
                var p = v.parent
                while (p is ViewGroup) {
                    if (seen.add(p)) {
                        clipState += Triple(p, booleanArrayOf(p.clipChildren, p.clipToPadding, p.clipToOutline), null)
                        p.clipChildren = false
                        p.clipToPadding = false
                        p.clipToOutline = false
                    }
                    if (p === root) break
                    p = p.parent
                }
            }
            if (workspace != null) {
                raisedView = workspace
                raisedZ = workspace.translationZ
                raisedOutline = workspace.outlineProvider
                workspace.outlineProvider = null
                workspace.translationZ = raisedZ + 2f
            }
        }

        fun addBody(view: View, origin: IntArray) {
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            val sx = view.scaleX
            val sy = view.scaleY
            val w = view.width * sx
            val h = view.height * sy
            if (w < 2f || h < 2f) return
            // Visual center of the view in overlay space; parts are measured from it.
            val centerX = loc[0] - origin[0] + w / 2f
            val centerY = loc[1] - origin[1] + h / 2f
            val parts = (controller.glass(view)?.let { listOf(it) } ?: outline(view)).map { (rect, radius) ->
                RectF((rect.left - view.width / 2f) * sx, (rect.top - view.height / 2f) * sy,
                    (rect.right - view.width / 2f) * sx, (rect.bottom - view.height / 2f) * sy) to radius * min(sx, sy)
            }
            var area = 0f
            var mx = 0f
            var my = 0f
            parts.forEach { (r, _) -> val a = r.width() * r.height(); area += a; mx += r.centerX() * a; my += r.centerY() * a }
            mx /= area
            my /= area
            val shapes = parts.map { (r, radius) ->
                val rr = radius.coerceAtMost(min(r.width(), r.height()) / 2f - 0.5f).coerceAtLeast(0f)
                Shape(r.centerX() - mx, r.centerY() - my, max(r.width() / 2f - rr, 0.5f), max(r.height() / 2f - rr, 0.5f), rr)
            }.toTypedArray()
            val body = Body(view, bodies.size, shapes, centerX + mx, centerY + my, -mx, -my)
            body.setup(density)
            if (controller.upright(view)) {
                // No inertia to turn: contacts push it along without spinning it.
                body.invInertia = 0f
            } else {
                // A barely perceptible spin so the pile never looks scripted; no launch impulse,
                // items start exactly where they are drawn.
                body.omega = ((Math.random() - 0.5) * 0.6).toFloat()
            }
            body.updateWorld()
            bodies += body
        }

        /**
         * Visible parts of a launcher item in view coordinates with their corner radius:
         * the icon tile and the label for icons and folders, the card for widgets.
         */
        private fun outline(view: View): List<Pair<RectF, Float>> {
            val w = view.width.toFloat()
            val h = view.height.toFloat()
            val parts = ArrayList<Pair<RectF, Float>>(2)
            if (view is TextView) {
                val icon = view.compoundDrawables[1]
                val dw = (icon?.bounds?.width()?.takeIf { it > 0 } ?: icon?.intrinsicWidth ?: 0).toFloat()
                val dh = (icon?.bounds?.height()?.takeIf { it > 0 } ?: icon?.intrinsicHeight ?: 0).toFloat()
                if (dw > 0f && dh > 0f && dw <= w * 1.05f && dh <= h) {
                    val space = w - view.compoundPaddingLeft - view.compoundPaddingRight
                    val left = view.compoundPaddingLeft + (space - dw) / 2f
                    val top = view.paddingTop.toFloat()
                    val tile = RectF(left, top, left + dw, top + dh)
                    tile.intersect(0f, 0f, w, h)
                    parts += tile to min(tile.width(), tile.height()) * 0.24f
                    label(view, w, tile.bottom + view.compoundDrawablePadding, h, 0f)?.let { parts += it }
                    return parts
                }
            } else if (view is ViewGroup && view.javaClass.name.contains("FolderIcon")) {
                val tile = RectF()
                var labelPart: Pair<RectF, Float>? = null
                for (i in 0 until view.childCount) {
                    val child = view.getChildAt(i)
                    if (child.visibility != View.VISIBLE || child.width <= 0 || child.height <= 0) continue
                    if (child is TextView && !child.text.isNullOrBlank() && labelPart == null) {
                        labelPart = label(child, w, child.top + child.paddingTop.toFloat(), child.bottom.toFloat(), child.left.toFloat())
                    } else {
                        tile.union(child.left.toFloat(), child.top.toFloat(), child.right.toFloat(), child.bottom.toFloat())
                    }
                }
                if (tile.intersect(0f, 0f, w, h) && tile.width() > 2f && tile.height() > 2f) {
                    parts += tile to min(tile.width(), tile.height()) * 0.24f
                    labelPart?.takeIf { it.first.top >= tile.bottom - 2f }?.let { parts += it }
                    return parts
                }
            }
            // Widgets: the host view is padded past the visible card, so use its content.
            val card = RectF(0f, 0f, w, h)
            if (view is ViewGroup && view.childCount > 0) {
                val content = RectF()
                for (i in 0 until view.childCount) {
                    val child = view.getChildAt(i)
                    if (child.visibility == View.VISIBLE && child.width > 0 && child.height > 0) {
                        content.union(child.left.toFloat(), child.top.toFloat(), child.right.toFloat(), child.bottom.toFloat())
                    }
                }
                val padded = RectF(view.paddingLeft.toFloat(), view.paddingTop.toFloat(), w - view.paddingRight, h - view.paddingBottom)
                if (content.intersect(padded) && content.width() > w * 0.4f && content.height() > h * 0.4f) card.set(content)
            }
            parts += card to min(20f * density, min(card.width(), card.height()) / 4f)
            return parts
        }

        /** The label's text as a pill under the tile; null for hidden or empty labels. */
        private fun label(text: TextView, itemWidth: Float, top: Float, limit: Float, offsetX: Float): Pair<RectF, Float>? {
            val content = text.text?.toString()?.takeIf { it.isNotBlank() } ?: return null
            if (text.currentTextColor ushr 24 == 0) return null
            val lines = text.layout?.lineCount?.coerceIn(1, 2) ?: 1
            val height = min(text.lineHeight * lines.toFloat(), limit - top)
            if (height < 4f * density) return null
            val width = min(text.paint.measureText(content), (text.width - text.compoundPaddingLeft - text.compoundPaddingRight).toFloat())
                .coerceAtMost(itemWidth)
            val center = offsetX + text.width / 2f
            val rect = RectF(center - width / 2f, top, center + width / 2f, top + height)
            if (!rect.intersect(0f, 0f, itemWidth, limit)) return null
            return if (rect.width() > 4f * density) rect to height / 2f else null
        }

        fun start() {
            for (b in bodies) for (sh in b.shapes) minThickness = min(minThickness, 2f * (min(sh.hx, sh.hy) + sh.r))
            minThickness = minThickness.coerceAtLeast(8f * density)
            minSpeculative = 1.5f * density
            speculative = minSpeculative
            for (i in bodies.indices) for (j in i + 1 until bodies.size) {
                deepest = 0f
                if (collidePair(bodies[i], bodies[j], record = false) && deepest > 0f) {
                    allowance[pairKey(bodies[i], bodies[j])] = deepest + 0.5f * density
                }
            }
            running = true
            lastFrame = 0L
            Choreographer.getInstance().postFrameCallback(frame)
        }

        /** Deepest item-into-item overlap during the drop and in the pile as it is now. */
        private fun reportOverlap() {
            if (bodies.isEmpty() || width <= 0 || height <= 0) return
            var settled = 0f
            for (b in bodies) b.updateWorld()
            detectContacts()
            for (k in 0 until contactCount) if (contacts[k].a != null) settled = max(settled, contacts[k].pen)
            HookDiagnostics.event("ShakePhysicsHook", "OVERLAP",
                "peak=%.1fdp at=%.2fs settled=%.1fdp bodies=%d minT=%.0fdp peak[%s] series[%s]".format(peakOverlap / density, peakAt,
                    settled / density, bodies.size, minThickness / density, peakInfo, series))
        }

        fun detach() {
            if (!flyingHome) reportOverlap()
            running = false
            Choreographer.getInstance().removeFrameCallback(frame)
            bodies.forEach { it.reset() }
            bodies.clear()
            for ((group, flags, _) in clipState) {
                group.clipChildren = flags[0]
                group.clipToPadding = flags[1]
                group.clipToOutline = flags[2]
            }
            clipState.clear()
            raisedView?.let {
                it.translationZ = raisedZ
                it.outlineProvider = raisedOutline
            }
            raisedView = null
            loweredState.forEach { (view, z) -> view.translationZ = z }
            loweredState.clear()
            (parent as? ViewGroup)?.removeView(this)
            controller.finish()
        }

        fun flyHome(onEnd: () -> Unit) {
            if (flyingHome) return
            reportOverlap()
            flyingHome = true
            grabbed = null
            val startX = bodies.map { it.x }
            val startY = bodies.map { it.y }
            val startA = bodies.map { normalizeAngle(it.angle) }
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 520L
                interpolator = OvershootInterpolator(1.1f)
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    bodies.forEachIndexed { i, b ->
                        // Stagger: lower bodies start a touch later, like they are being pulled back.
                        b.x = startX[i] + (b.homeX - startX[i]) * t
                        b.y = startY[i] + (b.homeY - startY[i]) * t
                        b.angle = startA[i] * (1f - t)
                        b.apply()
                    }
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) = onEnd()
                })
                start()
            }
        }

        private fun normalizeAngle(a: Float): Float {
            var r = a % (2f * PI.toFloat())
            if (r > PI) r -= 2f * PI.toFloat()
            if (r < -PI) r += 2f * PI.toFloat()
            return r
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (flyingHome) return true
            gestures.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    grabbed = bodies.lastOrNull { it.contains(event.x, event.y) }
                    grabbed?.let { b ->
                        val dx = event.x - b.x
                        val dy = event.y - b.y
                        val c = cos(-b.angle)
                        val s = sin(-b.angle)
                        grabLocalX = dx * c - dy * s
                        grabLocalY = dx * s + dy * c
                        // Bring to front.
                        bodies.remove(b); bodies.add(b)
                    }
                    grabX = event.x
                    grabY = event.y
                }
                MotionEvent.ACTION_MOVE -> {
                    grabX = event.x
                    grabY = event.y
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> grabbed = null
            }
            return true
        }

        private fun onFrame(now: Long) {
            if (!running) return
            val dt = if (lastFrame == 0L) 1f / 120f else ((now - lastFrame) / 1e9f).coerceIn(0.002f, 0.033f)
            lastFrame = now
            // Until the overlay is laid out its walls sit at 0: every body would be shoved up
            // and to the left in the first frame.
            if (!flyingHome && width > 0 && height > 0) {
                // Fast bodies get more sub-steps so no part moves more than a fraction of the
                // thinnest part per step: thrown or falling icons cannot tunnel through others.
                var travel = 0f
                for (b in bodies) travel = max(travel, (hypot(b.vx, b.vy) + abs(b.omega) * b.bound) * dt)
                val sub = ceil(travel / (minThickness * 0.3f)).toInt().coerceIn(4, 16)
                frameMax = 0f
                repeat(sub) { step(dt / sub) }
                if (frameMax > 3f * density && series.length < 600) {
                    series.append("%.2f:%.0f/%d/v%.0f ".format(elapsed, frameMax / density, sub, bodies.maxOf { hypot(it.vx, it.vy) } / density))
                }
                bodies.forEach { it.apply() }
            }
            Choreographer.getInstance().postFrameCallback(frame)
        }

        private fun step(dt: Float) {
            val scale = PX_PER_METER * density
            val gx = controller.accel[0] * scale
            val gy = controller.accel[1] * scale
            val g = grabbed

            for (b in bodies) {
                if (b === g) {
                    // Spring the grabbed point toward the finger; keeps it physical when thrown.
                    val c = cos(b.angle)
                    val s = sin(b.angle)
                    val px = b.x + grabLocalX * c - grabLocalY * s
                    val py = b.y + grabLocalX * s + grabLocalY * c
                    val k = 28f
                    b.vx = (grabX - px) * k
                    b.vy = (grabY - py) * k
                    val speed = hypot(b.vx, b.vy)
                    val cap = MAX_GRAB_SPEED * density
                    if (speed > cap) { b.vx *= cap / speed; b.vy *= cap / speed }
                    b.omega *= 0.85f
                } else {
                    b.vx += gx * dt
                    b.vy += gy * dt
                }
                b.vx *= 0.9995f
                b.vy *= 0.9995f
                b.omega *= 0.997f
                b.updateWorld()
            }

            if (allowance.isNotEmpty()) {
                val shrink = ALLOWANCE_DECAY * density * dt
                val iter = allowance.entries.iterator()
                while (iter.hasNext()) {
                    val e = iter.next()
                    val left = e.value - shrink
                    if (left <= 0f) iter.remove() else e.setValue(left)
                }
            }

            stepDt = dt
            elapsed += dt
            detectContacts()

            // Warm start from last step's impulses: stacks hold their weight from the first
            // iteration instead of sagging every step. A resting load scales with the sub-step,
            // but never scale up: an impact impulse multiplied by a longer step (fewer sub-steps
            // once things slow down) throws the pile apart, which adds sub-steps again.
            val ratio = if (cachedDt > 0f) min(dt / cachedDt, 1f) else 0f
            for (k in 0 until contactCount) prepare(contacts[k])
            // Bounce targets above read every approach speed before any warm impulse lands.
            for (k in 0 until contactCount) warmStart(contacts[k], ratio)
            repeat(SOLVER_ITERATIONS) {
                for (k in 0 until contactCount) solve(contacts[k])
            }
            cache.clear()
            for (k in 0 until contactCount) {
                val c = contacts[k]
                if (c.jn > 0f) cache.put(c.key, c.jn, c.jt)
            }
            cachedDt = dt

            for (b in bodies) {
                b.x += b.vx * dt
                b.y += b.vy * dt
                b.angle += b.omega * dt
            }

            // Position pass on fresh contacts (non-linear Gauss-Seidel): whatever overlap the
            // velocity solve left is pushed out, capped per pass so nothing visibly jumps.
            repeat(POSITION_ITERATIONS) {
                for (b in bodies) b.updateWorld()
                detectContacts()
                val slop = 0.5f * density
                val maxStep = 4f * density
                for (k in 0 until contactCount) {
                    val c = contacts[k]
                    val a = c.a
                    // The finger wins: a held body is pushed far less than what it presses into.
                    val invA = a?.let { if (it === grabbed) it.invMass * 0.1f else it.invMass } ?: 0f
                    val invB = if (c.b === grabbed) c.b.invMass * 0.1f else c.b.invMass
                    val corr = ((c.pen - slop) * 0.5f).coerceIn(0f, maxStep) / (invA + invB)
                    if (a != null) { a.x -= c.nx * corr * invA; a.y -= c.ny * corr * invA }
                    c.b.x += c.nx * corr * invB
                    c.b.y += c.ny * corr * invB
                    if (a != null && it == POSITION_ITERATIONS - 1) {
                        frameMax = max(frameMax, c.pen)
                        if (c.pen > peakOverlap) { peakOverlap = c.pen; peakAt = elapsed; peakInfo = describe(c) }
                    }
                }
            }
        }

        private fun describe(c: Contact): String {
            val a = c.a ?: return "wall"
            val b = c.b
            fun part(body: Body, i: Int): String {
                val sh = body.shapes.getOrNull(i) ?: return "?"
                return "%s#%d %.0fx%.0f r%.0f".format(body.view.javaClass.simpleName, i,
                    2 * (sh.hx + sh.r) / density, 2 * (sh.hy + sh.r) / density, sh.r / density)
            }
            val ia = ((c.key ushr 12) and 0x7F).toInt()
            val ib = ((c.key ushr 6) and 0x3F).toInt()
            return "%s | %s n=(%.2f,%.2f) flip=%d va=%.0f vb=%.0f".format(part(a, ia), part(b, ib), c.nx, c.ny,
                ((c.key ushr 5) and 1L).toInt(), hypot(a.vx, a.vy) / density, hypot(b.vx, b.vy) / density)
        }

        /** Upper bound of how fast any point of [b] moves. */
        private fun pointSpeed(b: Body) = hypot(b.vx, b.vy) + abs(b.omega) * b.bound

        private fun margin(speed: Float) = (speed * stepDt + minSpeculative).coerceAtMost(minThickness)

        private fun detectContacts() {
            contactCount = 0
            for (i in bodies.indices) {
                val a = bodies[i]
                val speedA = pointSpeed(a)
                for (j in i + 1 until bodies.size) {
                    val b = bodies[j]
                    val dx = b.x - a.x
                    val dy = b.y - a.y
                    speculative = margin(speedA + pointSpeed(b))
                    val reach = a.bound + b.bound + speculative
                    if (dx * dx + dy * dy > reach * reach) continue
                    val key = if (allowance.isEmpty()) 0L else pairKey(a, b)
                    val allowed = if (allowance.isEmpty()) null else allowance[key]
                    penOffset = allowed ?: 0f
                    deepest = 0f
                    collidePair(a, b, record = true)
                    penOffset = 0f
                    // Tighten to what is actually left, so a pair that eased apart cannot sink back.
                    if (allowed != null && deepest < allowed) {
                        if (deepest <= 0f) allowance.remove(key) else allowance[key] = deepest
                    }
                }
                collideWalls(a)
            }
        }

        private fun pairKey(a: Body, b: Body) = (min(a.id, b.id).toLong() shl 32) or max(a.id, b.id).toLong()

        /** Narrow phase over all part pairs; returns whether anything touches. */
        private fun collidePair(a: Body, b: Body, record: Boolean): Boolean {
            var hit = false
            for (i in a.world.indices) for (j in b.world.indices) {
                if (collideBoxes(a, i, b, j, record)) hit = true
            }
            return hit
        }

        /** Deepest-gap face of p against q's vertices: (separation, edge index). */
        private fun maxSeparation(p: WorldBox, q: WorldBox): Float {
            var best = -Float.MAX_VALUE
            for (i in 0 until 4) {
                val nx = p.n[2 * i]
                val ny = p.n[2 * i + 1]
                val ox = p.v[2 * i]
                val oy = p.v[2 * i + 1]
                var sep = Float.MAX_VALUE
                for (j in 0 until 4) sep = min(sep, nx * (q.v[2 * j] - ox) + ny * (q.v[2 * j + 1] - oy))
                if (sep > best) { best = sep; bestEdge = i }
            }
            return best
        }

        /**
         * SAT between two rounded boxes with reference-face clipping (Box2D style): up to two
         * contact points, so flat faces rest flat instead of balancing on a single corner.
         * Points within [speculative] of touching are kept too: the solver lets the bodies close
         * that gap in one step but no further, so nothing passes through between two steps.
         * Where the cores are apart and their nearest features are two corners, the rounded
         * corners meet along the line between them (see [collideCorners]).
         * Returns whether the parts actually touch; [deepest] collects the raw penetration.
         */
        private fun collideBoxes(a: Body, ia: Int, b: Body, ib: Int, record: Boolean): Boolean {
            val wa = a.world[ia]
            val wb = b.world[ib]
            val radius = wa.r + wb.r
            val reach = radius + penOffset + if (record) speculative else 0f
            val sepA = maxSeparation(wa, wb)
            val edgeA = bestEdge
            if (sepA > reach) return false
            val sepB = maxSeparation(wb, wa)
            val edgeB = bestEdge
            if (sepB > reach) return false
            if (max(sepA, sepB) > 0f && closest(wa, wb) && nearCorner) {
                return collideCorners(a, ia, b, ib, radius, reach, record)
            }

            val flip = sepB > sepA + 0.1f * density
            val ref = if (flip) wb else wa
            val inc = if (flip) wa else wb
            val edge = if (flip) edgeB else edgeA
            val nx = ref.n[2 * edge]
            val ny = ref.n[2 * edge + 1]
            var incEdge = 0
            var minDot = Float.MAX_VALUE
            for (i in 0 until 4) {
                val d = inc.n[2 * i] * nx + inc.n[2 * i + 1] * ny
                if (d < minDot) { minDot = d; incEdge = i }
            }
            val e2 = (edge + 1) % 4
            val v1x = ref.v[2 * edge]; val v1y = ref.v[2 * edge + 1]
            val v2x = ref.v[2 * e2]; val v2y = ref.v[2 * e2 + 1]
            var tx = v2x - v1x
            var ty = v2y - v1y
            val tl = hypot(tx, ty)
            if (tl < 1e-4f) return false
            tx /= tl; ty /= tl
            val i2 = (incEdge + 1) % 4
            clip[0] = inc.v[2 * incEdge]; clip[1] = inc.v[2 * incEdge + 1]
            clip[2] = inc.v[2 * i2]; clip[3] = inc.v[2 * i2 + 1]
            // An incident edge beside the face: the parts meet at a corner if at all.
            if (!clipSegment(-tx, -ty, -(tx * v1x + ty * v1y)) || !clipSegment(tx, ty, tx * v2x + ty * v2y)) {
                return max(sepA, sepB) > 0f && closest(wa, wb) && collideCorners(a, ia, b, ib, radius, reach, record)
            }

            var hit = false
            for (k in 0 until 2) {
                val px = clip[2 * k]
                val py = clip[2 * k + 1]
                val sep = nx * (px - v1x) + ny * (py - v1y)
                if (sep > reach) continue
                if (sep <= radius) {
                    hit = true
                    deepest = max(deepest, radius - sep)
                }
                if (!record) continue
                // Midway between the two rounded surfaces.
                val m = (ref.r - inc.r - sep) / 2f
                val feature = (a.id.toLong() shl 40) or (b.id.toLong() shl 20) or (ia.toLong() shl 12) or
                    (ib.toLong() shl 6) or ((if (flip) 1L else 0L) shl 5) or (edge.toLong() shl 3) or
                    (incEdge.toLong() shl 1) or k.toLong()
                addContact(a, b, px + nx * m, py + ny * m, if (flip) -nx else nx, if (flip) -ny else ny,
                    radius - sep - penOffset, feature)
            }
            return hit
        }

        /**
         * Nearest points of the two core boxes, which do not overlap: every corner of one against
         * every edge of the other. Sets [nearA], [nearB], their distance [nearGap] and whether the
         * nearest feature on both sides is a corner ([nearCorner]) rather than a corner on a face.
         */
        private fun closest(p: WorldBox, q: WorldBox): Boolean {
            nearGap = Float.MAX_VALUE
            nearCorner = false
            fun scan(from: WorldBox, to: WorldBox, fromIsA: Boolean) {
                for (i in 0 until 4) {
                    val px = from.v[2 * i]
                    val py = from.v[2 * i + 1]
                    for (j in 0 until 4) {
                        val j2 = (j + 1) % 4
                        val ax = to.v[2 * j]; val ay = to.v[2 * j + 1]
                        val ex = to.v[2 * j2] - ax; val ey = to.v[2 * j2 + 1] - ay
                        val len = ex * ex + ey * ey
                        val t = if (len < 1e-6f) 0f else (((px - ax) * ex + (py - ay) * ey) / len).coerceIn(0f, 1f)
                        val cx = ax + ex * t
                        val cy = ay + ey * t
                        val gap = hypot(px - cx, py - cy)
                        if (gap < nearGap) {
                            nearGap = gap
                            nearCorner = t <= CORNER_T || t >= 1f - CORNER_T
                            if (fromIsA) { near[0] = px; near[1] = py; near[2] = cx; near[3] = cy; nearFeature = i * 4 + j }
                            else { near[0] = cx; near[1] = cy; near[2] = px; near[3] = py; nearFeature = 16 + i * 4 + j }
                        }
                    }
                }
            }
            scan(p, q, true)
            scan(q, p, false)
            return nearGap > 1e-3f && nearGap < Float.MAX_VALUE
        }

        /** One contact between two rounded corners (or a corner and a face), from [closest]. */
        private fun collideCorners(a: Body, ia: Int, b: Body, ib: Int, radius: Float, reach: Float, record: Boolean): Boolean {
            val gap = nearGap
            if (gap > reach) return false
            val nx = (near[2] - near[0]) / gap
            val ny = (near[3] - near[1]) / gap
            val hit = gap <= radius
            if (hit) deepest = max(deepest, radius - gap)
            if (!record) return hit
            val ra = a.world[ia].r
            val rb = b.world[ib].r
            // Midway between the two rounded surfaces.
            val px = (near[0] + nx * ra + near[2] - nx * rb) / 2f
            val py = (near[1] + ny * ra + near[3] - ny * rb) / 2f
            val feature = (a.id.toLong() shl 40) or (b.id.toLong() shl 20) or CORNER_KEY or (ia.toLong() shl 12) or
                (ib.toLong() shl 6) or nearFeature.toLong()
            addContact(a, b, px, py, nx, ny, radius - gap - penOffset, feature)
            return hit
        }

        /** Keeps the part of the segment in [clip] where n·p <= offset. */
        private fun clipSegment(nx: Float, ny: Float, offset: Float): Boolean {
            val d0 = nx * clip[0] + ny * clip[1] - offset
            val d1 = nx * clip[2] + ny * clip[3] - offset
            if (d0 > 0f && d1 > 0f) return false
            if (d0 > 0f || d1 > 0f) {
                val t = d0 / (d0 - d1)
                val ix = clip[0] + (clip[2] - clip[0]) * t
                val iy = clip[1] + (clip[3] - clip[1]) * t
                if (d0 > 0f) { clip[0] = ix; clip[1] = iy } else { clip[2] = ix; clip[3] = iy }
            }
            return true
        }

        private fun collideWalls(b: Body) {
            val w = width.toFloat()
            val h = height.toFloat()
            val s = margin(pointSpeed(b))
            for (si in b.world.indices) {
                val box = b.world[si]
                val r = box.r
                for (i in 0 until 4) {
                    val vx = box.v[2 * i]
                    val vy = box.v[2 * i + 1]
                    // Wall features: body a = WALL_ID, then part, side and corner.
                    val feature = (WALL_ID shl 40) or (b.id.toLong() shl 20) or (si.toLong() shl 12) or i.toLong()
                    if (vy + r > h - s) addContact(null, b, vx, h, 0f, -1f, vy + r - h, feature)
                    if (vy - r < s) addContact(null, b, vx, 0f, 0f, 1f, r - vy, feature or (1L shl 4))
                    if (vx + r > w - s) addContact(null, b, w, vy, -1f, 0f, vx + r - w, feature or (2L shl 4))
                    if (vx - r < s) addContact(null, b, 0f, vy, 1f, 0f, r - vx, feature or (3L shl 4))
                }
            }
        }

        private fun addContact(a: Body?, b: Body, px: Float, py: Float, nx: Float, ny: Float, pen: Float, key: Long) {
            if (contactCount == contacts.size) contacts += Contact()
            val c = contacts[contactCount++]
            c.a = a; c.b = b
            c.px = px; c.py = py
            c.nx = nx; c.ny = ny
            c.pen = pen
            c.key = key
        }

        private fun prepare(c: Contact) {
            val a = c.a
            val b = c.b
            c.rax = if (a != null) c.px - a.x else 0f
            c.ray = if (a != null) c.py - a.y else 0f
            c.rbx = c.px - b.x
            c.rby = c.py - b.y
            c.tx = -c.ny
            c.ty = c.nx
            val invMA = a?.invMass ?: 0f
            val invIA = a?.invInertia ?: 0f
            val raCn = c.rax * c.ny - c.ray * c.nx
            val rbCn = c.rbx * c.ny - c.rby * c.nx
            c.massN = 1f / (invMA + b.invMass + raCn * raCn * invIA + rbCn * rbCn * b.invInertia)
            val raCt = c.rax * c.ty - c.ray * c.tx
            val rbCt = c.rbx * c.ty - c.rby * c.tx
            c.massT = 1f / (invMA + b.invMass + raCt * raCt * invIA + rbCt * rbCt * b.invInertia)
            val vn = relativeX(c) * c.nx + relativeY(c) * c.ny
            if (c.pen < 0f) {
                // Not touching yet: may approach exactly as fast as closes the gap this step.
                c.target = c.pen / stepDt
            } else {
                val impactSpeed = -vn / density
                c.target = if (impactSpeed > 220f) -RESTITUTION * vn else 0f
                if (impactSpeed > 900f) tick()
            }
        }

        private fun warmStart(c: Contact, ratio: Float) {
            val slot = if (ratio > 0f) cache.find(c.key) else -1
            if (slot < 0) {
                c.jn = 0f
                c.jt = 0f
                return
            }
            c.jn = cache.normal(slot) * ratio
            c.jt = cache.tangent(slot) * ratio
            applyImpulse(c.a, c.b, c.rax, c.ray, c.rbx, c.rby, c.nx * c.jn + c.tx * c.jt, c.ny * c.jn + c.ty * c.jt)
        }

        private fun relativeX(c: Contact): Float {
            val a = c.a
            return c.b.vx - c.b.omega * c.rby - ((a?.vx ?: 0f) - (a?.omega ?: 0f) * c.ray)
        }

        private fun relativeY(c: Contact): Float {
            val a = c.a
            return c.b.vy + c.b.omega * c.rbx - ((a?.vy ?: 0f) + (a?.omega ?: 0f) * c.rax)
        }

        /** Sequential impulses with accumulated clamping: resting stacks settle instead of jittering. */
        private fun solve(c: Contact) {
            val vn = relativeX(c) * c.nx + relativeY(c) * c.ny
            val jnOld = c.jn
            c.jn = max(jnOld + c.massN * (c.target - vn), 0f)
            val dn = c.jn - jnOld
            applyImpulse(c.a, c.b, c.rax, c.ray, c.rbx, c.rby, c.nx * dn, c.ny * dn)

            val vt = relativeX(c) * c.tx + relativeY(c) * c.ty
            val maxF = FRICTION * c.jn
            val jtOld = c.jt
            c.jt = (jtOld - c.massT * vt).coerceIn(-maxF, maxF)
            val dj = c.jt - jtOld
            applyImpulse(c.a, c.b, c.rax, c.ray, c.rbx, c.rby, c.tx * dj, c.ty * dj)
        }

        private fun applyImpulse(a: Body?, b: Body, rax: Float, ray: Float, rbx: Float, rby: Float, jx: Float, jy: Float) {
            if (a != null) {
                a.vx -= jx * a.invMass
                a.vy -= jy * a.invMass
                a.omega -= (rax * jy - ray * jx) * a.invInertia
            }
            b.vx += jx * b.invMass
            b.vy += jy * b.invMass
            b.omega += (rbx * jy - rby * jx) * b.invInertia
        }

        private fun tick() {
            val now = SystemClock.uptimeMillis()
            if (now - lastHaptic < 70L) return
            lastHaptic = now
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    companion object {
        const val SETTING_ENABLED = "zeroxware_shake_physics"
        private const val SETTING_TEST = "zeroxware_shake_physics_test"
        private const val SETTING_TEST_GRAVITY = "zeroxware_shake_physics_gravity"
        const val SETTING_CONTROL_CENTER = "zeroxware_shake_control_center"
        private const val LAUNCHER_PACKAGE = "com.bbk.launcher2"
        private const val PLUGIN_PACKAGE = "com.vivo.systemuiplugin"
        private const val CONTROL_CENTER_WINDOW = "$PLUGIN_PACKAGE.systemui.vivoqscenter.QSCenterWindowView"
        /** Circle radius matching a G2 corner of radius 1 at the diagonal (measured: 58–60 px for tiles and a slider of r 61). */
        private const val G2_ROUND = 0.95f
        /** Slider fill as it shows over the dark glass (measured 205–210 grey); light mode not measured. */
        private const val SLIDER_FILL_DARK = 0xFFCFD0D0.toInt()
        private const val SLIDER_FILL_LIGHT = 0xFFFFFFFF.toInt()

        private const val SHAKE_THRESHOLD_G = 2.1f
        private const val SHAKE_PEAKS = 3
        private const val SHAKE_WINDOW_MS = 700L
        private const val SHAKE_COOLDOWN_MS = 1200L

        // ~600 px (dp) per meter keeps a 15 cm screen fall feeling weighty but quick.
        private const val PX_PER_METER = 600f
        private const val SOLVER_ITERATIONS = 8
        /** How fast a pair laid out overlapping is pushed apart, in dp per second. */
        private const val ALLOWANCE_DECAY = 24f
        private const val WALL_ID = 0xFFFFFL
        /** Key bit of a corner contact; part indices of a body stay far below 0x80. */
        private const val CORNER_KEY = 1L shl 19
        /** Share of an edge at either end where the nearest point counts as the corner. */
        private const val CORNER_T = 0.001f
        private const val POSITION_ITERATIONS = 3
        private const val MAX_GRAB_SPEED = 4500f
        private const val RESTITUTION = 0.28f
        private const val FRICTION = 0.45f

        private val installed = AtomicBoolean(false)
        private val controlCenterInstalled = AtomicBoolean(false)
        private val controlCenterWindows = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Class<*>, Boolean>())
        private var controller: LauncherController? = null
        private var controlCenter: ControlCenterController? = null

        fun isEnabled(context: Context) =
            Settings.Global.getInt(context.contentResolver, SETTING_ENABLED, 0) == 1

        fun isControlCenterEnabled(context: Context) =
            Settings.Global.getInt(context.contentResolver, SETTING_CONTROL_CENTER, 0) == 1
    }
}
