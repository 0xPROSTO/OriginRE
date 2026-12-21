package zrx.zeroxware.notificationcenter

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.RectF
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import kotlin.math.abs
import kotlin.math.min
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.SettingCache
import zrx.zeroxware.core.diagnosticMethod
import zrx.zeroxware.island.Torch
import zrx.zeroxware.systemui.LockClockView

/**
 * The cover sheet as the lock screen of an unlocked iPhone ([SETTING], [CoverSheet]): vivo's own
 * lock screen clock, widget row, torch and camera buttons, charging line and notification list.
 *
 * The list is vivo's lock screen list: while the sheet shows, the notification list is told it
 * stands on the lock screen (`NotificationStackScrollLayout.setStatusBarState(KEYGUARD)`, the list
 * alone, not SystemUI's status bar state), and vivo lays it out as there: the stack with its "N more
 * from" line, the count pill, the expanded list with its collapse button, its own pulls between
 * them. It starts in the state vivo's lock screen had last ([install]), at the lock screen's top
 * padding ([listPadding]).
 *
 * Over an unlocked phone vivo's keyguard views stay in the shade window, laid out, under their host
 * (`vivo_keyguard_host_container`), which is gone. Showing the host would run vivo's keyguard (its
 * alpha tells the plugin the keyguard shows, its touches unlock), so the sheet never touches it: it
 * draws copies ([Mirror]) of the host's views through the public `View.draw(Canvas)`, at their
 * layout places with their own and their parents' moves and alpha below the host. The anime clock
 * is the lock screen's own, inside vivo's clock ([zrx.zeroxware.systemui.LockscreenClockHook]).
 * A tap on the clock's time opens the clock app, on its date the calendar ([clockAt]).
 * A view under a gone host is neither laid out nor drawn by its window: before every frame a copy
 * is drawn again when its view changed, and a view that asked for a layout is laid out in place
 * ([beforeDraw]).
 */
internal object SheetLock {
    const val SETTING = "zeroxware_cover_sheet_lock_screen"

    private const val TAG = "SheetLock"
    private const val STATE_MANAGE = "com.vivo.systemui.statusbar.notification.VivoKeyguardNotificationStateManage"
    private const val COORDINATOR = "com.android.systemui.statusbar.notification.collection.coordinator.VivoKeyguardCoordinator"
    private const val NOTIFICATION_CONTROLLER = "com.vivo.systemui.statusbar.notification.keyguard.VivoKeyguardNotificationController"
    private const val STACK = "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"
    private const val STACK_CONTROLLER = "com.vivo.systemui.statusbar.notification.stack.VivoNotificationStackScrollLayoutController"
    private const val SHELF = "com.android.systemui.statusbar.NotificationShelf"
    private const val PILL = "vivo_keyguard_notifi_number_view"
    private const val CENTRAL_SURFACES = "com.android.systemui.statusbar.phone.CentralSurfacesImpl"
    private const val PLUGIN = "com.vivo.systemuiplugin"
    /** The plugin's room under the lock screen list without the fingerprint icon. */
    private const val BOTTOM_MARGIN = "vivo_keyguard_notification_bottom_margin_screen_bottom"
    private const val ALGORITHM = "com.vivo.systemui.statusbar.notification.stack.VivoStackScrollAlgorithm"
    private const val WINDOW_STATE = "com.android.systemui.shade.NotificationShadeWindowState"
    private const val POSITION = "com.vivo.systemui.statusbar.notification.keyguard.VivoKeyguardNotificationPositionMediator"
    /** StatusBarState.KEYGUARD. */
    private const val KEYGUARD = 1
    /** VivoKeyguardNotificationStateManage.mCurrentState: the count pill, the plain list, the stack. */
    private const val STATE_ICON = 0
    private const val STATE_NORMAL = 1
    private const val STATE_STACK = 3
    /** vivo's reason when its lock screen list goes off with the lock screen: no state the lock screen showed. */
    private const val FEATURE_OFF = "feature disabled"
    private const val REASON = "zeroxware_cover_sheet"

    // vivo's keyguard views (the plugin's ids, but for the status bar header and the host: SystemUI's).
    private const val HOST = "vivo_keyguard_host_container"
    private const val TIME = "time_container"
    private const val WIDGETS = "vivo_keyguard_widget_blur_container"
    private const val TOOLS = "tools_view"
    private const val LEFT_TOOL = "left_blur_view"
    private const val RIGHT_TOOL = "right_blur_view"
    /** vivo's pull for its lock screen to go up (the plugin's dimen), and a stand-in if it has none. */
    private const val PULL = "vivo_keyguard_view_unlock_distance_threshold"
    private const val PULL_PX = 150f
    /** vivo's quick fling on its lock screen, px/s. */
    private const val FLING_PX_S = 5000f
    private const val LIFT_BACK_MS = 380L
    private const val BOTTOM_INFO = "bottom_info_container"
    /** The widgets' glass in their container: the container, its group, a widget's frame, its glass. */
    private const val WIDGET_DEPTH = 3
    private const val CARRIER = "keyguard_carrier_container"
    private val NAMES = setOf(HOST, TIME, WIDGETS, TOOLS, LEFT_TOOL, RIGHT_TOOL, BOTTOM_INFO, CARRIER)

    private val main = Handler(Looper.getMainLooper())
    /** vivo's lock screen list state as it was last; -1 until vivo sets one. */
    @Volatile private var lastState = -1
    private var loader: ClassLoader? = null
    private var stateManage: Class<*>? = null
    private var currentState: Field? = null
    private var forceSwitch: Method? = null

    /** The sheet is on in this look. */
    var active = false
        private set

