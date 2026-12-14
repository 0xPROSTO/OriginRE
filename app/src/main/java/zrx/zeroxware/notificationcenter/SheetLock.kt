package zrx.zeroxware.notificationcenter

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import kotlin.math.max
import kotlin.math.min
import zrx.zeroxware.app.Keys
import zrx.zeroxware.app.TYPED_MAX
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.SettingCache
import zrx.zeroxware.core.diagnosticMethod
import zrx.zeroxware.glass.GlassStyleHook
import zrx.zeroxware.island.LockIslandHook
import zrx.zeroxware.island.Torch
import zrx.zeroxware.systemui.LockClockView
import zrx.zeroxware.systemui.LockscreenClockHook

/**
 * The cover sheet as the lock screen of an unlocked iPhone ([SETTING], [CoverSheet]): the same
 * clock, widget row, torch and camera buttons and charging line as vivo's lock screen, the list
 * below the widgets as there, and the island's open lock ([LockIslandHook.sheet]).
 *
 * Over an unlocked phone vivo's whole keyguard stays in the shade window, laid out, under its host
 * (`vivo_keyguard_host_container`), which is gone. Showing the host would run vivo's keyguard (its
 * alpha tells the plugin the keyguard shows, its touches unlock), so the sheet never touches it: it
 * draws copies ([Mirror]) of the host's views at their layout places, through the public
 * `View.draw(Canvas)`: the view's own drawing comes in the copy, its children as their own render
 * nodes, vivo's glass of the widgets and the buttons with them. A view under a gone host is neither
 * laid out nor drawn by its window: before every frame a copy is drawn again when its view is dirty,
 * and a view that asked for a layout is laid out in place ([beforeDraw]). The anime clock is the
 * sheet's own ([LockClockView]) where the lock screen has it at rest ([LockscreenClockHook.restingSpot]).
 *
 * The list stands as on vivo's lock screen: folded into a pill ("N notifications", vivo's state 0)
 * or open below the widgets (its other states). The sheet takes the state vivo's lock screen had last
 * ([install]); a pull down at the list's top folds it, a tap on the pill opens it. Scrolled, the open
 * list takes the header with it towards vivo's expanded list: the widget row goes up with the rows
 * and the clock gets smaller above it, then all of it goes up with the list.
 */
internal object SheetLock {
    const val SETTING = "zeroxware_cover_sheet_lock_screen"

    private const val TAG = "SheetLock"
    private const val PLUGIN = "com.vivo.systemuiplugin"
    private const val STATE_MANAGE = "com.vivo.systemui.statusbar.notification.VivoKeyguardNotificationStateManage"
    private const val BLUR_CONTROLLER = "com.vivo.blur.VivoNotificationBlurController"
    /** VivoKeyguardNotificationStateManage.mCurrentState: the count pill; the unlocked phone's. */
    private const val STATE_ICON = 0
    private const val STATE_UNLOCKED = 4

    // vivo's keyguard views (the plugin's ids, but for the pill and the status bar header: SystemUI's).
    private const val TIME = "time_container"
    private const val WIDGETS = "vivo_keyguard_widget_blur_container"
    private const val WIDGET_GROUP = "vivo_keyguard_widget_group"
    private const val TOOLS = "tools_view"
    private const val LEFT_TOOL = "left_blur_view"
    private const val RIGHT_TOOL = "right_blur_view"
    private const val BOTTOM_INFO = "bottom_info_container"
    private const val PILL = "vivo_keyguard_notifi_number_view"
    private const val PILL_ICON = "vivo_keyguard_count_view_icon"
    private const val PILL_TEXT = "count_view_number_text"
    private const val CARRIER = "keyguard_carrier_container"
    private val NAMES = setOf(TIME, WIDGETS, WIDGET_GROUP, TOOLS, LEFT_TOOL, RIGHT_TOOL, BOTTOM_INFO, PILL, CARRIER)

    /** Scrolled this far, the open list has taken the header to vivo's expanded list (its widget row is that much higher), dp. */
    private const val SHIFT_DP = 204f
    /** vivo's expanded list: the anime clock's top and the native clock's date, dp. */
    private const val EXPANDED_TOP_DP = 81f
    private const val EXPANDED_NATIVE_TOP_DP = 63f
    /** The native clock's size there. */
    private const val NATIVE_EXPANDED_SCALE = 0.62f
    /** From the widget row to the first notification, as on the lock screen, dp; without widgets, from the clock. */
    private const val LIST_GAP_DP = 62f
    private const val CLOCK_GAP_DP = 24f
    /** The list's last row ends this far above the buttons, dp. */
    private const val TOOLS_GAP_DP = 12f
    /** The pill stands this far above the buttons where vivo has not laid it out, dp. */
    private const val PILL_ABOVE_TOOLS_DP = 57f
    /** The pill: height, side padding, icon, gap to the text, text size, dp / sp. */
    private const val PILL_HEIGHT_DP = 30f
    private const val PILL_PAD_DP = 14f
    private const val PILL_ICON_DP = 16f
    private const val PILL_GAP_DP = 6f
    private const val PILL_TEXT_SP = 12f
    /** A pull at the list's top goes this share of the finger's way; past this (dp) the list folds into the pill. */
    private const val PULL_SHARE = 0.55f
    private const val FOLD_PULL_DP = 40f
    private const val FOLD_MS = 340L
    private const val BACK_MS = 240L
    private val EASE = PathInterpolator(0.3f, 0f, 0.1f, 1f)
    private val NOTHING = Matrix().apply { setScale(0f, 0f) }

    private val main = Handler(Looper.getMainLooper())
    /** vivo's lock screen list state as it was last before an unlock; -1 until vivo sets one. */
    @Volatile private var lastState = -1
    private var currentState: java.lang.reflect.Field? = null
    private var loader: ClassLoader? = null

    /** The sheet is on in this look. */
    var active = false
        private set
    /** The list is folded into the pill (the sheet's own state; vivo's lock screen sets it, [install]). */
    private var folded = false
    /** 0: the list is open, 1: folded into the pill; animated. */
    private var fold = 0f
    /** The list pulled down at its top, px. */
    private var pull = 0f
    private var pullPassed = false
    private var animator: ValueAnimator? = null
    /** How far the list is scrolled, px, as the sheet last placed it. */
    private var lift = 0f
    /** The sheet places itself again (an animation of the fold went on). */
    var onChange: () -> Unit = {}

    private var panel: WeakReference<View>? = null
    private var holder: WeakReference<ViewGroup>? = null
    private var stack: WeakReference<View>? = null
    private val views = HashMap<String, WeakReference<View>>()
    private var clockMirror: WeakReference<Mirror>? = null
    private var widgetMirror: WeakReference<Mirror>? = null
    private var bottomMirror: WeakReference<Mirror>? = null
    private var pill: WeakReference<Pill>? = null
    private val listMatrix = Matrix()
    private var listMoved = false

    // Places by layout in the panel, px; NaN when vivo has none.
    private var widgetsBottom = Float.NaN
    private var toolsTop = Float.NaN
    private var pillTop = 0f
    private var nativeTop = Float.NaN
    private var spot: LockscreenClockHook.Spot? = null
    /** The first row's place and the room kept under the last one, px: [SheetList.show]. */
    var listTop = 0
        private set
    var listBelow = 0
        private set
    private var count = 0
    private val position = FloatArray(2)
    private val spare = FloatArray(2)