    private var panel: WeakReference<View>? = null
    private var stack: WeakReference<View>? = null
    /** The list told it stands on the lock screen ([lockList]). */
    private var lockedList: WeakReference<View>? = null
    private var restoring = false
    /** VivoNotificationStackScrollLayoutController.initScrollStrategy: vivo picks the list's pull strategy anew. */
    private var initStrategy: Method? = null
    /** The thread inside vivo's count pill layout or its report of the stack's place to the keyguard ([install]), null outside them. */
    @Volatile private var counting: Thread? = null
    private val views = HashMap<String, WeakReference<View>>()
    private var clockMirror: WeakReference<Mirror>? = null
    private var widgetMirror: WeakReference<Mirror>? = null
    private var bottomMirror: WeakReference<Mirror>? = null
    /** Only the widgets are drawn, under the landscape sheet's clock ([aside]). */
    private var aside = false
    private val position = FloatArray(2)

    private var torch: Torch? = null
    private var torchOn = false
    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == torch?.id) torchOn = enabled
        }
    }
    private var pressed = 0
    /** The button held under the finger has acted (a long press) and does nothing more on this touch. */
    private var pressFired = false
    private var liftAnimator: ValueAnimator? = null
    private var pressHost: WeakReference<View>? = null
    private val pressDone = Runnable {
        val side = pressed
        pressed = 0
        val host = pressHost?.get() ?: return@Runnable
        if (side == 0) return@Runnable
        pressFired = true
        host.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        act(host.context, side)
    }

    /**
     * Follows vivo's lock screen list state: the sheet starts in the last one the lock screen
     * showed, and while the sheet shows, the list's top padding follows each change (vivo sets it
     * only over the lock screen itself).
     */
    fun install(loader: ClassLoader) {
        this.loader = loader
        runCatching {
            val type = HookDiagnostics.findClass(STATE_MANAGE, false, loader)
            val field = type.getDeclaredField("mCurrentState").apply { isAccessible = true }
            stateManage = type
            currentState = field
            val force = type.diagnosticMethod("forceSwitchState", Int::class.javaPrimitiveType, String::class.java,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            forceSwitch = force
            HookBridge.hookMethod(type.diagnosticMethod("updateNotificationDisplayStyle", String::class.java, Boolean::class.javaPrimitiveType), object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    if (restoring || param.args[0] == FEATURE_OFF) return
                    val state = field.getInt(param.thisObject)
                    if (state !in STATE_ICON..STATE_STACK) return
                    lastState = state
                    val animate = param.args[1] as? Boolean ?: false
                    if (Looper.myLooper() === Looper.getMainLooper()) pad(animate) else main.post { pad(animate) }
                }
            })
            // vivo puts its lock screen list back to the setting's look (screen turning off, AOD to
            // keyguard, secure change) through forceSwitchState, which does nothing visible when the
            // state is already that one (closing the sheet set it, as "feature disabled"): the sheet
            // takes it all the same, or it would open in a look the lock screen no longer has.
            HookBridge.hookMethod(force, object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    val reason = param.args[1] as? String
                    if (restoring || reason == FEATURE_OFF || reason == REASON) return
                    val state = param.args[0] as? Int ?: return
                    if (state in STATE_ICON..STATE_STACK) lastState = state
                }
            })
        }.onFailure { HookDiagnostics.event(TAG, "NOT_FOUND", "lock screen list state", it) }
        runCatching {
            val type = HookDiagnostics.findClass(STACK, false, loader)
            val measured = View::class.java.getDeclaredMethod("setMeasuredDimension", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            // Over the lock screen vivo measures the list down to the top of its buttons (the expanded
            // list: to its collapse button); the stack and the pill stand at that bottom.
            HookBridge.hookMethod(type.diagnosticMethod("onMeasure", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType), object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    val list = param.thisObject as? View ?: return
                    if (!active || lockedList?.get() !== list) return
                    val height = stackHeight() ?: return
                    parked = height
                    if (height in 1 until list.measuredHeight) measured.invoke(list, list.measuredWidth, height)
                }
            })
        }.onFailure { HookDiagnostics.event(TAG, "NOT_FOUND", "lock screen list height", it) }
        runCatching {
            val type = HookDiagnostics.findClass(SHELF, false, loader)
            HookBridge.hookMethod(type.diagnosticMethod("updateAppearance"), object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    if (active) hideParked(param.thisObject as? View ?: return)
                }
            })
        }.onFailure { HookDiagnostics.event(TAG, "NOT_FOUND", "lock screen stack shelf", it) }
        runCatching {
            val type = HookDiagnostics.findClass(CENTRAL_SURFACES, false, loader)
            // The list's bottom over the lock screen: the plugin's fingerprint icon top while it shows
            // the icon, else its margin above the screen's bottom. The sheet is the lock screen after
            // an unlock, the icon gone: the stack stands down by the buttons, as there (over an unlocked
            // phone vivo may still count the icon as shown, after SystemUI starts, and the stack and
            // with it the clock and widgets stood higher).
            HookBridge.hookMethod(type.diagnosticMethod("getKeyguardBottomViewTop"), object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    if (!active || lockedList?.get() == null) return
                    bottom()?.let { param.result = it }
                }
            })
        }.onFailure { HookDiagnostics.event(TAG, "NOT_FOUND", "lock screen list bottom", it) }
        runCatching {
            val window = HookDiagnostics.findClass(WINDOW_STATE, false, loader)
            HookBridge.hookMethod(window.diagnosticMethod("isKeyguardShowingAndNotOccluded"), object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    if (counting === Thread.currentThread()) param.result = true
                }
            })
        }.onFailure { HookDiagnostics.event(TAG, "NOT_FOUND", "keyguard showing", it) }
        // vivo shows its count pill (the list folded) and tells the keyguard where the stack stands
        // (the keyguard moves its clock and widgets and hides its buttons for the expanded list) only
        // with the keyguard showing: over an unlocked phone the sheet's lock screen list answers yes
        // inside the pill's layout and the report's check, and only there.
        val keyguardShowing = object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                if (active && lockedList?.get() != null) counting = Thread.currentThread()
            }

            override fun afterSafe(param: MethodHookParam) {
                counting = null
            }
        }
        runCatching {
            val algorithm = HookDiagnostics.findClass(ALGORITHM, false, loader)
            HookBridge.hookMethod(algorithm.declaredMethods.first { it.name == "updateCountViewNum" && it.parameterTypes.size == 2 }, keyguardShowing)
        }.onFailure { HookDiagnostics.event(TAG, "NOT_FOUND", "lock screen count pill", it) }
        runCatching {
            val position = HookDiagnostics.findClass(POSITION, false, loader)
            // Its report (onFirstNotificationPositionChanged) is inlined on 17.1.13.26; its check is not.
            HookBridge.hookMethod(position.diagnosticMethod("shouldNotify"), keyguardShowing)
        }.onFailure { HookDiagnostics.event(TAG, "NOT_FOUND", "lock screen stack place", it) }
        runCatching {
            val controller = HookDiagnostics.findClass(STACK_CONTROLLER, false, loader)
            // vivo's lock screen list follows the finger (its follow strategy, `enable_notifi_follow_key`):
            // a pull moves the stack with the finger, lays the rows out on the way and lands in the
            // state the first row was pulled to (switchStateByUserMoveUp). It takes it only with the
            // keyguard showing; over an unlocked phone the list picks its state at the let-go by the
            // couple of rows laid out in the stack, so the plain and the expanded list end up in
            // different states after the same pull. The sheet's list follows the finger too.
            HookBridge.hookMethod(controller.diagnosticMethod("diffScreensOnDeviceEnableFollow"), object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    if (active && lockedList?.get() != null) param.result = true
                }
            })
            initStrategy = controller.diagnosticMethod("initScrollStrategy")
        }.onFailure { HookDiagnostics.event(TAG, "NOT_FOUND", "lock screen list follow", it) }
    }

    /** The lock screen list's bottom without the fingerprint icon, px from the screen's top; null when the plugin has no margin. */
    private fun bottom(): Int? {
        val host = view(HOST)?.takeIf { it.height > 0 } ?: return null
        val margin = pluginDimen(BOTTOM_MARGIN) ?: return null
        return host.height - margin.toInt()
    }

    /** The plugin's resources [dimenIds] are for, and the ids of its dimens by name (0 for none). */
    @Volatile private var dimenRes: WeakReference<Resources>? = null
    private val dimenIds = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * The keyguard plugin's dimen [name], px; null when it has none. Its id is looked up once for
     * the plugin's resources: by name it is a string search through the whole package, and vivo
     * asks for the stack's bottom ([bottom]) many times a frame while the stack follows the finger
     * (a third of SystemUI's main thread on that pull).
     */
    private fun pluginDimen(name: String): Float? {
        val plugin = view(TIME)?.resources ?: return null
        if (dimenRes?.get() !== plugin) {
            dimenIds.clear()
            dimenRes = WeakReference(plugin)
        }
        val id = dimenIds.getOrPut(name) { plugin.getIdentifier(name, "dimen", PLUGIN) }
        if (id == 0) return null
        return runCatching { plugin.getDimension(id) }.getOrNull()
    }

    /** The list's height over vivo's lock screen, px; null when vivo gives none. */
    private fun stackHeight(): Int? = runCatching {
        val controller = stackController() ?: return null
        val method = stackHeightMethod?.takeIf { it.declaringClass.isInstance(controller) }
            ?: controller.javaClass.getMethod("getStackHeightAndShelfPositionInKeyguard").also { stackHeightMethod = it }
        method.invoke(controller) as Int
    }.getOrNull()

    /** VivoNotificationStackScrollLayoutController.getStackHeightAndShelfPositionInKeyguard, asked on every measure of the list. */
    @Volatile private var stackHeightMethod: Method? = null
    @Volatile private var stackControllerRef: WeakReference<Any>? = null

    /** vivo's list controller, a SystemUI singleton: found once, not on every measure. */
    private fun stackController(): Any? =
        stackControllerRef?.get() ?: CoverSheet.dependency(STACK_CONTROLLER)?.also { stackControllerRef = WeakReference(it) }

    fun on(): Boolean = SettingCache.on(SETTING)

    /** The lock screen list's height at its last measure ([install]): vivo parks its hidden shelf there. */
    @Volatile private var parked = 0
    private var viewStateMethod: Method? = null
    private var targetField: Field? = null
    /** The shelf's place was not to be read: the sheet leaves it to vivo (reported once). */
    private var shelfUnknown = false

    /**
     * vivo's [shelf], the stack's "N and more from" line (`NotificationShelf`), waits hidden at the
     * stack's bottom (`getStackHeightAndShelfPositionInKeyguard`), right on the charging line, and
     * the list does not clip it there (`clipChildren` false). With few rows under the first plain
     * notification vivo leaves it to the shade's own check, which lets it show at that place, opaque,
     * its old text on it: for a moment while a card is dismissed, or until the next layout after an
     * unlock. Right after vivo shows or hides it (`updateAppearance`) the sheet
     * keeps it hidden while it is bound there; on its way to its place in the stack it shows as
     * vivo has it. Not before the draw: vivo lays the list out in a pre-draw listener of its own,
     * after the sheet's.
     */
    private fun hideParked(shelf: View) {
        if (shelfUnknown || shelf.visibility != View.VISIBLE) return
        val list = lockedList?.get()?.takeIf { shelf.parent === it } ?: return
        runCatching {
            val state = (viewStateMethod ?: shelf.javaClass.getMethod("getViewState").also { viewStateMethod = it }).invoke(shelf) ?: return
            val target = targetField ?: generateSequence<Class<*>>(state.javaClass) { it.superclass }
                .firstNotNullOf { type -> runCatching { type.getDeclaredField("mYTranslation") }.getOrNull() }
                .apply { isAccessible = true }.also { targetField = it }
            val bottom = parked.takeIf { it > 0 } ?: list.height
            if (bottom > 0 && target.getFloat(state) >= bottom - 0.5f) shelf.visibility = View.INVISIBLE
        }.onFailure {
            shelfUnknown = true
            HookDiagnostics.event(TAG, "NOT_FOUND", "lock screen stack shelf", it)
        }
    }

    /**
     * The sheet comes in this look: finds vivo's keyguard views in [panelView], puts the copies into
     * [holderView] around it and turns [list] into the lock screen's. False when the keyguard is not
     * there: the sheet is its own then.
     */
    fun prepare(panelView: View, holderView: ViewGroup, list: ViewGroup?): Boolean {
        if (list == null || !find(panelView)) {
            HookDiagnostics.event(TAG, "NOT_FOUND", "keyguard views or list")
            return false
        }
        panel = WeakReference(panelView)
        stack = WeakReference(list)
        val context = holderView.context
        val full = { FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT) }
        val clock = clockMirror?.get() ?: Mirror(context).also { it.layoutParams = full(); clockMirror = WeakReference(it) }
        val widgets = widgetMirror?.get() ?: Mirror(context).also { it.layoutParams = full(); widgetMirror = WeakReference(it) }
        val bottom = bottomMirror?.get() ?: Mirror(context).also { it.layoutParams = full(); bottomMirror = WeakReference(it) }
        val host = view(HOST)
        clock.set(panelView, host, listOfNotNull(view(TIME)))
        widgets.set(panelView, host, listOfNotNull(view(WIDGETS)))
        bottom.set(panelView, host, listOfNotNull(view(TOOLS), view(BOTTOM_INFO)))
        // Under the panel the clock and the widgets (the rows go over them), above it the buttons.
        below(holderView, clock, panelView)
        below(holderView, widgets, panelView)
        above(holderView, bottom, panelView)
        // The charging line was never laid out under the gone host.
        view(BOTTOM_INFO)?.let { relayout(it, force = true) }
        for (view in arrayOf(clock, widgets, bottom)) view.visibility = View.VISIBLE
        active = true
        parked = 0
        val locked = lockList(list)
        runCatching {
            val light = torch ?: Torch(context).also { torch = it }
            light.listen(torchCallback, main)
        }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "torch state", it) }
        ClearAllButton.sheet(true)
        HookDiagnostics.applied(TAG, "lock screen look: widgets=${view(WIDGETS) != null} tools=${view(TOOLS) != null} " +
            "clock=${view(TIME) != null} list=$locked state=${state()} switching=${switching()} padding=${listPadding()} height=${stackHeight()} bottom=${bottom()}")
        return true
    }

    /**
     * vivo's lock screen widgets for the landscape sheet with its clock to one side
     * ([CoverSheet.LANDSCAPE]): where they lie in their container, px, or null when none is shown.
     * vivo lays them out upright only, as the lock screen stands, in a container with room for
     * more rows than it holds: the sheet places them by the widgets themselves.
     */
    fun widgets(panelView: View): RectF? {
        if (active || !find(panelView)) return null
        val source = view(WIDGETS)?.takeIf { it.width > 0 && it.height > 0 && it.visibility == View.VISIBLE } ?: return null
        // Hidden through a parent or by alpha the copy draws nothing: no room is kept for it.
        if (Mirror.alphaBelow(source, view(HOST), panelView) <= 0f) return null
        // Changed since the lock screen showed last, they wait for a layout the gone host never gives ([beforeDraw]).
        if (source.isAttachedToWindow && source.isLayoutRequested) relayout(source, force = false)
        val bounds = RectF()
        union(source as? ViewGroup ?: return null, 0f, 0f, WIDGET_DEPTH, bounds)
        return bounds.takeUnless { it.isEmpty }
    }

    /**
     * Adds the shown views [depth] levels under [group] (or the ones without children above
     * that) to [out], in [group]'s coordinates moved by ([x], [y]).
     */
    private fun union(group: ViewGroup, x: Float, y: Float, depth: Int, out: RectF) {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child.visibility != View.VISIBLE || child.width <= 0 || child.height <= 0) continue
            val left = x + child.left - group.scrollX
            val top = y + child.top - group.scrollY
            if (depth <= 1 || child !is ViewGroup || child.childCount == 0) out.union(left, top, left + child.width, top + child.height)
            else union(child, left, top, depth - 1, out)
        }
    }

    /**
     * Draws the widgets ([widgets]: [bounds] in their container) under the landscape sheet's
     * clock: their top middle at ([x], [top]) in [holderView], [fit] of their size. False when
     * there are none.
     */
    fun aside(panelView: View, holderView: ViewGroup, x: Float, top: Float, fit: Float, bounds: RectF): Boolean {
        if (active || !find(panelView)) return false
        val source = view(WIDGETS)?.takeIf { it.width > 0 && it.height > 0 && it.visibility == View.VISIBLE } ?: run {
            HookDiagnostics.event(TAG, "NOT_FOUND", "widgets beside the list")
            return false
        }
        panel = WeakReference(panelView)
        val mirror = widgetMirror?.get() ?: Mirror(holderView.context).also {
            it.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            widgetMirror = WeakReference(it)
        }
        mirror.set(panelView, view(HOST), listOf(source))
        mirror.anchor(x, top, fit, bounds)
        below(holderView, mirror, panelView)
        mirror.visibility = View.VISIBLE
        aside = true
        HookDiagnostics.applied(TAG, "widgets beside the list: $bounds in ${source.width}x${source.height} fit=$fit top=$top")
        return true
    }

    private fun mirrors(): Array<WeakReference<Mirror>?> = when {
        active -> arrayOf(clockMirror, widgetMirror, bottomMirror)
        aside -> arrayOf(widgetMirror)
        else -> emptyArray()
    }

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

    private fun manage(): Any? = runCatching { stateManage?.getMethod("getInstance")?.invoke(null) }.getOrNull()

    private fun state(): Int = runCatching { currentState?.getInt(manage()) ?: -1 }.getOrDefault(-1)

    /** Whether vivo switches the list's states by the user's pulls (its feature on, nothing holding it off). */
    private fun switching(): Boolean = runCatching { manage()?.let { it.javaClass.getMethod("isEnabled").invoke(it) as? Boolean } ?: false }.getOrDefault(false)

    /** The state vivo's lock screen list starts in by its setting (pill, stack or plain list). */
    private fun settingState(): Int = runCatching {
        val controller = CoverSheet.dependency(NOTIFICATION_CONTROLLER) ?: return STATE_NORMAL
        val field = controller.javaClass.getField("mKeyguardNotifSettingsValue")
        when (field.getInt(controller)) {
            0 -> STATE_ICON
            1 -> STATE_STACK
            else -> STATE_NORMAL
        }
    }.getOrDefault(STATE_NORMAL)

    /**
     * Tells [list] it stands on the lock screen and puts it into the state vivo's lock screen
     * showed last. vivo then lays it out as there; its pill and collapse button are the panel's.
     */
    private fun lockList(list: View): Boolean = runCatching {
        val set = list.javaClass.getMethod("setStatusBarState", Int::class.javaPrimitiveType)
        set.invoke(list, KEYGUARD)
        lockedList = WeakReference(list)
        strategy()
        // As vivo's state listener does after a state change: a pull on a card drags the whole stack
        // (vivo folds it into its pill), it does not open the card.
        expanding(list, false)
        val wanted = lastState.takeIf { it in STATE_ICON..STATE_STACK } ?: settingState()
        val manage = manage()
        if (manage != null && state() != wanted) forceSwitch?.invoke(manage, wanted, REASON, false, true)
        pad(false)
        list.requestLayout()
        true
    }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "lock screen list", it) }.getOrDefault(false)

    /** vivo picks the list's pull strategy again: following the finger while the sheet's list is the lock screen's. */
    private fun strategy() {
        val method = initStrategy ?: return
        runCatching { stackController()?.let { method.invoke(it) } }
            .onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "list pull strategy", it) }
    }

    /** The list is the shade's again ([barState]: SystemUI's own state; over the lock screen vivo has set it already). */
    private fun unlockList(barState: Int) {
        val list = lockedList?.get() ?: return
        lockedList = null
        strategy()
        if (barState < 0 || barState == KEYGUARD) return
        restoring = true
        runCatching {
            val onKeyguard = list.javaClass.getMethod("onKeyguard").invoke(list) as? Boolean ?: true
            if (onKeyguard) list.javaClass.getMethod("setStatusBarState", Int::class.javaPrimitiveType).invoke(list, barState)
        }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "shade list back", it) }
        expanding(list, true)
        list.requestLayout()
        restoring = false
    }

    /** vivo's count pill stays over the shade list otherwise: vivo lays it out only over the lock screen. */
    private fun hidePill() {
        val panelView = panel?.get() ?: return
        val pill = CoverSheet.find(panelView, PILL)?.takeIf { it.visibility == View.VISIBLE } ?: return
        runCatching {
            pill.javaClass.getMethod("setNumberViewVisibility", Int::class.javaPrimitiveType, String::class.java)
                .invoke(pill, View.GONE, "stack scroll gone")
        }.onFailure {
            pill.visibility = View.GONE
            HookDiagnostics.event(TAG, "NOT_APPLIED", "count pill hidden", it)
        }
    }

    private fun expanding(list: View, on: Boolean) {
        runCatching { list.javaClass.getMethod("setExpandingEnabled", Boolean::class.javaPrimitiveType).invoke(list, on) }
            .onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "card pull", it) }
    }

    /**
     * The list's top padding as on vivo's lock screen: below the widgets, the expanded list's own,
     * the pull of the list added ([SheetList]); null when vivo has none.
     */
    fun listPadding(): Float? = runCatching {
        val coordinator = CoverSheet.dependency(COORDINATOR) ?: return null
        val padding = coordinator.javaClass.getMethod("getTopPadding", Boolean::class.javaPrimitiveType).invoke(coordinator, false) as Int
        padding.toFloat().takeIf { it > 0f }
    }.getOrNull()

    /** vivo's list takes the lock screen padding of its new state. */
    private fun pad(animate: Boolean) {
        if (!active) return
        val list = lockedList?.get() ?: return
        runCatching {
            list.javaClass.getMethod("updateTopPadding", Float::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).invoke(list, 0f, animate)
        }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "list padding", it) }
    }

    /** [view]'s place in [root] by layout alone into [position]; false when [root] does not hold it. */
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

    /** Places the copies for the sheet [offset] px from its place (above the screen while it comes down), [fade] of it left as vivo goes to its control center. */
    fun apply(panelView: View, offset: Float, fade: Float) {
        for (ref in mirrors()) {
            val mirror = ref?.get() ?: continue
            mirror.translationY = offset
            mirror.translationX = panelView.translationX
            mirror.scaleX = panelView.scaleX
            mirror.scaleY = panelView.scaleY
            mirror.pivotX = panelView.pivotX
            mirror.pivotY = panelView.pivotY - offset
            val shown = if (fade > 0.02f) View.VISIBLE else View.INVISIBLE
            if (mirror.visibility != shown) mirror.visibility = shown
            mirror.alpha = fade
        }
    }

    /**
     * Before every draw of the shade window: a copy is drawn again when its view changed or moved,
     * and a view that asked for a layout (its window lays out nothing under the gone host) is laid
     * out in place.
     */
    fun beforeDraw() {
        for (ref in mirrors()) {
            val mirror = ref?.get() ?: continue
            var changed = mirror.moved()
            for (source in mirror.sources) {
                val view = source.get() ?: continue
                if (!view.isAttachedToWindow) continue
                if (view.isLayoutRequested) {
                    relayout(view, force = false)
                    changed = true
                }
                if (view.isDirty) changed = true
            }
            if (changed) mirror.invalidate()
        }
    }

    private fun relayout(view: View, force: Boolean) {
        val parent = view.parent as? View ?: return
        if (force) {
            fun mark(v: View) {
                v.forceLayout()
                if (v is ViewGroup) for (i in 0 until v.childCount) mark(v.getChildAt(i))
            }
            mark(view)
        }
        if (views[BOTTOM_INFO]?.get() === view) {
            // The charging line in the middle of the screen, measured as its parent does (wrap_content):
            // vivo's container keeps itself between the buttons (BottomInfoContainer.onMeasure). Held
            // to its old width, a longer text came out cut, its percent too ("slow charging").
            view.measure(View.MeasureSpec.makeMeasureSpec(parent.width, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val left = (parent.width - view.measuredWidth) / 2
            view.layout(left, view.top, left + view.measuredWidth, view.top + view.measuredHeight)
        } else {
            view.measure(View.MeasureSpec.makeMeasureSpec(view.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(view.height, View.MeasureSpec.EXACTLY))
            view.layout(view.left, view.top, view.right, view.bottom)
        }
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
            if (Mirror.alphaBelow(button, view(HOST), panelView) <= 0f || !place(button, panelView)) continue
            val left = at[0] + position[0] - pad
            val top = at[1] + position[1] - pad
            if (x >= left && x <= left + button.width + 2 * pad && y >= top && y <= top + button.height + 2 * pad) return side
        }
        return 0
    }

    /** [clockAt]: the lock screen clock's time (it opens the clock) or its date (the calendar). */
    const val TAP_TIME = 1
    const val TAP_DATE = 2
    /** Parts of the clock fainter than this are not there for a tap. */
    private const val TAP_ALPHA = 0.05f
    private val tapRect = RectF()
    private val timeArea = RectF()
    private val dateArea = RectF()
    /** The clock style's date was not to be found: dates go by their words (reported once). */
    private var styleUnknown = false

    /**
     * What the copy of vivo's lock screen clock shows at the raw point, [pad] px around it:
     * [TAP_TIME], [TAP_DATE] or 0. The lock screen's anime clock ([LockClockView]) has its date
     * above the girls. vivo's own clock styles name their date (`TimeComponent.getDateContainer`
     * of `KeyguardOsView.currentComponent`; with the expanded list, the date at the top right);
     * whatever else the style draws is the time.
     */
    fun clockAt(x: Float, y: Float, pad: Float): Int {
        if (!active) return 0
        val mirror = clockMirror?.get()?.takeIf { it.visibility == View.VISIBLE && it.alpha > 0.5f } ?: return 0
        val panelView = panel?.get() ?: return 0
        val container = view(TIME) as? ViewGroup ?: return 0
        if (!container.isAttachedToWindow || Mirror.alphaBelow(container, view(HOST), panelView) <= TAP_ALPHA) return 0
        fun RectF.near() = !isEmpty && x >= left - pad && x <= right + pad && y >= top - pad && y <= bottom + pad
        for (i in 0 until container.childCount) {
            val anime = container.getChildAt(i) as? LockClockView ?: continue
            if (anime.visibility != View.VISIBLE || anime.alpha <= TAP_ALPHA || !mirror.onScreen(anime, tapRect)) break
            // The girls stand in the middle of the full-width view.
            if (x < tapRect.left + tapRect.width() * 0.1f || x > tapRect.right - tapRect.width() * 0.1f) return 0
            val faceTop = tapRect.top + anime.dateHeight
            return when {
                anime.dateHeight > 0f && y >= tapRect.top - pad && y < faceTop -> TAP_DATE
                y >= faceTop - (if (anime.dateHeight > 0f) 0f else pad) && y < faceTop + anime.faceHeight + pad -> TAP_TIME
                else -> 0
            }
        }
        timeArea.setEmpty()
        dateArea.setEmpty()
        collect(container, dateContainer(container), false, mirror)
        return when {
            dateArea.near() -> TAP_DATE
            timeArea.near() -> TAP_TIME
            else -> 0
        }
    }

    /**
     * Adds what [view] draws on screen to the date area (under [date], or, with no [date] known, a
     * text with words in it) or to the time area. Hidden, faded out, clipped away (the anime clock
     * clips vivo's style to nothing) and empty views are not there.
     */
    private fun collect(view: View, date: View?, inDate: Boolean, mirror: Mirror) {
        if (view.visibility != View.VISIBLE || view.alpha <= TAP_ALPHA || view.width <= 0 || view.height <= 0) return
        if (view is LockClockView || view.clipBounds?.isEmpty == true) return
        val dated = inDate || view === date
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) collect(view.getChildAt(i), date, dated, mirror)
            return
        }
        if (view.javaClass == View::class.java && view.background == null) return
        if (!mirror.onScreen(view, tapRect)) return
        val words = date == null && view is TextView && view.text?.any(Char::isLetter) == true
        (if (dated || words) dateArea else timeArea).union(tapRect)
    }

    /** The date of vivo's clock style now on the lock screen: its `KeyguardOsView` holds the style. */
    private fun dateContainer(container: View): View? {
        val found = runCatching {
            var at = container.parent as? View
            while (at != null) {
                val field = generateSequence<Class<*>>(at.javaClass) { it.superclass }
                    .firstNotNullOfOrNull { type -> runCatching { type.getDeclaredField("currentComponent") }.getOrNull() }
                if (field != null) {
                    val component = field.apply { isAccessible = true }.get(at) ?: return@runCatching null
                    return@runCatching component.javaClass.getMethod("getDateContainer").invoke(component) as? View
                }
                at = at.parent as? View
            }
            error("no clock style above ${container.javaClass.name}")
        }
        found.exceptionOrNull()?.let {
            if (!styleUnknown) HookDiagnostics.event(TAG, "NOT_FOUND", "lock screen clock date", it)
            styleUnknown = true
        }
        return found.getOrNull()
    }

    /** A press on a button: held for a long press, it does what vivo's lock screen does with it. */
    fun press(side: Int, host: View) {
        cancelPress()
        pressFired = false
        pressed = side
        pressHost = WeakReference(host)
        host.postDelayed(pressDone, android.view.ViewConfiguration.getLongPressTimeout().toLong())
    }

    fun cancelPress() {
        pressed = 0
        pressHost?.get()?.removeCallbacks(pressDone)
    }

    /**
     * Whether the button on [side] starts an app (the camera; vivo's `isStartActivity`): pulled up,
     * the lock screen goes up with the finger and the app comes on a long enough pull. The torch's
     * button goes up alone ([lift]).
     */
    fun startsApp(side: Int): Boolean =
        runCatching { toolInfo(side)?.let { it.javaClass.getMethod("isStartActivity").invoke(it) as? Boolean } }.getOrNull() ?: true

    /**
     * vivo's pull for the lock screen to go up (`vivo_keyguard_view_unlock_distance_threshold` of
     * the plugin), px: an app button opens its app past it, the torch's button acts past its half.
     */
    fun pullDistance(): Float = pluginDimen(PULL) ?: PULL_PX

    /**
     * The button on [side] follows the finger up by [dy] px (this move's step), as vivo's quick tool
     * does (`QuickToolTouchController.onTouchMove`): up it gets slower the higher it is, never
     * below its place nor higher than one and a half times its height over the bar's top.
     */
    fun lift(side: Int, dy: Float) {
        val button = view(if (side == 1) LEFT_TOOL else RIGHT_TOOL) ?: return
        liftAnimator?.cancel()
        var step = dy
        if (step < 0f) step *= 0.95f / (abs(button.translationY) / 25f + 1f) + 0.05f
        val room = (button.top - (button.height * 0.2f).toInt()).takeIf { it > 0 } ?: button.top
        val highest = if (room > 0) -1.5f * room else -3f * button.height
        button.translationY = (button.translationY + step).coerceIn(highest, 0f)
        bottomMirror?.get()?.invalidate()
    }

    /**
     * The finger left the button on [side] after a pull of [pulled] px (up negative) at [speed]
     * px/s: the button springs back (vivo's spring, damping 0.7 and stiffness 650), and the torch
     * and the like act if the pull went up past half vivo's pull or was quick, as vivo's
     * `startUpSpecialApp` does. True when the button acted.
     */
    fun release(side: Int, pulled: Float, speed: Float, context: Context): Boolean {
        cancelPress()
        view(if (side == 1) LEFT_TOOL else RIGHT_TOOL)?.let { button ->
            val from = button.translationY
            if (from != 0f) {
                liftAnimator?.cancel()
                liftAnimator = ValueAnimator.ofFloat(from, 0f).apply {
                    duration = LIFT_BACK_MS
                    interpolator = OvershootInterpolator(1.1f)
                    addUpdateListener {
                        button.translationY = it.animatedValue as Float
                        bottomMirror?.get()?.invalidate()
                    }
                    start()
                }
            }
        }
        if (pressFired || pulled >= 0f || startsApp(side)) return false
        if (abs(speed) < FLING_PX_S && abs(pulled) <= pullDistance() / 2f) return false
        pressHost?.get()?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        act(context, side)
        return true
    }

    /** The finger pulled an app button up past vivo's pull: its app comes, as on the lock screen. */
    fun open(side: Int, context: Context) {
        cancelPress()
        if (!pressFired) act(context, side)
    }

    private fun toolInfo(side: Int): Any? {
        val tools = view(TOOLS) ?: return null
        return runCatching { tools.javaClass.getMethod(if (side == 1) "getLeftQuickToolInfo" else "getRightQuickToolInfo").invoke(tools) }
            .onFailure { HookDiagnostics.event(TAG, "NOT_FOUND", "quick tool info", it) }.getOrNull()
    }

    /** The torch on or off, the camera, or the app vivo's button starts. */
    private fun act(context: Context, side: Int) {
        val info = toolInfo(side) ?: return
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

    /** The sheet is gone: the copies are hidden, the list is the shade's again ([barState]: SystemUI's state). */
    fun reset(barState: Int) {
        if (aside) {
            aside = false
            widgetMirror?.get()?.visibility = View.GONE
        }
        if (!active) return
        active = false
        cancelPress()
        liftAnimator?.cancel()
        for (name in arrayOf(LEFT_TOOL, RIGHT_TOOL)) view(name)?.translationY = 0f
        unlockList(barState)
        if (barState >= 0 && barState != KEYGUARD) hidePill()
        for (ref in arrayOf(clockMirror, widgetMirror, bottomMirror)) ref?.get()?.visibility = View.GONE
        runCatching { torch?.stopListening(torchCallback) }
        ClearAllButton.sheet(false)
    }

    /**
     * Draws vivo's views where they are laid out in the panel ([sources]), moved and faded as they
     * and their parents below the keyguard's gone host are: their window draws none of them.
     */
    private class Mirror(context: Context) : View(context) {
        val sources = ArrayList<WeakReference<View>>(2)
        private var root: WeakReference<View>? = null
        private var host: WeakReference<View>? = null
        private val at = FloatArray(2)
        private var stamp = 0
        /** Drawn with the top middle of [focus] here, [fit] of its size, in place of where vivo lays it out ([anchor]); NaN: where vivo has it. */
        private var anchorX = Float.NaN
        private var anchorY = 0f
        private var fit = 1f
        private val focus = RectF()

        init {
            CoverSheet.keepColors(this)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        /** vivo's glass in the copies is drawn past alpha anyway: no layer for the view's. */
        override fun hasOverlappingRendering() = false

        fun set(panel: View, host: View?, views: List<View>) {
            root = WeakReference(panel)
            this.host = host?.let(::WeakReference)
            sources.clear()
            views.mapTo(sources, ::WeakReference)
            stamp = 0
            anchorX = Float.NaN
            invalidate()
        }

        /**
         * The source is drawn with the top middle of [part] (in the source) at ([x], [y]), [fit]
         * of its size, whatever vivo's own place and moves.
         */
        fun anchor(x: Float, y: Float, fit: Float, part: RectF) {
            anchorX = x
            anchorY = y
            this.fit = fit
            focus.set(part)
            invalidate()
        }

        private val placed = FloatArray(2)
        private val screen = IntArray(2)

        /**
         * Where this copy draws [target] (a source or a view under one) on screen, into [out], as
         * [onDraw] places it; false when [target] is not drawn here.
         */
        fun onScreen(target: View, out: RectF): Boolean {
            if (!anchorX.isNaN()) return false
            val panel = root?.get() ?: return false
            val stop = host?.get()
            out.set(0f, 0f, target.width.toFloat(), target.height.toFloat())
            var at = target
            while (sources.none { it.get() === at }) {
                if (!at.matrix.isIdentity) at.matrix.mapRect(out)
                out.offset(at.left.toFloat(), at.top.toFloat())
                val parent = at.parent as? View ?: return false
                if (parent === stop || parent === panel) return false
                out.offset(-parent.scrollX.toFloat(), -parent.scrollY.toFloat())
                at = parent
            }
            if (!at.matrix.isIdentity) at.matrix.mapRect(out)
            if (!offset(at, panel, placed)) return false
            var dx = 0f
            var dy = 0f
            var parent = at.parent as? View
            while (parent != null && parent !== stop && parent !== panel) {
                dx += parent.translationX
                dy += parent.translationY
                parent = parent.parent as? View
            }
            getLocationOnScreen(screen)
            out.offset(screen[0] + placed[0] + panel.left - left + dx, screen[1] + placed[1] + panel.top - top + dy)
            return true
        }

        /** Whether a source or a parent of it moved, faded or showed since the last call. */
        fun moved(): Boolean {
            var hash = 17
            val stop = host?.get()
            for (ref in sources) {
                var view: View? = ref.get()
                while (view != null && view !== stop && view !== root?.get()) {
                    hash = 31 * hash + view.visibility
                    hash = 31 * hash + view.alpha.toBits()
                    hash = 31 * hash + view.translationX.toBits()
                    hash = 31 * hash + view.translationY.toBits()
                    hash = 31 * hash + view.scaleX.toBits()
                    hash = 31 * hash + view.scaleY.toBits()
                    hash = 31 * hash + view.left + 7 * view.top
                    view = view.parent as? View
                }
            }
            if (hash == stamp) return false
            stamp = hash
            return true
        }

        override fun onDraw(canvas: Canvas) {
            val panel = root?.get() ?: return
            val stop = host?.get()
            for (ref in sources) {
                val view = ref.get() ?: continue
                if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) continue
                val alpha = alphaBelow(view, stop, panel)
                if (alpha <= 0f || !offset(view, panel, at)) continue
                var dx = 0f
                var dy = 0f
                var parent = view.parent as? View
                while (parent != null && parent !== stop && parent !== panel) {
                    dx += parent.translationX
                    dy += parent.translationY
                    parent = parent.parent as? View
                }
                val saved = canvas.save()
                if (anchorX.isNaN()) {
                    canvas.translate(at[0] + panel.left - left + dx, at[1] + panel.top - top + dy)
                    canvas.concat(view.matrix)
                } else {
                    canvas.translate(anchorX - focus.centerX() * fit, anchorY - focus.top * fit)
                    canvas.scale(fit, fit)
                }
                if (alpha < 1f) canvas.saveLayerAlpha(0f, 0f, view.width.toFloat(), view.height.toFloat(), (255 * alpha).toInt())
                view.draw(canvas)
                canvas.restoreToCount(saved)
            }
        }

        companion object {
            /** [view]'s alpha with its parents' below [stop] (the gone host) and [panel]; 0 when one of them is hidden. */
            fun alphaBelow(view: View, stop: View?, panel: View): Float {
                var alpha = 1f
                var at: View? = view
                while (at != null && at !== stop && at !== panel) {
                    if (at.visibility != VISIBLE) return 0f
                    alpha *= at.alpha
                    at = at.parent as? View
                }
                return alpha
            }
        }
    }
}