    private var torch: Torch? = null
    private var torchOn = false
    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == torch?.id) torchOn = enabled
        }
    }
    private var pressed = 0
    private var pressHost: WeakReference<View>? = null
    private val pressDone = Runnable {
        val side = pressed
        pressed = 0
        val host = pressHost?.get() ?: return@Runnable
        if (side == 0) return@Runnable
        host.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        act(host.context, side)
    }

    /** The state vivo's lock screen list was in last, kept for the sheet ([STATE_ICON]: folded). */
    fun install(loader: ClassLoader) {
        this.loader = loader
        runCatching {
            val type = HookDiagnostics.findClass(STATE_MANAGE, false, loader)
            val field = type.getDeclaredField("mCurrentState").apply { isAccessible = true }
            currentState = field
            HookBridge.hookMethod(type.diagnosticMethod("updateNotificationDisplayStyle", String::class.java, Boolean::class.javaPrimitiveType), object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    val state = field.getInt(param.thisObject)
                    if (state == STATE_UNLOCKED) return
                    lastState = state
                    if (Looper.myLooper() === Looper.getMainLooper()) follow(state) else main.post { follow(state) }
                }
            })
        }.onFailure { HookDiagnostics.event(TAG, "NOT_FOUND", "lock screen list state", it) }
    }

    /** vivo's lock screen changed its list: the sheet folds or opens its own the same way, the next time it comes. */
    private fun follow(state: Int) {
        if (active) return
        folded = state == STATE_ICON
        fold = if (folded) 1f else 0f
    }

    fun on(): Boolean = SettingCache.on(SETTING)

    /**
     * The sheet comes in this look: finds vivo's keyguard views in [panelView] and puts the copies
     * into [holderView] around it. False when the keyguard is not there: the sheet is its own then.
     */
    fun prepare(panelView: View, holderView: ViewGroup, list: ViewGroup?): Boolean {
        if (!find(panelView)) {
            HookDiagnostics.event(TAG, "NOT_FOUND", "keyguard views")
            return false
        }
        panel = WeakReference(panelView)
        holder = WeakReference(holderView)
        stack = list?.let(::WeakReference)
        val anime = SettingCache.on(Keys.LOCK_CLOCK_ANIME)
        val context = holderView.context
        val full = { FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT) }
        val clocks = mirror(clockMirror, context, full()).also { clockMirror = WeakReference(it) }
        val widgets = mirror(widgetMirror, context, full()).also { widgetMirror = WeakReference(it) }
        val bottom = mirror(bottomMirror, context, full()).also { bottomMirror = WeakReference(it) }
        val counter = pill?.get() ?: Pill(context).also { pill = WeakReference(it) }
        clocks.set(panelView, if (anime) emptyList() else listOfNotNull(view(TIME)))
        widgets.set(panelView, listOfNotNull(view(WIDGETS)))
        bottom.set(panelView, listOfNotNull(view(TOOLS), view(BOTTOM_INFO)))
        // Under the panel the clock and the widgets (the rows go over them), above it the buttons and the pill.
        below(holderView, clocks, panelView)
        below(holderView, widgets, panelView)
        above(holderView, bottom, panelView)
        above(holderView, counter, panelView)
        counter.style(view(PILL))
        measure(panelView)
        count = count()
        counter.setCount(count)
        animator?.cancel()
        animator = null
        pull = 0f
        fold = if (folded) 1f else 0f
        for (view in arrayOf(clocks, widgets, bottom, counter)) view.visibility = View.VISIBLE
        active = true
        runCatching {
            val light = torch ?: Torch(context).also { torch = it }
            light.listen(torchCallback, main)
        }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "torch state", it) }
        ClearAllButton.sheet(true)
        LockIslandHook.sheet(true)
        HookDiagnostics.applied(TAG, "lock screen look: widgets=${view(WIDGETS) != null} tools=${view(TOOLS) != null} " +
            "clock=${if (anime) "anime" else if (view(TIME) != null) "native" else "none"} folded=$folded")
        return true
    }

    private fun mirror(ref: WeakReference<Mirror>?, context: Context, params: ViewGroup.LayoutParams): Mirror =
        ref?.get() ?: Mirror(context).also { it.layoutParams = params }

    private fun below(holder: ViewGroup, view: View, anchor: View) {
        if (view.parent === holder && holder.indexOfChild(view) == holder.indexOfChild(anchor) - 1) return
        (view.parent as? ViewGroup)?.removeView(view)
        holder.addView(view, holder.indexOfChild(anchor))
    }

    private fun above(holder: ViewGroup, view: View, anchor: View) {
        if (view.parent === holder && holder.indexOfChild(view) > holder.indexOfChild(anchor)) return
        (view.parent as? ViewGroup)?.removeView(view)
        holder.addView(view, holder.indexOfChild(anchor) + 1)
    }

    private fun view(name: String): View? = views[name]?.get()

    /** vivo's keyguard views in the panel, found once and again when they were made anew. */
    private fun find(panelView: View): Boolean {
        val known = views[TOOLS]?.get() ?: views[WIDGETS]?.get()
        if (known == null || !known.isAttachedToWindow || !CoverSheet.within(known, panelView)) {
            views.clear()
            fun walk(view: View) {
                CoverSheet.idName(view)?.takeIf { it in NAMES && it !in views }?.let { views[it] = WeakReference(view) }
                if (views.size == NAMES.size) return
                if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
            walk(panelView)
        }
        return view(TOOLS) != null || view(WIDGETS) != null
    }

    /** The status bar header's carrier label of the lock screen, for the sheet's status bar ([CoverSheet]). */
    fun carrier(): View? = view(CARRIER)?.takeIf { active && it.isAttachedToWindow }

    /** The places of the lock screen's parts by their layout. */
    private fun measure(panelView: View) {
        val density = panelView.resources.displayMetrics.density
        val height = panelView.height.toFloat()
        widgetsBottom = view(WIDGET_GROUP)?.takeIf { it.visibility == View.VISIBLE && it.height > 0 && view(WIDGETS)?.visibility == View.VISIBLE }?.let { group ->
            if (!place(group, panelView)) return@let Float.NaN
            val rows = (group as? ViewGroup)?.let { g -> (0 until g.childCount).map(g::getChildAt).filter { it.visibility == View.VISIBLE && it.height > 0 } }
            position[1] + (rows?.maxOfOrNull { it.bottom } ?: group.height)
        } ?: Float.NaN
        val buttons = listOfNotNull(view(LEFT_TOOL), view(RIGHT_TOOL)).filter { it.visibility == View.VISIBLE && it.height > 0 }
            .mapNotNull { if (place(it, panelView)) position[1] else null }
        toolsTop = buttons.minOrNull() ?: view(TOOLS)?.takeIf { it.visibility == View.VISIBLE && place(it, panelView) }?.let { position[1] + it.height / 2f } ?: height
        pillTop = view(PILL)?.takeIf { it.height > 0 && place(it, panelView) }?.let { position[1] } ?: (toolsTop - PILL_ABOVE_TOOLS_DP * density)
        nativeTop = Float.NaN
        if (!SettingCache.on(Keys.LOCK_CLOCK_ANIME)) {
            (view(TIME) as? ViewGroup)?.let { time ->
                val style = (0 until time.childCount).map(time::getChildAt)
                    .filter { it.visibility == View.VISIBLE && it !is LockClockView && it.height > 0 && CoverSheet.idName(it) == null }
                    .maxByOrNull { it.height } ?: return@let
                val first = (style as? ViewGroup)?.let { g -> (0 until g.childCount).map(g::getChildAt).filter { it.visibility == View.VISIBLE }.minOfOrNull { it.top } } ?: 0
                if (place(style, panelView)) nativeTop = position[1] + first
            }
        }
        spot = LockscreenClockHook.restingSpot(panelView)
        val clockBottom = spot?.bottom ?: nativeTop.takeIf { !it.isNaN() }?.let { it + height * 0.2f }
        listTop = when {
            !widgetsBottom.isNaN() -> widgetsBottom + LIST_GAP_DP * density
            clockBottom != null -> clockBottom + CLOCK_GAP_DP * density
            else -> height * 0.42f
        }.toInt()
        listBelow = (height - toolsTop + TOOLS_GAP_DP * density).toInt().coerceAtLeast(0)
    }

    /** [view]'s place in [root] by layout alone (vivo's translations left out) into [position]; false when [root] does not hold it. */
    private fun place(view: View, root: View): Boolean = offset(view, root, position)

    fun offset(view: View, root: View, out: FloatArray): Boolean {
        var x = 0f
        var y = 0f
        var at: View = view
        while (at !== root) {
            x += at.left
            y += at.top
            val parent = at.parent as? View ?: return false
            x -= parent.scrollX
            y -= parent.scrollY
            at = parent
        }
        out[0] = x
        out[1] = y
        return true
    }

    /**
     * Places the copies for the sheet [offset] px from its place (above the screen while it comes
     * down), the list scrolled [lift] px, [fade] of it left as vivo goes to its control center.
     */
    fun apply(panelView: View, offset: Float, lift: Float, fade: Float) {
        if (!active) return
        this.lift = lift
        val density = panelView.resources.displayMetrics.density
        val lifted = lift * (1f - fold)
        val most = SHIFT_DP * density
        val shift = min(lifted, most)
        val beyond = max(0f, lifted - most)
        val expanded = shift / most
        fun View.follow(top: Float) {
            translationX = panelView.translationX
            scaleX = panelView.scaleX
            scaleY = panelView.scaleY
            pivotX = panelView.pivotX
            pivotY = panelView.pivotY - top
            val shown = if (fade > 0.02f) View.VISIBLE else View.INVISIBLE
            if (visibility != shown) visibility = shown
            alpha = fade
        }
        widgetMirror?.get()?.let {
            it.translationY = offset - lifted
            it.follow(it.translationY)
        }
        clockMirror?.get()?.let {
            it.follow(0f)
            if (!nativeTop.isNaN()) {
                val scale = 1f + (NATIVE_EXPANDED_SCALE - 1f) * expanded
                it.pivotX = it.width / 2f
                it.pivotY = nativeTop
                it.scaleX = scale * panelView.scaleX
                it.scaleY = scale * panelView.scaleY
                it.translationY = offset + (EXPANDED_NATIVE_TOP_DP * density - nativeTop) * expanded - beyond
            } else {
                it.translationY = offset - lifted
            }
        }
        bottomMirror?.get()?.let {
            it.translationY = offset
            it.follow(offset)
        }
        pill?.get()?.let {
            it.translationY = pillTop + offset
            it.follow(it.translationY)
            it.look(fold * fade)
        }
        placeList()
    }

    /** The anime clock where the lock screen has it at rest, on its way to vivo's expanded list as the list scrolls ([apply]). */
    fun placeClock(clock: LockClockView, offset: Float) {
        val density = clock.resources.displayMetrics.density
        val lifted = lift * (1f - fold)
        val most = SHIFT_DP * density
        val shift = min(lifted, most)
        val beyond = max(0f, lifted - most)
        val expanded = shift / most
        val at = spot
        val restTop = at?.top ?: (60f * density)
        val top = restTop + (EXPANDED_TOP_DP * density - restTop) * expanded
        val floor = at?.floor?.takeIf { !it.isNaN() }?.let { it - shift }
        val bottom = if (floor != null) min(at.bottom, floor) else at?.bottom ?: (top + clock.faceHeight)
        clock.fitHeight(floor?.let { (it - top).toInt().coerceAtLeast(1) } ?: 0)
        val face = clock.faceHeight
        val y = if (bottom - top > face) top + (bottom - top - face) / 2f else top
        clock.translationY = y - clock.dateHeight + (at?.offset ?: 0f) + offset - beyond - clock.top
    }

    /** The anime clock's size and date as on the lock screen. */
    fun configureClock(clock: LockClockView) {
        clock.configure(
            SettingCache.int(Keys.LOCK_CLOCK_SCALE, 100).coerceIn(1, TYPED_MAX) / 100f,
            SettingCache.on(Keys.LOCK_CLOCK_DATE),
        )
    }

    /** The list folding into the pill (scaled down to its middle) or pulled down at its top. */
    private fun placeList() {
        val list = stack?.get() ?: return
        when {
            fold >= 1f -> {
                list.setAnimationMatrix(NOTHING)
                listMoved = true
            }
            fold <= 0f && pull == 0f -> if (listMoved) {
                list.setAnimationMatrix(null)
                listMoved = false
            }
            else -> {
                val k = 1f - fold
                listMatrix.setTranslate(0f, pull * k)
                val pillHeight = pill?.get()?.height ?: 0
                val stackTop = panel?.get()?.let { if (offset(list, it, spare)) spare[1] else null } ?: list.top.toFloat()
                listMatrix.postScale(k, k, list.width / 2f, pillTop + pillHeight / 2f - stackTop)
                list.setAnimationMatrix(listMatrix)
                listMoved = true
            }
        }
    }

    /**
     * Before every draw of the shade window: a copy is drawn again when its view changed, a view
     * that asked for a layout (its window lays out nothing under the gone host) is laid out in
     * place, and the pill counts the notifications.
     */
    fun beforeDraw() {
        if (!active) return
        val panelView = panel?.get() ?: return
        var moved = false
        for (ref in arrayOf(clockMirror, widgetMirror, bottomMirror)) {
            val mirror = ref?.get() ?: continue
            for (source in mirror.sources) {
                val view = source.get() ?: continue
                if (!view.isAttachedToWindow) continue
                if (view.isLayoutRequested) {
                    relayout(view)
                    moved = true
                }
                if (view.isDirty) mirror.invalidate()
            }
        }
        if (moved) {
            measure(panelView)
            onChange()
        }
        if (fold > 0f) {
            val now = count()
            if (now != count) {
                count = now
                pill?.get()?.setCount(now)
            }
        }
    }

    private fun relayout(view: View) {
        val parent = view.parent as? View ?: return
        if (views[BOTTOM_INFO]?.get() === view) {
            // Its width is its text's (the charging line), in the middle of the screen.
            view.measure(View.MeasureSpec.makeMeasureSpec(parent.width, View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val left = (parent.width - view.measuredWidth) / 2
            view.layout(left, view.top, left + view.measuredWidth, view.top + view.measuredHeight)
        } else {
            view.measure(View.MeasureSpec.makeMeasureSpec(view.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(view.height, View.MeasureSpec.EXACTLY))
            view.layout(view.left, view.top, view.right, view.bottom)
        }
    }

    private val childrenGetters = HashMap<Class<*>, Method?>()

    /** The notifications in the list: its rows, a group's by its children. */
    private fun count(): Int {
        val list = stack?.get() as? ViewGroup ?: return 0
        var total = 0
        for (i in 0 until list.childCount) {
            val row = list.getChildAt(i)
            if (row.visibility != View.VISIBLE || !row.javaClass.name.endsWith("ExpandableNotificationRow")) continue
            val getter = childrenGetters.getOrPut(row.javaClass) {
                listOf("getAttachedChildren", "getNotificationChildren").firstNotNullOfOrNull { runCatching { row.javaClass.getMethod(it) }.getOrNull() }
            }
            val children = getter?.let { runCatching { it.invoke(row) as? List<*> }.getOrNull() }
            total += children?.size?.takeIf { it > 0 } ?: 1
        }
        return total
    }

    fun folded(): Boolean = active && folded

    /** A pull down that starts at raw [y] may fold the list: open, at its top, with notifications, below the widgets. */
    fun canFold(y: Float): Boolean {
        if (!active || folded || fold > 0f || lift > 0.5f || count <= 0) return false
        val mirror = widgetMirror?.get() ?: return false
        val top = if (!widgetsBottom.isNaN()) widgetsBottom else listTop.toFloat()
        return y >= top + mirror.translationY && y < toolsTop + (bottomMirror?.get()?.translationY ?: 0f)
    }

    /** The finger is [distance] px below where the pull started. */
    fun pull(distance: Float, host: View) {
        pull = max(0f, distance) * PULL_SHARE
        val passed = pull >= FOLD_PULL_DP * host.resources.displayMetrics.density
        if (passed != pullPassed) {
            pullPassed = passed
            if (passed) host.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        onChange()
    }

    /** The pull let go: folded past its mark, back up short of it. */
    fun letGoPull() {
        val passed = pullPassed
        pullPassed = false
        if (passed) foldTo(true) else animate(BACK_MS, fold, fold)
    }

    /** A tap on the pill opens the list. */
    fun unfold(host: View) {
        host.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        foldTo(false)
    }

    private fun foldTo(fold: Boolean) {
        folded = fold
        if (fold) count = count().also { pill?.get()?.setCount(it) }
        animate(FOLD_MS, this.fold, if (fold) 1f else 0f)
        HookDiagnostics.applied(TAG, if (fold) "list folded" else "list opened")
    }

    /** From [from] to [to] of the fold, the pull going back to nothing on the way. */
    private fun animate(ms: Long, from: Float, to: Float) {
        animator?.cancel()
        val pulled = pull
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = EASE
            addUpdateListener {
                val t = it.animatedValue as Float
                fold = from + (to - from) * t
                pull = pulled * (1f - t)
                onChange()
            }
            start()
        }
    }

    /** Whether the raw point is on the pill while it shows. */
    fun pillAt(x: Float, y: Float): Boolean {
        val view = pill?.get()?.takeIf { active && fold >= 0.99f && count > 0 && it.isAttachedToWindow } ?: return false
        val at = IntArray(2).also(view::getLocationOnScreen)
        val pad = 8f * view.resources.displayMetrics.density
        val box = view.box
        return x >= at[0] + box.left - pad && x <= at[0] + box.right + pad && y >= at[1] - pad && y <= at[1] + view.height + pad
    }

    /** Which quick tool button the raw point is on: 1 the left one, 2 the right one, 0 neither. */
    fun toolAt(x: Float, y: Float): Int {
        if (!active) return 0
        val mirror = bottomMirror?.get()?.takeIf { it.visibility == View.VISIBLE } ?: return 0
        val panelView = panel?.get() ?: return 0
        val at = IntArray(2).also(mirror::getLocationOnScreen)
        val pad = 6f * mirror.resources.displayMetrics.density
        for ((side, name) in arrayOf(1 to LEFT_TOOL, 2 to RIGHT_TOOL)) {
            val button = view(name)?.takeIf { it.visibility == View.VISIBLE && it.width > 0 } ?: continue
            if (!place(button, panelView)) continue
            val left = at[0] + position[0] - pad
            val top = at[1] + position[1] - pad
            if (x >= left && x <= left + button.width + 2 * pad && y >= top && y <= top + button.height + 2 * pad) return side
        }
        return 0
    }

    /** A press on a button: held for a long press, it does what vivo's lock screen does with it. */
    fun press(side: Int, host: View) {
        cancelPress()
        pressed = side
        pressHost = WeakReference(host)
        host.postDelayed(pressDone, android.view.ViewConfiguration.getLongPressTimeout().toLong())
    }

    fun cancelPress() {
        pressed = 0
        pressHost?.get()?.removeCallbacks(pressDone)
    }

    /** The torch on or off, the camera, or the app vivo's button starts. */
    private fun act(context: Context, side: Int) {
        val tools = view(TOOLS) ?: return
        val info = runCatching { tools.javaClass.getMethod(if (side == 1) "getLeftQuickToolInfo" else "getRightQuickToolInfo").invoke(tools) }
            .onFailure { HookDiagnostics.event(TAG, "NOT_FOUND", "quick tool info", it) }.getOrNull() ?: return
        val raw = runCatching { info.javaClass.getMethod("getRaw").invoke(info) as? String }.getOrNull().orEmpty()
        val kind = info.javaClass.simpleName
        when {
            "FlashLight" in kind || raw.contains("flashlight") -> switchTorch(context)
            "Camera" in kind || raw.contains("camera") -> {
                val intent = context.packageManager.getLaunchIntentForPackage("com.android.camera")
                    ?: Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
                CoverSheet.start(context, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), "camera")
            }
            "None" in kind -> Unit
            else -> {
                val intent = runCatching { info.javaClass.getMethod("launch", Context::class.java).invoke(info, context) as? Intent }
                    .onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", "quick tool $kind", it) }.getOrNull()
                if (intent != null) CoverSheet.start(context, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), kind)
                else HookDiagnostics.event(TAG, "NOT_APPLIED", "quick tool $kind ($raw): nothing to start")
            }
        }
    }

    private fun switchTorch(context: Context) {
        runCatching {
            val light = torch ?: Torch(context).also { torch = it }
            val level = Settings.Global.getInt(context.contentResolver, light.levelSetting, light.levels).coerceIn(1, light.levels)
            light.set(!torchOn, level)
            HookDiagnostics.applied(TAG, "torch ${if (torchOn) "off" else "on"}")
        }.onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", "torch", it) }
    }

    /** The sheet is gone: the copies are hidden, the list and the buttons are vivo's again. */
    fun reset() {
        if (!active) return
        active = false
        cancelPress()
        animator?.cancel()
        animator = null
        pull = 0f
        pullPassed = false
        fold = if (folded) 1f else 0f
        for (ref in arrayOf(clockMirror, widgetMirror, bottomMirror)) ref?.get()?.visibility = View.GONE
        pill?.get()?.let {
            it.look(0f)
            it.visibility = View.GONE
        }
        stack?.get()?.setAnimationMatrix(null)
        listMoved = false
        runCatching { torch?.stopListening(torchCallback) }
        ClearAllButton.sheet(false)
        LockIslandHook.sheet(false)
    }

    /**
     * Draws vivo's views where they are laid out in the panel ([sources]): the views themselves are
     * under the keyguard's gone host, their window draws none of them.
     */
    private class Mirror(context: Context) : View(context) {
        val sources = ArrayList<WeakReference<View>>(2)
        private var root: WeakReference<View>? = null
        private val at = FloatArray(2)

        init {
            CoverSheet.keepColors(this)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        /** vivo's glass in the copies is drawn past alpha anyway: no layer for the view's. */
        override fun hasOverlappingRendering() = false

        fun set(panel: View, views: List<View>) {
            root = WeakReference(panel)
            sources.clear()
            views.mapTo(sources, ::WeakReference)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val panel = root?.get() ?: return
            for (ref in sources) {
                val view = ref.get() ?: continue
                if (!view.isAttachedToWindow || view.visibility != VISIBLE || view.alpha <= 0f || view.width <= 0 || view.height <= 0) continue
                if (!offset(view, panel, at)) continue
                val saved = canvas.save()
                canvas.translate(at[0] + panel.left - left, at[1] + panel.top - top)
                view.draw(canvas)
                canvas.restoreToCount(saved)
            }
        }
    }

    /**
     * The folded list: "N notifications" with vivo's bell, in the middle of the screen where vivo's
     * lock screen has it, on the lock screen's glass of the cards.
     */
    private class Pill(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, PILL_TEXT_SP, resources.displayMetrics)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private var icon: Drawable? = null
        private var text = ""
        val box = RectF()
        private val glassBox = RectF()
        private var glassOn = false
        private var glassNight = false
        private var shown = -1f

        init {
            CoverSheet.keepColors(this)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (PILL_HEIGHT_DP * density).toInt())
        }

        override fun hasOverlappingRendering() = false

        /** vivo's bell and the look of its count, from its own pill (hidden over the unlocked phone). */
        fun style(vivo: View?) {
            val bell = vivo?.let { CoverSheet.find(it, PILL_ICON) } as? ImageView
            icon = bell?.drawable?.constantState?.newDrawable(resources)?.mutate() ?: icon
            (vivo?.let { CoverSheet.find(it, PILL_TEXT) } as? TextView)?.let { label ->
                paint.textSize = label.textSize
                paint.typeface = label.typeface ?: paint.typeface
                paint.color = label.currentTextColor
            }
            vivo?.takeIf { it.height > 0 }?.let { model ->
                if (layoutParams.height != model.height) layoutParams = layoutParams.apply { height = model.height }
            }
            icon?.setTint(paint.color)
        }

        fun setCount(count: Int) {
            val id = resources.getIdentifier("vivo_notification_count", "plurals", context.packageName)
            text = runCatching { if (id != 0) resources.getQuantityString(id, count, count) else null }.getOrNull()
                ?: if (resources.configuration.locales[0]?.language == "ru") "Уведомлений: $count" else "$count notifications"
            invalidate()
        }

        /** Shown at [alpha]: the glass too, which is drawn past the view's alpha; dropped unseen. */
        fun look(alpha: Float) {
            this.alpha = alpha
            if (alpha == shown) return
            shown = alpha
            if (alpha <= 0f) {
                if (glassOn) {
                    runCatching { View::class.java.getMethod("clearMaterial").invoke(this) }
                    glassOn = false
                }
                return
            }
            glass(force = false)
            runCatching { View::class.java.getMethod("setMaterialAlpha", Float::class.javaPrimitiveType).invoke(this, alpha) }
        }

        private fun layOut() {
            val h = height.toFloat()
            val iconSize = if (icon != null) PILL_ICON_DP * density else 0f
            val gap = if (icon != null) PILL_GAP_DP * density else 0f
            val w = PILL_PAD_DP * density * 2 + iconSize + gap + paint.measureText(text)
            box.set((width - w) / 2f, 0f, (width + w) / 2f, h)
        }

        /** vivo's lock screen glass of the cards (style 0 of what lies behind the window, its dynamic colours) over the pill. */
        private fun glass(force: Boolean) {
            layOut()
            val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            if (glassOn && !force && glassNight == night && glassBox == box) return
            if (box.isEmpty) return
            glassNight = night
            glassBox.set(box)
            glassOn = runCatching {
                val i = Int::class.javaPrimitiveType
                val f = Float::class.javaPrimitiveType
                val type = View::class.java
                GlassStyleHook.shellPane(this)
                type.getMethod("setMaterial", i, i).invoke(this, 0, 2)
                runCatching { type.getMethod("chooseMaterialBlurIteration", i).invoke(this, 4) }
                runCatching { type.getMethod("setMaterialColorGain", f, f, f).invoke(this, 0f, 0f, 0.1f) }
                val loader = SheetLock.loader
                runCatching {
                    val blur = Class.forName(BLUR_CONTROLLER, false, loader)
                    blur.getMethod("setBlurDynamicColorParams", View::class.java, Boolean::class.javaPrimitiveType).invoke(null, this, true)
                    if (!night) {
                        val controller = blur.getMethod("getInstance").invoke(null)
                        blur.getMethod("animateBlurFromLightToDark", View::class.java, f).invoke(controller, this, 1f)
                    }
                }.onFailure { HookDiagnostics.event(TAG, "NOT_FOUND", "pill glass colours", it) }
                val radius = box.height() / 2f
                type.getMethod("setMaterialCornerRadius", f).invoke(this, radius)
                type.getMethod("setMaterialRegion", RectF::class.java, f).invoke(this, RectF(box), radius)
                invalidate()
            }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "pill glass", it) }.isSuccess
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            if (glassOn) glass(force = true)
        }

        override fun onDraw(canvas: Canvas) {
            if (text.isEmpty()) return
            layOut()
            if (glassOn && glassBox != box) glass(force = true)
            var x = box.left + PILL_PAD_DP * density
            val cy = height / 2f
            icon?.let {
                val size = PILL_ICON_DP * density
                it.setBounds(x.toInt(), (cy - size / 2).toInt(), (x + size).toInt(), (cy + size / 2).toInt())
                it.draw(canvas)
                x += size + PILL_GAP_DP * density
            }
            val metrics = paint.fontMetrics
            canvas.drawText(text, x, cy - (metrics.ascent + metrics.descent) / 2f, paint)
        }
    }
}
