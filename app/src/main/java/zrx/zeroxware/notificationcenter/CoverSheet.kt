package zrx.zeroxware.notificationcenter

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.text.format.DateFormat
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.VelocityTracker
import android.view.ViewGroup
import android.widget.FrameLayout
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import zrx.zeroxware.app.Keys
import zrx.zeroxware.app.TYPED_MAX
import zrx.zeroxware.app.int
import zrx.zeroxware.app.on
import zrx.zeroxware.app.row
import zrx.zeroxware.app.text
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.SettingCache
import zrx.zeroxware.core.diagnosticMethod
import zrx.zeroxware.glass.GlassStyleHook
import zrx.zeroxware.systemui.LockClockView

/**
 * The notification center as iOS 27's cover sheet: pulling down from the top over an unlocked
 * phone lowers the lock screen like a pane of glass. While it moves the whole pane is glass: the
 * app stays visible through it, bent at its edges, and its bottom edge follows the finger; the
 * date, a big clock (or the lock screen's anime clock, [ANIME]) and the notifications ride on the
 * pane. Once it is let go towards open the lock screen wallpaper comes in behind it, blurred
 * first and then into focus (not with [GLASS_ONLY]). Released, it settles open or flies back up
 * by distance and speed, and comes to rest at the bottom without passing it. A swipe up on the open
 * sheet that starts off the notifications (over the clock, below the list, near the bottom edge,
 * also under the gesture bars at the very edge, [Edge]) takes it back up under the finger, as does
 * one that runs past the end of the list; going up, as on iOS's cover sheet, the wallpaper stays where it
 * is (still coming in, it comes in fully), the glass comes over it and goes up over it with the
 * finger, and once the sheet is on its way out the wallpaper gives way to the screen beneath,
 * which comes back as after an unlock ([SheetExit], [UNLOCK]). Caught on its way up, the sheet
 * follows the finger again. The cards look as on the lock screen ([Cards]). The clock's size is a
 * setting ([CLOCK_SCALE]); a tap on the time opens vivo's clock, on the date its calendar. The
 * status bar's time stays on top of the sheet ([BarClock]).
 *
 * Swiping sideways to vivo's control center and back, the sheet goes with vivo's panel: it fades
 * and shrinks with it on the way out, slides in with it on the way back, and the holder's blur
 * under the control center follows the share of the screen the control center has.
 *
 * vivo's notification center is opened by a drag of only 40 dp (`mVivoMaxDragDistance`), after
 * which the panel is fully expanded and its blur fades in by a spring ([VivoPanelViewController.
 * updateBackgroundAlpha]). That is left as it is: the panel is open early, and what is shown of it
 * is up to the sheet. The sheet is the panel view (`notification_panel`) moved by its animation
 * matrix, a RenderNode transform of its own that vivo never writes (vivo moves the panel sideways
 * by translation when switching to the control center), plus views added to the panel holder (the
 * glass pane and the anime clock below the panel) and the wallpaper in a window of its own behind
 * the shade's, under the status bar ([wallWindow]). Below the sheet the shade shows
 * nothing: the holder's blur, shared with the control center, is scaled by the control center's
 * share of the screen (0 while it is not shown).
 *
 * The finger is vivo's own tracking (`mRawDownY` while down, `mCurrentRawY`). vivo's own pull of
 * its list with the finger (a soft spring chain) is stopped once the sheet opens: after a slow
 * pull the rows came flying up into place. An upward drag on
 * the open sheet reaches vivo as a falling drag height, which would collapse the panel after 80 dp
 * with the sheet still on screen: while the sheet is open such heights are kept at the maximum and
 * the sheet follows the finger instead; once it is up, the panel is collapsed at once
 * (`instantCollapse`, then `instanceCollapsePanelView`: `instantCollapse` leaves vivo's
 * `mVivoPanelShowing` set, and the next opening would then run vivo's exit animation instead of
 * its enter one, leaving the list invisible). A swipe up that starts off the notifications is
 * taken from vivo in the shade window's `dispatchTouchEvent` once it is past the touch slop (vivo
 * gets a cancel, as from a parent that intercepts) and followed by the sheet itself. When vivo
 * closes the panel on its own (home, back, a notification opened), its falling blur progress takes
 * the sheet up with it.
 */
internal object CoverSheet {
    const val SETTING = "zeroxware_cover_sheet"
    /** The sheet stays glass once it settles: no wallpaper fades in. */
    const val GLASS_ONLY = "zeroxware_cover_sheet_glass"
    /** The lock screen's anime clock on the sheet instead of the big clock. */
    const val ANIME = "zeroxware_cover_sheet_anime"
    /** Swiped away over its wallpaper, the sheet leaves as vivo's lock screen does after an unlock ([SheetExit]); on by default. */
    const val UNLOCK = "zeroxware_cover_sheet_unlock"
    /** Size of the sheet's clock (the big one or the anime one), percent; a bigger one moves the list down. */
    const val CLOCK_SCALE = "zeroxware_cover_sheet_clock_scale"
    const val CLOCK_SCALE_DEFAULT = 100
    val CLOCK_SCALES = 60..150
    val CLOCK_SCALES_TYPED = 10..TYPED_MAX

    private const val PANEL_CONTROLLER = "com.vivo.systemui.statusbar.phone.VivoPanelViewController"
    private const val PANEL_HOLDER = "com.vivo.systemui.statusbar.phone.VivoPanelViewHolder"
    private const val HOLDER_CONTROLLER = "com.vivo.systemui.statusbar.phone.VivoPanelViewHolderController"
    private const val HOLDER_STATE = "com.vivo.systemui.statusbar.phone.VivoPanelHolderState"
    private const val NOTIFICATION_PANEL = "com.android.systemui.shade.NotificationPanelViewController"
    private const val SHADE_WINDOW = "com.android.systemui.shade.NotificationShadeWindowView"
    /** The list's cards: notifications (ExpandableNotificationRow) and the player; swipes on these are the list's. */
    private val CARDS = arrayOf("NotificationRow", "MediaContainer")
    private const val HEADER_ID = "simple_header_container"
    private const val STACK_ID = "notification_stack_scroller"
    /** The status bar clock vivo flies into its header as the panel opens. */
    private const val FLYING_CLOCK_ID = "fake_bar_clock"
    private const val DEPENDENCY = "com.android.systemui.Dependency"
    private const val ACTIVITY_STARTER = "com.android.systemui.plugins.ActivityStarter"
    /** Holds the status bar's clock (`mClock`), the one vivo hides while its copy flies. */
    private const val SPLIT_STATUS_BAR = "com.vivo.systemui.splitQsStatusBar.VivoSplitQsStatusBarController"
    /** The Origin Island hides the status bar clock on its own (`mStatusBarHideForIsland`). */
    private const val ISLAND_POLICY = "com.vivo.systemui.statusbar.island.StatusIslandPolicy"
    private const val INPUT_MONITOR = "com.android.systemui.shared.system.InputMonitorCompat"
    private const val INPUT_LISTENER = "com.android.systemui.shared.system.InputChannelCompat\$InputEventListener"
    /** vivo's clock and calendar: a tap on the sheet's time and date opens them. */
    private const val CLOCK_APP = "com.android.BBKClock"
    private const val CALENDAR_APP = "com.bbk.calendar"

    /**
     * WindowManager.LayoutParams.TYPE_SYSTEM_ALERT: for SystemUI (which may add internal system
     * windows) the layer over apps, their keyboard and other apps' overlays, and under the status
     * bar, which stays on the sheet as on the lock screen (TYPE_STATUS_BAR_ADDITIONAL, right under
     * the shade, covered it).
     */
    @Suppress("DEPRECATION")
    private const val WALL_WINDOW = android.view.WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
    /** StatusBarState.SHADE: unlocked. */
    private const val SHADE = 0
    /** VivoPanelHolderState.mPanelViewState while vivo collapses the panel. */
    private const val VIVO_COLLAPSING = 2

    /** A finger starting below this (a swipe passed on from the launcher) counts as starting here. */
    private const val TOP_ZONE_DP = 48f
    /**
     * vivo's panel comes only past the touch slop, the finger already over the status bar's middle:
     * the pane's edge starts at the top of the screen all the same and catches up with the finger
     * over this many times that way ([edge]).
     */
    private const val CATCH_UP = 3f
    /** Rounding of the sheet's bottom corners, close to the display's. */
    private const val CORNER_DP = 44f
    /** The glass pane reaches this share of the screen above it: its top edge and corners never come into view. */
    private const val PANE_ABOVE_SHARE = 0.06f
    /** Release: past this share of the screen (or flung down) the sheet opens. */
    private const val OPEN_SHARE = 0.28f
    private const val CLOSE_SHARE = 0.78f
    /** Release speed that decides on its own, px/s. */
    private const val FLING_PX_S = 900f
    /** A pull from the lock screen look's button ([lockSwipe]): none yet, the button goes up, the sheet goes up, dropped. */
    private const val TOOL_PRESS = 0
    private const val TOOL_LIFT = 1
    private const val TOOL_SHEET = 2
    private const val TOOL_DROPPED = 3
    /** vivo's quick fling on its lock screen, px/s. */
    private const val TOOL_FLING_PX_S = 5000f
    /**
     * Spring: response and damping of the settle. Critically damped, and let go towards open no
     * faster than it can stop at the bottom ([settle]): a quick pull overshot by up to 2 % of the
     * screen, and the notifications were seen coming back up a few pixels at the end.
     */
    private const val RESPONSE_S = 0.42f
    private const val DAMPING = 1f
    /** Settled open once this close (px) to the bottom: the last step is never seen. */
    private const val SNAP_PX = 0.5f
    /** The sheet's clock at 100 % [CLOCK_SCALE]: date size and baseline, gap, time size, dp; digit height and date cap height in em. */
    private const val DATE_DP = 20f
    private const val DATE_BASELINE_DP = 60f
    private const val TIME_GAP_DP = 12f
    private const val TIME_DP = 98f
    private const val DIGIT_HEIGHT = 0.72f
    private const val DATE_CAP = 0.75f
    /** A tap this close to the time or the date (dp) opens the clock or the calendar. */
    private const val TAP_PAD_DP = 10f
    /**
     * Once the sheet is let go towards open the wallpaper comes in over this, s: for the first
     * [WALL_IN_SHARE] of it a blurred copy fades in over the glass, then it comes into focus.
     */
    private const val WALL_FADE_S = 0.4f
    private const val WALL_IN_SHARE = 0.5f
    /** Going up, the glass comes over the wallpaper (or, not yet fully in, the wallpaper gives way to it) over this, s. */
    private const val WALL_OUT_S = 0.25f
    /** On its way out the sheet's wallpaper gives way to the screen beneath this fast, s: the app's zoom ([SheetExit]) shows. */
    private const val WALL_GONE_S = 0.15f
    /** The anime clock: its top, and where the list starts below it, dp; room kept for its date. */
    private const val CLOCK_TOP_DP = 42f
    private const val LIST_TOP_DP = 160f
    /** The list's first row (a card, the player) starts here under a clock at 100 %, dp. */
    private const val FIRST_ROW_DP = 166f
    private const val CLOCK_DATE_DP = 26f
    /** Pushed up this far by the list, the clock has faded out, dp; a tap still finds it above half of that. */
    private const val CLOCK_GONE_DP = 110f
    /** A big clock moves the list down by at most this share of the panel. */
    private const val CLOCK_GROWTH_MOST = 0.35f
    /** vivo's titles come back this long after the sheet is gone, ms ([reset]). */
    private const val TITLES_BACK_MS = 400L
    /** A swipe up from this close to the bottom edge closes the sheet even over a notification, dp. */
    private const val BOTTOM_ZONE_DP = 64f
    /**
     * The bottom edge: windows over the shade's take touches there (vivo's gesture bar, gesture
     * apps' strips), so a swipe up from it is caught by an input monitor of the sheet's ([Edge]), dp.
     */
    private const val EDGE_DP = 32f
    /** The status bar clock is drawn over the sheet until vivo shows its own again, at most this long after the sheet, ms. */
    private const val BAR_CLOCK_BACK_MS = 600L
    /** The status bar's notification icons, which the lock screen's status bar has not. */
    private const val ICON_AREA = "notification_icon_area"
    /** vivo's lock screen list: its count pill and its collapse button, in the panel. */
    private val VIVO_BUTTONS = arrayOf("vivo_keyguard_notifi_number_view", "vivo_keyguard_fullshade_collapse")

    private enum class Phase { IDLE, OPEN_DRAG, OPEN, CLOSE_DRAG, SETTLE }

    private val installed = AtomicBoolean(false)
    private var loader: ClassLoader? = null
    private var controller: Any? = null
    private var fields: Fields? = null
    private var phase = Phase.IDLE
    /** Sheet position: 0 = above the screen, 1 = down. */
    private var s = 0f
    private var velocity = 0f
    private var target = 0f
    /** vivo's blur progress, the last value it applied. */
    private var vivoProgress = 0f
    private var anchor = 0f
    /** How far the finger was from [anchor] as the pull began, px; 0: the pane's edge is at the finger ([edge]). */
    private var pullFrom = 0f
    /** This pull has opened vivo's panel: it is kept open until the finger leaves ([install]). */
    private var pulledOpen = false
    private var lastFrame = 0L
    private val samples = ArrayDeque<Pair<Long, Float>>()
    /** The finger of a swipe the sheet took from vivo, raw y; NaN when there is none. */
    private var own = Float.NaN
    /** The gesture the sheet took stays away from vivo to its end, also once the sheet is gone meanwhile ([reset]). */
    private var swallow = false
    /** A touch on the open sheet that may become a swipe up for the sheet: where it went down. */
    private var swipeFrom: Pair<Float, Float>? = null
    /** That touch went down on the sheet's time or date: let go there, it opens the clock or the calendar. */
    private var tapOn: Tap? = null
    /** The down time of the last touch the shade window got: the edge monitor leaves that one to [swipe]. */
    private var windowDown = 0L

    private enum class Tap { CLOCK, DATE }

    /** The wallpaper's presence, 0..1 (linear in time; drawn eased, see [WALL_IN_SHARE]). */
    private var wall = 0f
    /** Going up with the wallpaper fully in: it stays where it is and [frost] brings the glass over it. */
    private var keepWall = false
    /** The glass over the kept wallpaper, 0..1. */
    private var frost = 0f
    /** The panel carries the sheet's animation matrix. */
    private var panelMoved = false
    /** How far the list, scrolled, pushes the clock up, px ([SheetList.lift]). */
    private var lift = 0f
    /** vivo went on to the control center: the sheet fades out with its panel, then is gone. */
    private var leaving = false
    /** The screen beneath was brought back for this way out ([SheetExit]); cleared when the sheet settles open again. */
    private var exitPlayed = false
    /** This sheet looks like the lock screen ([SheetLock]); decided as it comes. */
    private var lockLook = false
    /** A press on the lock screen look's torch or camera button ([lockSwipe]): where it went down, null for none. */
    private var toolFrom: Pair<Float, Float>? = null
    /** That button: 1 the left one, 2 the right one. */
    private var toolSide = 0
    /** Where the pull from it goes: [TOOL_PRESS] not yet, the button up, the sheet up, or nowhere. */
    private var toolPull = TOOL_PRESS
    private var toolLastY = 0f
    private var toolTracker: VelocityTracker? = null
    /** An app button was pulled far enough: the sheet goes away at the let-go whatever its speed. */
    private var forceClose = false
    private val vivoButtons = HashMap<String, WeakReference<View>>()

    /** vivo's own last holder blur (before the sheet scales it) and the holder it was set on. */
    private var bgValue = 0f
    private var bgType = 0
    private var bgHolder: WeakReference<Any>? = null
    private var bgMethod: Method? = null
    /** The control center's share the holder blur was last scaled by. */
    private var bgShare = 0f
    private var slidingAlpha: Method? = null
    private var slidingAsked = false

    private var panel: WeakReference<View>? = null
    private var wallView: WeakReference<Wall>? = null
    private var wallContext: Context? = null
    private var pane: WeakReference<Pane>? = null
    private var clockView: WeakReference<LockClockView>? = null
    private var qsCenter: WeakReference<View>? = null
    /** vivo's titles hidden while the sheet is on screen. */
    private val hidden = ArrayList<WeakReference<View>>(2)
    /** Counts the returns of vivo's titles: only the latest one shows them ([reset]). */
    private var titlesTurn = 0
    /**
     * vivo shows its titles again on its own, also with the sheet at rest (no frames of its own):
     * pulling the list brings its heading back. Hidden before every draw of the shade window while
     * the sheet is on.
     */
    private val titlesGuard = android.view.ViewTreeObserver.OnPreDrawListener {
        if (phase != Phase.IDLE) {
            panel?.get()?.let { hideVivoTitles(it, search = false) }
            SheetList.beforeDraw()
            if (lockLook) SheetLock.beforeDraw()
            liftClock()
        }
        true
    }
    private var guarded: WeakReference<View>? = null
    private var vivoHeader: WeakReference<View>? = null
    private var stack: WeakReference<ViewGroup>? = null
    private var flyingClock: WeakReference<View>? = null
    private val matrix = Matrix()
    private val NOTHING = Matrix().apply { setScale(0f, 0f) }

    private class Fields(
        val rawDown: Field, val currentRaw: Field, val barState: Field, val maxDrag: Field, val view: Field,
        val instantCollapse: Method, val holderInstance: Method?, val holderState: Field?,
        val resetVivo: Method?, val earlyEnter: Field?, val horizon: Field?,
        val needSpring: Field?, val springSystems: List<Field>, val expandAgain: Method?,
    )

    private val frame = Choreographer.FrameCallback { step(it) }

    fun install(loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        val vivoController = HookDiagnostics.findClass(PANEL_CONTROLLER, false, loader)
        // Before vivo applies the progress: the sheet is in place (and the holder blur held at 0)
        // in the very frame the panel starts to show.
        HookBridge.hookMethod(vivoController.diagnosticMethod("updateBackgroundAlpha", Float::class.javaPrimitiveType), object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val value = (param.args[0] as? Float) ?: return
                val changed = value != vivoProgress
                vivoProgress = value
                if (controller !== param.thisObject) attach(param.thisObject, loader)
                if (phase == Phase.IDLE) {
                    if (vivoProgress > 0f && SettingCache.on(SETTING)) begin()
                } else if (changed || phase != Phase.OPEN) {
                    // Open and at rest, the same value again changes nothing.
                    schedule()
                }
            }
        })
        HookBridge.hookMethod(vivoController.diagnosticMethod("updateDragHeight", Float::class.javaPrimitiveType), object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                if (phase == Phase.OPEN_DRAG) {
                    holdPull(param)
                    return
                }
                if (phase != Phase.OPEN && phase != Phase.CLOSE_DRAG && !(phase == Phase.SETTLE && target == 1f)) return
                val f = fields ?: return
                val owner = param.thisObject
                val wanted = param.args[0] as? Float ?: return
                val most = f.maxDrag.getFloat(owner)
                if (wanted >= most - 0.5f || f.rawDown.getFloat(owner) <= 0f) return
                // An upward drag on the open sheet: the sheet follows the finger, vivo stays open.
                if (phase != Phase.CLOSE_DRAG) {
                    val height = panel?.get()?.height?.toFloat() ?: 0f
                    phase = Phase.CLOSE_DRAG
                    // From where the sheet is now: no jump when it was still settling.
                    anchor = f.currentRaw.getFloat(owner) + (1f - s) * height
                    samples.clear()
                    schedule()
                }
                param.args[0] = most
            }
        })
        // vivo says when the panel is fully collapsed, also when it is hidden at once (no blur update then).
        runCatching {
            val state = HookDiagnostics.findClass(HOLDER_STATE, false, loader)
            HookBridge.hookMethod(state.diagnosticMethod("setPanelViewState", Int::class.javaPrimitiveType), object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    if (phase == Phase.IDLE) return
                    if (param.args[0] != 0) {
                        leaving = false
                        schedule()
                    } else if (panel?.get()?.let(::sliding) == true) {
                        // Let go towards the control center: vivo still fades its panel out.
                        leaving = true
                        schedule()
                    } else {
                        reset()
                    }
                }
            })
        }.onFailure { HookDiagnostics.event("CoverSheet", "NOT_FOUND", "panel state", it) }
        val holder = HookDiagnostics.findClass(PANEL_HOLDER, false, loader)
        val holderBg = holder.diagnosticMethod("updateHolderBg", Float::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        bgMethod = holderBg
        HookBridge.hookMethod(holderBg, object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val value = param.args[0] as? Float ?: return
                bgValue = value
                bgType = param.args[1] as? Int ?: 0
                if (bgHolder?.get() !== param.thisObject) bgHolder = WeakReference(param.thisObject)
                if (phase == Phase.IDLE) return
                bgShare = controlShare()
                param.args[0] = value * bgShare
            }
        })
        // vivo's sideways switch between its panel and the control center: the sheet follows it frame by frame.
        runCatching {
            val switcher = HookDiagnostics.findClass(HOLDER_CONTROLLER, false, loader)
            val qsField = switcher.getDeclaredField("mQSCenterView").apply { isAccessible = true }
            HookBridge.hookMethod(switcher.diagnosticMethod("onPanelSlideBegin", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType), object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    (qsField.get(param.thisObject) as? View)?.let { if (qsCenter?.get() !== it) qsCenter = WeakReference(it) }
                    if (phase == Phase.IDLE) return
                    if (param.args[1] == true) leaving = false
                    schedule()
                }
            })
        }.onFailure { HookDiagnostics.event("CoverSheet", "NOT_FOUND", "panel slide", it) }
        runCatching {
            val window = HookDiagnostics.findClass(SHADE_WINDOW, false, loader)
            HookBridge.hookMethod(window.diagnosticMethod("dispatchTouchEvent", MotionEvent::class.java), object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    val event = param.args[0] as? MotionEvent ?: return
                    // The cancel sent from swipe() comes back here: this hook skips its own reentry.
                    if (swipe(view, event)) param.result = true
                }
            })
        }.onFailure { HookDiagnostics.event("CoverSheet", "NOT_FOUND", "shade window touches", it) }
        SheetList.install(loader, ::barState)
        SheetLock.install(loader)
        this.loader = loader
        // A frame of a live wallpaper may come once the sheet is down already.
        SheetWallpaper.onChanged = { wallView?.get()?.postInvalidate() }
        Cards.install(loader)
        ClearAll.install(loader)
        SheetExit.install(loader)
        HookDiagnostics.event("CoverSheet", "REGISTERED", "panel progress, drag height and holder blur")
    }

    private fun attach(owner: Any, loader: ClassLoader) {
        controller = owner
        HookDiagnostics.currentApplication()?.let(SheetWallpaper::watch)
        fields = runCatching {
            val vivo = HookDiagnostics.findClass(PANEL_CONTROLLER, false, loader)
            val shade = HookDiagnostics.findClass(NOTIFICATION_PANEL, false, loader)
            fun field(type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }
            val state = runCatching { HookDiagnostics.findClass(HOLDER_STATE, false, loader) }.getOrNull()
            Fields(
                field(vivo, "mRawDownY"), field(vivo, "mCurrentRawY"), field(shade, "mBarState"), field(vivo, "mVivoMaxDragDistance"),
                field(vivo, "mView"), shade.getMethod("instantCollapse"),
                state?.let { runCatching { it.getMethod("getInstance") }.getOrNull() },
                state?.let { runCatching { field(it, "mPanelViewState") }.getOrNull() },
                runCatching { vivo.getMethod("instanceCollapsePanelView") }
                    .onFailure { HookDiagnostics.event("CoverSheet", "NOT_FOUND", "instanceCollapsePanelView", it) }.getOrNull(),
                runCatching { field(vivo, "mEarlyEnter") }.getOrNull(),
                state?.let { runCatching { field(it, "mHorizonSwitching") }.getOrNull() },
                runCatching { field(vivo, "mNeedSpringAnimation") }
                    .onFailure { HookDiagnostics.event("CoverSheet", "NOT_FOUND", "mNeedSpringAnimation", it) }.getOrNull(),
                listOf("mSpringSystem", "mNotificationCenterSpringSystem").mapNotNull { runCatching { field(vivo, it) }.getOrNull() },
                runCatching { vivo.getMethod("runFlingDragHeightAnimation", Boolean::class.javaPrimitiveType) }
                    .onFailure { HookDiagnostics.event("CoverSheet", "NOT_FOUND", "runFlingDragHeightAnimation", it) }.getOrNull(),
            )
        }.onFailure { HookDiagnostics.event("CoverSheet", "UNSUPPORTED_SIGNATURE", "panel controller fields", it) }.getOrNull()
    }

    private fun barState(): Int = runCatching { fields!!.barState.getInt(controller) }.getOrDefault(-1)
    private fun fingerDown(): Boolean = !own.isNaN() || runCatching { fields!!.rawDown.getFloat(controller) > 0f }.getOrDefault(false)
    private fun finger(): Float = if (!own.isNaN()) own else runCatching { fields!!.currentRaw.getFloat(controller) }.getOrDefault(0f)
    private fun vivoCollapsing(): Boolean = runCatching {
        val f = fields!!
        f.holderState!!.getInt(f.holderInstance!!.invoke(null)) == VIVO_COLLAPSING
    }.getOrDefault(false)
    private fun horizonSwitching(): Boolean = runCatching {
        val f = fields!!
        f.horizon!!.getBoolean(f.holderInstance!!.invoke(null))
    }.getOrDefault(false)

    /** vivo moves between its panel and the control center: the switch, or its views not yet back in place. */
    private fun sliding(panelView: View): Boolean {
        if (horizonSwitching() || panelView.translationX != 0f) return true
        val qs = qsCenter?.get() ?: return false
        return qs.visibility == View.VISIBLE && qs.translationX != 0f
    }

    /**
     * The control center's share of the screen, 0..1, as vivo switches: the page coming in slides
     * from the side while the one going out fades in place. Once both stand still it is the
     * panel's fade (vivo fades the panel's content, not the panel view: `getSlidingAlpha`).
     */
    private fun controlShare(): Float {
        val qs = qsCenter?.get() ?: return 0f
        if (qs.visibility != View.VISIBLE) return 0f
        val panelView = panel?.get() ?: return 0f
        val width = panelView.width.toFloat().takeIf { it > 0f } ?: return 0f
        return when {
            panelView.translationX != 0f -> abs(panelView.translationX) / width
            qs.translationX != 0f -> 1f - abs(qs.translationX) / qs.width.coerceAtLeast(1)
            else -> 1f - fade(panelView)
        }.coerceIn(0f, 1f)
    }

    /** The panel content's alpha as vivo fades it on the way to the control center. */
    private fun fade(panelView: View): Float {
        if (!slidingAsked) {
            slidingAsked = true
            slidingAlpha = runCatching { panelView.javaClass.getMethod("getSlidingAlpha") }
                .onFailure { HookDiagnostics.event("CoverSheet", "NOT_FOUND", "getSlidingAlpha", it) }.getOrNull()
        }
        val getter = slidingAlpha ?: return 1f
        return runCatching { (getter.invoke(panelView) as Float).coerceIn(0f, 1f) }.getOrDefault(1f)
    }

    /** vivo's holder blur again, scaled by the control center's share (or as vivo set it, once the sheet is gone). */
    private fun refreshBg() {
        val holder = bgHolder?.get() ?: return
        runCatching { bgMethod?.invoke(holder, bgValue, bgType) }
            .onFailure { HookDiagnostics.event("CoverSheet", "CALLBACK_ERROR", "holder blur", it) }
    }

    /**
     * A pull that goes back up with the finger still down: vivo would take its panel away (the rows
     * at once, the panel and the pane with it) as the finger is back near where it started. Once
     * the pull has opened it the panel stays open, the sheet goes up under the finger to nothing,
     * and what becomes of it is decided as the finger leaves.
     */
    private fun holdPull(param: MethodHookParam) {
        val f = fields ?: return
        val wanted = param.args[0] as? Float ?: return
        val most = f.maxDrag.getFloat(param.thisObject)
        if (wanted >= most - 0.5f) pulledOpen = true
        else if (pulledOpen && f.rawDown.getFloat(param.thisObject) > 0f) param.args[0] = most
    }

    /**
     * Where the pane's bottom edge is for a finger [y] px from [anchor]: at the top of the screen as
     * the pull begins ([pullFrom]), at the finger a while further down. It goes by the finger's
     * place alone, so on the way back up the edge is gone as smoothly as it came.
     */
    private fun edge(y: Float): Float {
        if (pullFrom <= 0f) return y
        val done = ((y - pullFrom) / (pullFrom * CATCH_UP)).coerceIn(0f, 1f)
        return (y - pullFrom * (1f - smooth(done))).coerceAtLeast(0f)
    }

    /** The panel starts to open over an unlocked phone. */
    private fun begin() {
        val f = fields ?: return
        if (barState() != SHADE) return
        val panelView = runCatching { f.view.get(controller) as? View }.getOrNull() ?: return
        if (!prepare(panelView)) return
        // An app still zooming in from the last sheet is put in place under the new one.
        SheetExit.stop()
        samples.clear()
        velocity = 0f
        s = 0f
        wall = 0f
        keepWall = false
        frost = 0f
        leaving = false
        exitPlayed = false
        if (horizonSwitching()) {
            // Back from the control center: the sheet comes in from the side with vivo's panel, already down.
            phase = Phase.OPEN
            s = 1f
            wall = if (glassOnly()) 0f else 1f
        } else if (fingerDown()) {
            phase = Phase.OPEN_DRAG
            val down = f.rawDown.getFloat(controller)
            anchor = down - min(down, TOP_ZONE_DP * panelView.resources.displayMetrics.density)
            pullFrom = max(0f, finger() - anchor)
            pulledOpen = false
            stillList(f)
        } else {
            settle(1f)
        }
        Cards.onSheet(true, shellGlass = !lockLook)
        ClearAll.onSheet(true)
        GlassStyleHook.sheet(true)
        val density = panelView.resources.displayMetrics.density
        stack?.get()?.let {
            if (lockLook) SheetList.show(it, 0, SheetLock::listPadding)
            else SheetList.show(it, (FIRST_ROW_DP * density).toInt() + clockGrowth(density))
        }
        BarClock.show(panelView, lockLook)
        Edge.start(panelView)
        // In place before this frame draws: the panel and the sheet never show at full size first.
        val height = panelView.height.toFloat()
        if (height > 0f) {
            if (phase == Phase.OPEN_DRAG) s = (edge(finger() - anchor) / height).coerceIn(0f, 1f)
            apply(panelView, height)
        }
        schedule()
        HookDiagnostics.applied("CoverSheet", "sheet opening (finger=${phase == Phase.OPEN_DRAG})")
    }

    /**
     * vivo pulls its list along with the finger while the panel opens (`mNeedSpringAnimation`:
     * each move goes to the soft spring chain of its rows, `VerticalSoftEffectSpringChainSystem`),
     * a fifth of the finger's way, the rows further down more; let go, they spring back up. The
     * sheet already follows the finger: the rest of this pull no longer goes to the chain, and its
     * rows are put back in place.
     */
    private fun stillList(f: Fields) {
        runCatching {
            f.needSpring?.setBoolean(controller, false)
            for (field in f.springSystems) {
                val system = field.get(controller) ?: continue
                system.javaClass.getMethod("releaseSpring").invoke(system)
                system.javaClass.methods.firstOrNull { it.name.startsWith("resetLocation") && it.parameterTypes.isEmpty() }?.invoke(system)
            }
        }.onFailure { HookDiagnostics.event("CoverSheet", "CALLBACK_ERROR", "list spring", it) }
    }

    /**
     * Finds the views and adds the sheet's own once: the glass pane under the panel in the panel
     * holder, the wallpaper in a window of its own right under the shade's ([wallWindow]).
     */
    private fun prepare(panelView: View): Boolean {
        panel = WeakReference(panelView)
        val holder = panelView.parent as? ViewGroup ?: return false
        if (pane?.get()?.parent !== holder) {
            pane?.get()?.let { (it.parent as? ViewGroup)?.removeView(it) }
            val full = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            pane = WeakReference(Pane(holder.context).also { holder.addView(it, 0, full) })
            qsCenter = null
        }
        // Added again once the system has taken the window away (its view then has no parent).
        if (wallView?.get()?.parent == null) wallView = wallWindow(holder.context)?.let(::WeakReference)
        if (qsCenter?.get()?.parent !== holder) {
            qsCenter = (0 until holder.childCount).map(holder::getChildAt).firstOrNull { "QSCenter" in it.javaClass.name }?.let(::WeakReference)
        }
        // Everything is placed (off screen, wallpaper unseen) before it is shown; see begin().
        val height = panelView.height.toFloat()
        wallView?.get()?.let { it.alpha = 0f; it.visibility = View.GONE }
        pane?.get()?.let {
            it.translationY = -height - it.extra
            it.visibility = View.VISIBLE
            holder.place(it, 0)
            it.invalidate() // the clock it draws may have been switched for the anime one
        }
        hideVivoTitles(panelView, search = true)
        lockLook = SheetLock.on() && SheetLock.prepare(panelView, holder, stack?.get())
        if (!glassOnly()) SheetWallpaper.load(holder.context)
        prepareClock(holder, height)
        guardTitles(panelView)
        return true
    }

    /** No wallpaper on the sheet: the lock screen look always has one. */
    private fun glassOnly() = !lockLook && SettingCache.on(GLASS_ONLY)

    /** Hides vivo's titles before every draw of [panelView]'s window; null stops that. */
    private fun guardTitles(panelView: View?) {
        val was = guarded?.get()
        if (was === panelView) return
        was?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(titlesGuard)
        guarded = panelView?.let {
            it.viewTreeObserver.addOnPreDrawListener(titlesGuard)
            WeakReference(it)
        }
    }

    /**
     * The wallpaper's own window, under the shade's and the status bar's ([WALL_WINDOW]): it lies
     * behind the shade window as the wallpaper does on the lock screen, so vivo's glass frosts it as there, the sheet's pane (content type 2, what lies
     * behind the window) and the cards with vivo's own look alike. It stands still: going up, the
     * glass moves over it, then it gives way to the home screen. It takes no touches and is gone
     * (no surface shown) while unseen. It has a window context of its own: the shade's views live in
     * the shade's window context, whose window manager hands out the shade's token, and a window
     * added with it becomes a dialog attached to the shade, above it.
     */
    private fun wallWindow(shade: Context): Wall? = runCatching {
        val display = runCatching { shade.display }.getOrNull()
            ?: shade.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(android.view.Display.DEFAULT_DISPLAY)
        // One window context (a window token of its own in the window manager) for every window added.
        val context = wallContext?.takeIf { it.display?.displayId == display.displayId }
            ?: shade.createWindowContext(display, WALL_WINDOW, null).also { wallContext = it }
        val wall = Wall(context).apply { visibility = View.GONE }
        val params = android.view.WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, WALL_WINDOW,
            android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                android.view.WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            title = "ZeroXWareCoverSheetWallpaper"
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            windowAnimations = 0
            trustedOverlay(this)
        }
        context.getSystemService(android.view.WindowManager::class.java).addView(wall, params)
        wall
    }.onFailure { HookDiagnostics.event("CoverSheet", "NOT_APPLIED", "wallpaper window", it) }.getOrNull()

    /**
     * An overlay window that takes no touches is held at 80 % opacity (the most a window may hide
     * of what it lets touches through to), and the home screen showed through the wallpaper:
     * a trusted overlay, which SystemUI may add, is not.
     */
    private fun trustedOverlay(params: android.view.WindowManager.LayoutParams) {
        val type = android.view.WindowManager.LayoutParams::class.java
        if (runCatching { type.getMethod("setTrustedOverlay").invoke(params) }.isSuccess) return
        runCatching {
            val flag = type.getField("PRIVATE_FLAG_TRUSTED_OVERLAY").getInt(null)
            val field = type.getField("privateFlags")
            field.setInt(params, field.getInt(params) or flag)
        }.onFailure { HookDiagnostics.event("CoverSheet", "NOT_APPLIED", "wallpaper window trusted overlay", it) }
    }

    /**
     * The lock screen's anime clock ([LockClockView], with the lock screen's date setting) where
     * the big clock stands, fitted between the top and the list; the pane then draws no clock.
     */
    private fun prepareClock(holder: ViewGroup, height: Float) {
        // The lock screen look draws the lock screen's own clock ([SheetLock]).
        if (lockLook || !SettingCache.on(ANIME)) {
            clockView?.get()?.visibility = View.GONE
            return
        }
        val density = holder.resources.displayMetrics.density
        val clock = clockView?.get()?.takeIf { it.parent === holder } ?: runCatching {
            clockView?.get()?.let { (it.parent as? ViewGroup)?.removeView(it) }
            LockClockView(holder.context).also { view ->
                keepColorsAll(view)
                holder.addView(view, 1, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> fitClock(v as LockClockView) }
                clockView = WeakReference(view)
            }
        }.onFailure { HookDiagnostics.event("CoverSheet", "NOT_APPLIED", "anime clock", it) }.getOrNull() ?: return
        // The panel cuts the clock off at its view's bottom: past the slider's end the girls reach below it.
        val tall = if (clockScale() * 100f > CLOCK_SCALES.last) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        clock.layoutParams?.let { if (it.height != tall) { it.height = tall; clock.requestLayout() } }
        fitClock(clock)
        clock.translationY = CLOCK_TOP_DP * density - height
        clock.visibility = View.VISIBLE
        holder.place(clock, 1)
    }

    /**
     * At 100 % [CLOCK_SCALE] the girls fit between the clock's top (and its date, when shown) and
     * the list; a smaller size fits them into that share of the room, a bigger one grows them past
     * it (the list moves down, [clockGrowth]).
     */
    private fun fitClock(clock: LockClockView) {
        val density = clock.resources.displayMetrics.density
        val scale = clockScale()
        clock.configure(max(scale, 1f), SettingCache.on(Keys.LOCK_CLOCK_DATE))
        clock.fitHeight((animeRoom() * density * min(scale, 1f)).toInt())
    }

    /** The anime clock's room at 100 %, dp: from its top (below its date) to the list. */
    private fun animeRoom(): Float = LIST_TOP_DP - CLOCK_TOP_DP - if (SettingCache.on(Keys.LOCK_CLOCK_DATE)) CLOCK_DATE_DP else 0f

    private fun clockScale(): Float = SettingCache.int(CLOCK_SCALE, CLOCK_SCALE_DEFAULT).coerceIn(CLOCK_SCALES_TYPED) / 100f

    /** How much further down a clock bigger than 100 % reaches, px: the list moves down by it, but stays on the screen. */
    private fun clockGrowth(density: Float): Int {
        val scale = clockScale()
        if (scale <= 1f) return 0
        val span = if (SettingCache.on(ANIME)) animeRoom() else DATE_DP * DATE_CAP + TIME_GAP_DP + TIME_DP * DIGIT_HEIGHT
        val most = (panel?.get()?.height ?: 0) * CLOCK_GROWTH_MOST
        return ((scale - 1f) * span * density).let { if (most > 0f) min(it, most) else it }.toInt()
    }

    private fun keepColorsAll(view: View) {
        keepColors(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) keepColorsAll(view.getChildAt(i))
    }

    /**
     * vivo's small clock and date at the top of the panel and the status bar clock it flies there
     * as the panel opens make way for the sheet's own clock. vivo animates their alpha, transition
     * alpha and translation itself, so they are hidden by an animation matrix that scales them to
     * nothing; it touches nothing vivo writes and is lifted in [reset]. The "Notification center"
     * heading above the list is taken out of it ([SheetList]).
     */
    private fun hideVivoTitles(panelView: View, search: Boolean) {
        if (search) {
            // Found on an earlier opening and still in this panel: no walk over its views.
            if (vivoHeader?.get()?.let { within(it, panelView) } != true || stack?.get()?.let { within(it, panelView) } != true) {
                vivoHeader = find(panelView, HEADER_ID)?.let(::WeakReference)
                stack = (find(panelView, STACK_ID) as? ViewGroup)?.let(::WeakReference)
            }
            // A child of the shade window itself, outside the panel.
            if (flyingClock?.get()?.isAttachedToWindow != true) flyingClock = (panelView.rootView as? ViewGroup)?.let { root ->
                (0 until root.childCount).map(root::getChildAt).firstOrNull { idName(it) == FLYING_CLOCK_ID }
            }?.let(::WeakReference)
        }
        val header = vivoHeader?.get()
        val clock = flyingClock?.get()
        val iterator = hidden.iterator()
        while (iterator.hasNext()) {
            val view = iterator.next().get()
            if (view == null || (view !== header && view !== clock)) {
                view?.setAnimationMatrix(null)
                iterator.remove()
            }
        }
        for (view in arrayOf(header, clock)) {
            if (view == null || hidden.any { it.get() === view }) continue
            view.setAnimationMatrix(NOTHING)
            hidden += WeakReference(view)
        }
        if (search) HookDiagnostics.event("CoverSheet", "TITLES", "header=${header != null} stack=${stack?.get() != null} clock=${clock != null}")
    }

    /** Ids made at run time (`View.generateViewId`, no package byte) have no name: not looked up, no exception. */
    fun idName(view: View): String? =
        if (view.id == View.NO_ID || view.id ushr 24 == 0) null else runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()

    /**
     * SystemUI's windows draw with force dark: light fills of views it does not know (the wallpaper,
     * the clock) would be turned dark. The sheet's views keep their colors.
     */
    fun keepColors(view: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) view.isForceDarkAllowed = false
        // vivo's dark mode recolors views on its own, past force dark: off by its `setNightMode(0)`.
        nightMode?.let { runCatching { it.invoke(view, 0) } }
    }

    private val nightMode: Method? by lazy {
        runCatching { View::class.java.getMethod("setNightMode", Int::class.javaPrimitiveType) }
            .also { HookDiagnostics.event("CoverSheet", "NIGHT_MODE", "View.setNightMode ${if (it.isSuccess) "found" else "missing"}") }
            .getOrNull()
    }

    private fun ViewGroup.place(view: View, index: Int) {
        if (indexOfChild(view) == index) return
        removeView(view)
        addView(view, index)
    }

    fun within(view: View, root: View): Boolean {
        var at: View? = view
        while (at != null) {
            if (at === root) return true
            at = at.parent as? View
        }
        return false
    }

    /** A view by its id's name; ids are looked up in each view's own resources (vivo's plugin views have theirs). */
    fun find(root: View, name: String): View? {
        fun walk(view: View): View? {
            if (idName(view) == name) return view
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))?.let { return it }
            return null
        }
        return walk(root)
    }

    private fun settle(to: Float) {
        phase = Phase.SETTLE
        target = to
        if (to == 1f) {
            // Critically damped, a spring no faster than this comes to rest at the bottom without
            // passing it: a pull that reached the bottom stops there, a quick one lands softly.
            velocity = min(velocity, omega() * max(0f, 1f - s))
            keepVivoOpen()
            exitPlayed = false
        }
    }

    private fun omega(): Float = (2.0 * Math.PI / RESPONSE_S).toFloat()

    /**
     * Swiped away at [speed] (px/s): the screen beneath comes back as after an unlock, once per
     * way out, and only from over the wallpaper, which hides it as it is set up (over the bare
     * glass the app would be seen jumping).
     */
    private fun leave(context: Context, speed: Float) {
        if (exitPlayed || wall <= 0f || glassOnly() || SettingCache.int(UNLOCK, 1) != 1) return
        exitPlayed = true
        SheetExit.play(context, speed)
    }

    /**
     * A swipe up vivo saw marks its panel as collapsing (`VivoPanelHolderState` 2) while its drag
     * height is still held at the maximum, and nothing marks it open again when the sheet goes back
     * down (let go short, or caught on its way up): open with vivo "collapsing" the sheet took it
     * for vivo closing the panel, and the wallpaper gave way to the glass with the sheet still
     * down. vivo's own fling back to the expanded panel marks it open again.
     */
    private fun keepVivoOpen() {
        if (!vivoCollapsing() || vivoProgress < 0.995f) return
        val f = fields ?: return
        runCatching { f.expandAgain?.invoke(controller, true) }
            .onFailure { HookDiagnostics.event("CoverSheet", "CALLBACK_ERROR", "panel open again", it) }
    }

    private fun schedule() {
        Choreographer.getInstance().removeFrameCallback(frame)
        Choreographer.getInstance().postFrameCallback(frame)
    }

    private fun step(now: Long) {
        val panelView = panel?.get()
        if (panelView == null || !panelView.isAttachedToWindow || !panelView.isShown || barState() != SHADE || !SettingCache.on(SETTING)) {
            reset()
            return
        }
        val dt = if (lastFrame == 0L) 1f / 60f else ((now - lastFrame) / 1e9f).coerceIn(0.001f, 0.05f)
        lastFrame = now
        val height = panelView.height.toFloat().takeIf { it > 0f } ?: return reset()
        val sideways = sliding(panelView)
        if (leaving) {
            // vivo went on to the control center: the sheet fades out with its panel, then is gone.
            if (!sideways) return reset()
            apply(panelView, height)
            schedule()
            return
        }
        val down = fingerDown()
        if (down) {
            val y = finger()
            samples.addLast(SystemClock.uptimeMillis() to y)
            while (samples.size > 6) samples.removeFirst()
        }
        when (phase) {
            Phase.OPEN_DRAG -> {
                if (down) {
                    s = (edge(finger() - anchor) / height).coerceIn(0f, 1f)
                } else {
                    val v = fingerSpeed()
                    velocity = v / height
                    settle(if (v > FLING_PX_S || (s > OPEN_SHARE && v > -FLING_PX_S)) 1f else 0f)
                }
                // vivo gave up on the panel (the drag went to the control center, or was cancelled).
                if (vivoProgress <= 0f && !down && s < 0.02f) return reset()
            }
            Phase.CLOSE_DRAG -> {
                if (down) {
                    s = (1f - (anchor - finger()) / height).coerceIn(0f, 1f)
                } else {
                    val v = fingerSpeed()
                    velocity = v / height
                    val to = if (forceClose || v < -FLING_PX_S || (s < CLOSE_SHARE && v < FLING_PX_S)) 0f else 1f
                    settle(to)
                    // An app opening over the sheet is no unlock: the screen beneath does not come back.
                    if (to == 0f && !forceClose) leave(panelView.context, v)
                    forceClose = false
                }
                goingUp(dt, gone = false)
            }
            Phase.OPEN -> {
                s = 1f
                // vivo closes the panel on its own: the sheet goes up with its blur progress.
                if (!sideways && (vivoCollapsing() || vivoProgress < 0.995f)) {
                    s = min(s, vivoProgress)
                    if (vivoProgress <= 0.001f) return reset()
                    goingUp(dt, gone = true)
                } else if (!wallComing(dt) && !sideways) {
                    apply(panelView, height)
                    return // at rest: no frames until something changes
                }
            }
            Phase.SETTLE -> {
                springStep(dt)
                if (target == 0f) {
                    if (vivoCollapsing() || vivoProgress < 0.995f) s = min(s, vivoProgress)
                    goingUp(dt, gone = true)
                } else {
                    wallComing(dt)
                }
                val done = if (target == 1f) abs(1f - s) * height < SNAP_PX else abs(s) < 0.0015f && abs(velocity) < 0.02f
                if (done) {
                    s = target
                    if (target == 1f) {
                        phase = Phase.OPEN
                    } else {
                        apply(panelView, height)
                        collapse()
                        return reset()
                    }
                }
            }
            Phase.IDLE -> return
        }
        apply(panelView, height)
        schedule()
    }

    /**
     * Down and let go, the wallpaper fades in behind the sheet (with [GLASS_ONLY] it stays glass,
     * and fades out when that is switched on meanwhile). True while it still changes.
     */
    private fun wallComing(dt: Float): Boolean {
        var moving = false
        // Caught on its way up and let go open again: the glass leaves the wallpaper.
        if (frost > 0f) {
            frost = max(0f, frost - dt / WALL_OUT_S)
            moving = true
        }
        if (frost == 0f) keepWall = false
        val goal = if (glassOnly()) 0f else 1f
        if (wall != goal) {
            wall = if (wall < goal) min(goal, wall + dt / WALL_FADE_S) else max(goal, wall - dt / WALL_OUT_S)
            moving = true
        }
        return moving
    }

    /**
     * Going up, as iOS's cover sheet: the wallpaper stands still, the glass comes over it and moves
     * over it with the finger; once the sheet is on its way out ([gone]) the wallpaper gives way to
     * the screen beneath. A wallpaper still coming in (the sheet swiped up right after it was let
     * go) comes in fully meanwhile: it gave way at once before, and the app showed through the
     * glass instead. With no wallpaper the sheet is glass anyway.
     */
    private fun goingUp(dt: Float, gone: Boolean) {
        if (!keepWall && wall > 0f && !glassOnly()) keepWall = true
        if (keepWall) {
            frost = min(1f, frost + dt / WALL_OUT_S)
            if (gone) wallLeaving(dt, WALL_GONE_S) else wall = min(1f, wall + dt / WALL_FADE_S)
        } else {
            wallLeaving(dt, if (gone) WALL_GONE_S else WALL_OUT_S)
        }
    }

    /** How far the blurred wallpaper has faded in, 0..1 (linear). */
    private fun wallIn(): Float = min(1f, wall / WALL_IN_SHARE)

    /** Going up, the sheet is a pane of glass again: the wallpaper gives way to it as it starts to move, over [seconds]. */
    private fun wallLeaving(dt: Float, seconds: Float) {
        wall = max(0f, wall - dt / seconds)
    }

    /** One step of a damped spring towards [target]; [velocity] in sheets per second. */
    private fun springStep(dt: Float) {
        val omega = omega()
        var left = dt
        while (left > 0f) {
            val h = min(left, 1f / 240f)
            val accel = -omega * omega * (s - target) - 2f * DAMPING * omega * velocity
            velocity += accel * h
            s += velocity * h
            left -= h
        }
        s = s.coerceIn(-0.02f, 1f)
    }

    /** Finger speed over the last samples, px/s, positive downwards. */
    private fun fingerSpeed(): Float {
        if (samples.size < 2) return 0f
        val (t0, y0) = samples.first()
        val (t1, y1) = samples.last()
        val ms = (t1 - t0).coerceAtLeast(1L)
        return (y1 - y0) * 1000f / ms
    }

    private fun smooth(x: Float) = x * x * (3f - 2f * x)

    /** Places the sheet: its bottom edge at [s] of the screen. */
    private fun apply(panelView: View, height: Float) {
        val offset = -(1f - s.coerceIn(0f, 1.02f)) * height
        val moved = offset != 0f
        // Every call invalidates the panel: none while it stays in place.
        if (moved || panelMoved) {
            matrix.setTranslate(0f, offset)
            panelView.setAnimationMatrix(if (moved) matrix else null)
            panelMoved = moved
        }
        val shown = smooth(wallIn())
        val sharp = smooth(((wall - WALL_IN_SHARE) / (1f - WALL_IN_SHARE)).coerceIn(0f, 1f))
        // vivo's sideways switch moves the panel, fades its content and shrinks it: the sheet's own views go along.
        val fade = fade(panelView)
        fun View.follow(top: Float) {
            translationX = panelView.translationX
            scaleX = panelView.scaleX
            scaleY = panelView.scaleY
            pivotX = panelView.pivotX
            pivotY = panelView.pivotY - top
        }
        wallView?.get()?.let {
            it.alpha = shown * fade
            val visible = if (shown * fade > 0f) View.VISIBLE else View.GONE
            if (it.visibility != visible) it.visibility = visible
            it.follow(0f)
            it.setSharp(sharp)
        }
        pane?.get()?.let {
            it.translationY = offset - it.extra
            it.follow(-it.extra.toFloat())
            it.setLook(shown, frost, fade)
        }
        if (lockLook) SheetLock.apply(panelView, offset, fade)
        clockView?.get()?.takeIf { it.visibility == View.VISIBLE }?.let {
            val top = CLOCK_TOP_DP * it.resources.displayMetrics.density
            it.translationY = top + offset - lift
            it.follow(top)
            it.alpha = fade * clockAlpha(it)
        }
        BarClock.fade(fade)
        // The lock screen's status bar comes with the sheet: its carrier label in place of the time.
        BarClock.lock(if (lockLook) s.coerceIn(0f, 1f) else 0f)
        // The holder blur under the control center follows its share of the screen as vivo switches.
        val share = controlShare()
        if (abs(share - bgShare) > 0.002f) refreshBg()
    }

    /** The clock goes up with the list scrolled past it, as in iOS, and fades on its way under the status bar. */
    private fun liftClock() {
        val up = SheetList.lift().toFloat()
        if (up == lift) return
        lift = up
        pane?.get()?.let { it.lift(up, clockAlpha(it)) }
        val panelView = panel?.get() ?: return
        clockView?.get()?.takeIf { it.visibility == View.VISIBLE }?.let {
            it.translationY = CLOCK_TOP_DP * it.resources.displayMetrics.density - (1f - s.coerceIn(0f, 1.02f)) * panelView.height - up
            it.alpha = fade(panelView) * clockAlpha(it)
        }
    }

    private fun clockAlpha(view: View) =
        if (lift <= 0f) 1f else 1f - (lift / (CLOCK_GONE_DP * view.resources.displayMetrics.density)).coerceAtMost(1f)

    private fun collapse() {
        val f = fields ?: return
        runCatching { f.instantCollapse.invoke(controller) }
            .onFailure { HookDiagnostics.event("CoverSheet", "CALLBACK_ERROR", "instantCollapse", it) }
        // vivo's own reset of its panel state (as when the control center takes a collapsing panel):
        // without it vivo still counts the panel as shown and plays its exit animation on the next opening.
        runCatching {
            f.resetVivo?.invoke(controller)
            f.earlyEnter?.setBoolean(controller, false)
        }.onFailure { HookDiagnostics.event("CoverSheet", "CALLBACK_ERROR", "instanceCollapsePanelView", it) }
    }

    /**
     * A swipe up on the open sheet that starts off the notifications is the sheet's: past the
     * touch slop vivo gets a cancel (the shade window passes it on to everything it sent the
     * gesture to) and the rest of the gesture moves the sheet. Swipes on the notifications, down
     * or sideways stay vivo's. A touch while the sheet flies up is the sheet's from its start: it
     * catches the sheet. True when [event] is the sheet's and goes no further.
     */
    private fun swipe(window: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                own = Float.NaN
                swallow = false
                tapOn = null
                toolFrom = null
                windowDown = event.downTime
                val height = panel?.get()?.height?.toFloat() ?: 0f
                if (phase == Phase.SETTLE && target == 0f && vivoProgress >= 0.995f && height > 0f) {
                    // Caught on its way up, over the still open panel: the whole touch is the
                    // sheet's (vivo does not track a new touch here) and it follows the finger again.
                    own = event.rawY
                    swallow = true
                    phase = Phase.OPEN_DRAG
                    anchor = own - s * height
                    pullFrom = 0f
                    pulledOpen = true
                    velocity = 0f
                    samples.clear()
                    swipeFrom = null
                    schedule()
                    return true
                }
                lockSwipe(window, event)?.let { return it }
                swipeFrom = if (openOrOpening() && offCards(event.rawX, event.rawY)) event.rawX to event.rawY else null
                if (swipeFrom != null) tapOn = tapTarget(event.rawX, event.rawY)
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!own.isNaN()) {
                    toolTracker?.addMovement(event)
                    own = event.rawY
                    schedule()
                    return true
                }
                lockSwipe(window, event)?.let { return it }
                if (swallow) return true
                val (x, y) = swipeFrom ?: return false
                val slop = android.view.ViewConfiguration.get(window.context).scaledTouchSlop
                val dx = event.rawX - x
                val dy = event.rawY - y
                if (abs(dx) <= slop && abs(dy) <= slop) return false
                swipeFrom = null
                tapOn = null
                if (dy >= 0f || abs(dx) >= abs(dy) || !openOrOpening()) return false
                cancelVivo(window, event)
                swallow = true
                followUp(event.rawY)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                lockSwipe(window, event)?.let { return it }
                val tap = if (event.actionMasked == MotionEvent.ACTION_UP && swipeFrom != null) tapOn else null
                swipeFrom = null
                tapOn = null
                if (tap != null && own.isNaN() && !swallow && openOrOpening() &&
                    event.eventTime - event.downTime < android.view.ViewConfiguration.getLongPressTimeout()) {
                    // vivo would take it for a tap on its panel's empty space.
                    cancelVivo(window, event)
                    launch(window.context, tap)
                    return true
                }
                if (own.isNaN()) {
                    // The sheet's own cancel to vivo (swallow is set after it) goes on to vivo.
                    val taken = swallow
                    swallow = false
                    return taken
                }
                swallow = false
                letGo(event.rawY)
                return true
            }
            else -> return !own.isNaN() || swallow
        }
    }

    /**
     * Touches of the lock screen look ([SheetLock]), before the sheet's own: null leaves [event] to
     * them. A press on the torch or camera button is the sheet's from its start, as on vivo's lock
     * screen: held, it acts; pulled up, the torch's button follows the finger and switches the torch
     * at the let-go past half vivo's pull (or on a quick fling), and an app button (the camera)
     * takes the sheet up, its app coming past vivo's whole pull. The list's own pulls between its
     * states are vivo's, as on its lock screen.
     */
    private fun lockSwipe(window: View, event: MotionEvent): Boolean? {
        if (!lockLook) return null
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                toolFrom = null
                if (!openOrOpening()) return null
                val tool = SheetLock.toolAt(event.rawX, event.rawY)
                if (tool == 0) return null
                SheetLock.press(tool, window)
                toolSide = tool
                toolPull = TOOL_PRESS
                toolLastY = event.rawY
                toolTracker?.recycle()
                toolTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                toolFrom = event.rawX to event.rawY
                swipeFrom = null
                swallow = true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val (x, y) = toolFrom ?: return null
                toolTracker?.addMovement(event)
                val step = event.rawY - toolLastY
                toolLastY = event.rawY
                when (toolPull) {
                    TOOL_LIFT -> SheetLock.lift(toolSide, step)
                    TOOL_PRESS -> {
                        val slop = android.view.ViewConfiguration.get(window.context).scaledTouchSlop
                        val dx = event.rawX - x
                        val dy = event.rawY - y
                        if (abs(dx) <= slop && abs(dy) <= slop) return true
                        SheetLock.cancelPress()
                        toolPull = when {
                            // Down or sideways the rest of the touch is dropped (swallow).
                            dy >= 0f || abs(dx) >= abs(dy) -> TOOL_DROPPED
                            SheetLock.startsApp(toolSide) -> TOOL_SHEET.also { followUp(event.rawY) }
                            else -> TOOL_LIFT.also { SheetLock.lift(toolSide, dy) }
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val (_, y) = toolFrom ?: return null
                toolFrom = null
                val tracker = toolTracker
                toolTracker = null
                tracker?.addMovement(event)
                tracker?.computeCurrentVelocity(1000)
                val speed = tracker?.yVelocity ?: 0f
                tracker?.recycle()
                val pulled = if (event.actionMasked == MotionEvent.ACTION_UP) event.rawY - y else 0f
                if (toolPull == TOOL_SHEET) {
                    SheetLock.cancelPress()
                    if (pulled < 0f && (abs(speed) >= TOOL_FLING_PX_S || -pulled > SheetLock.pullDistance())) {
                        forceClose = true
                        SheetLock.open(toolSide, window.context)
                    }
                    // The sheet lets go as after any pull of its own.
                    return null
                }
                SheetLock.release(toolSide, if (toolPull == TOOL_LIFT) pulled else 0f, speed, window.context)
                swallow = false
                return true
            }
        }
        return null
    }

    /** Whether the raw point is on vivo's count pill or the collapse button of its lock screen list, while it shows. */
    private fun onVivoButton(panelView: View, x: Float, y: Float): Boolean {
        val at = IntArray(2)
        for (name in VIVO_BUTTONS) {
            val known = vivoButtons[name]?.get()?.takeIf { it.isAttachedToWindow && within(it, panelView) }
            val view = known ?: find(panelView, name)?.also { vivoButtons[name] = WeakReference(it) }
            val button = view?.takeIf { it.isShown && it.alpha > 0.01f && it.width > 0 } ?: continue
            button.getLocationOnScreen(at)
            if (x >= at[0] && x < at[0] + button.width && y >= at[1] && y < at[1] + button.height) return true
        }
        return false
    }

    /** vivo gets a cancel for the touch in [event]: the shade window passes it on to everything it sent the touch to. */
    private fun cancelVivo(window: View, event: MotionEvent) {
        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
        runCatching { window.dispatchTouchEvent(cancel) }
            .onFailure { HookDiagnostics.event("CoverSheet", "CALLBACK_ERROR", "cancel", it) }
        cancel.recycle()
    }

    /** The sheet follows a finger at raw [y] it took from vivo, from where it is now: it may still be settling. */
    private fun followUp(y: Float) {
        own = y
        phase = Phase.CLOSE_DRAG
        anchor = own + (1f - s.coerceAtMost(1f)) * (panel?.get()?.height ?: 0)
        samples.clear()
        schedule()
    }

    /** That finger left at raw [y]: the frame after this one settles the sheet by its speed. */
    private fun letGo(y: Float) {
        samples.addLast(SystemClock.uptimeMillis() to y)
        own = Float.NaN
        schedule()
    }

    /** What a touch at the raw point is on: the sheet's time, its date (the anime clock's girls and date), or neither. */
    private fun tapTarget(x: Float, y: Float): Tap? {
        val at = IntArray(2)
        val pad = TAP_PAD_DP * (panel?.get()?.resources?.displayMetrics?.density ?: return null)
        // The lock screen's clock, where vivo has it (the list over it takes the touch itself).
        if (lockLook) return when (SheetLock.clockAt(x, y, pad)) {
            SheetLock.TAP_TIME -> Tap.CLOCK
            SheetLock.TAP_DATE -> Tap.DATE
            else -> null
        }
        if (lift > CLOCK_GONE_DP * (pad / TAP_PAD_DP) / 2f) return null
        if (SettingCache.on(ANIME)) {
            val clock = clockView?.get()?.takeIf { it.visibility == View.VISIBLE && it.isAttachedToWindow } ?: return null
            clock.getLocationOnScreen(at)
            // The girls stand in the middle of the full-width view.
            if (x < at[0] + clock.width * 0.1f || x > at[0] + clock.width * 0.9f) return null
            val top = at[1].toFloat()
            val faceTop = top + clock.dateHeight
            return when {
                clock.dateHeight > 0f && y >= top - pad && y < faceTop -> Tap.DATE
                y >= faceTop - (if (clock.dateHeight > 0f) 0f else pad) && y < faceTop + clock.faceHeight + pad -> Tap.CLOCK
                else -> null
            }
        }
        val pane = pane?.get()?.takeIf { it.isAttachedToWindow } ?: return null
        pane.getLocationOnScreen(at)
        // The pane draws shifted down by its reach above the screen.
        val px = x - at[0]
        val py = y - at[1] - pane.extra + lift
        fun RectF.near() = !isEmpty && px >= left - pad && px <= right + pad && py >= top - pad && py <= bottom + pad
        return when {
            pane.dateBox.near() -> Tap.DATE
            pane.timeBox.near() -> Tap.CLOCK
            else -> null
        }
    }

    /**
     * Opens vivo's clock or calendar as SystemUI opens an app from its panel (`ActivityStarter`,
     * the panel closing on the way, which takes the sheet up with it).
     */
    private fun launch(context: Context, tap: Tap) {
        val intent = runCatching {
            val apps = context.packageManager
            when (tap) {
                Tap.CLOCK -> apps.getLaunchIntentForPackage(CLOCK_APP) ?: Intent(AlarmClock.ACTION_SHOW_ALARMS)
                Tap.DATE -> apps.getLaunchIntentForPackage(CALENDAR_APP) ?: Intent(Intent.ACTION_VIEW,
                    CalendarContract.CONTENT_URI.buildUpon().appendPath("time").appendPath(System.currentTimeMillis().toString()).build())
            }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }.onFailure { HookDiagnostics.event("CoverSheet", "CALLBACK_ERROR", "${tap.name.lowercase()} intent", it) }.getOrNull() ?: return
        start(context, intent, tap.name.lowercase())
    }

    /** Starts [intent] as SystemUI starts an app from its panel, which closes on the way and takes the sheet up with it. */
    fun start(context: Context, intent: Intent, what: String) {
        val started = runCatching {
            val starter = dependency(ACTIVITY_STARTER) ?: error("no ActivityStarter")
            Class.forName(ACTIVITY_STARTER, false, loader)
                .getMethod("startActivity", Intent::class.java, Boolean::class.javaPrimitiveType)
                .invoke(starter, intent, true)
        }.onFailure { HookDiagnostics.event("CoverSheet", "CALLBACK_ERROR", "activity starter", it) }.isSuccess
        if (!started) {
            runCatching { context.startActivity(intent) }
                .onFailure { HookDiagnostics.event("CoverSheet", "NOT_APPLIED", "open $what", it); return }
        }
        HookDiagnostics.applied("CoverSheet", "$what opened")
    }

    /** One of SystemUI's singletons (`Dependency.get`) by its class name. */
    fun dependency(name: String): Any? = runCatching {
        val loader = loader ?: return null
        val holder = Class.forName(DEPENDENCY, false, loader).getField("sDependency").get(null) ?: return null
        holder.javaClass.getMethod("getDependencyInner", Any::class.java).invoke(holder, Class.forName(name, false, loader))
    }.onFailure { HookDiagnostics.event("CoverSheet", "NOT_FOUND", name.substringAfterLast('.'), it) }.getOrNull()

    /** Open, or let go and on its way down: a swipe up from off the cards (iOS's home bar) takes it back up. */
    private fun openOrOpening() = (phase == Phase.OPEN && s >= 1f) || (phase == Phase.SETTLE && target == 1f)

    /**
     * Whether a touch at the raw point misses the notifications: over the clock, below the last
     * card, or near the bottom edge (iOS's home bar area, where it closes the sheet). The gaps
     * between the cards and the margins beside them are the list's: a swipe there scrolls it, as
     * on the cards (taken by the sheet, a scroll that started in a gap closed it).
     */
    private val actualHeight = HashMap<Class<*>, Method?>()

    private fun offCards(x: Float, y: Float): Boolean {
        if (qsCenter?.get()?.visibility == View.VISIBLE) return false
        val panelView = panel?.get() ?: return false
        if (panelView.translationX != 0f) return false
        // vivo's count pill and collapse button of its lock screen list are vivo's to take.
        if (lockLook && onVivoButton(panelView, x, y)) return false
        val density = panelView.resources.displayMetrics.density
        // The shade window covers the screen from its top: raw y and the window's y agree.
        if (y >= panelView.rootView.height - BOTTOM_ZONE_DP * density) return true
        val list = stack?.get() ?: return true
        val at = IntArray(2)
        list.getLocationOnScreen(at)
        if (x < at[0] || x >= at[0] + list.width) return true
        val clip = list.clipBounds
        val shownTop = at[1] + (clip?.top ?: 0)
        val shownBottom = at[1] + (clip?.bottom ?: list.height)
        // From the top of the first card shown to the bottom of the last one.
        var first = Int.MAX_VALUE
        var last = Int.MIN_VALUE
        for (i in 0 until list.childCount) {
            val row = list.getChildAt(i)
            // A row vivo hides (alpha 0: the lock screen list folded into its pill) is no card.
            if (row.visibility != View.VISIBLE || row.alpha <= 0.01f || CARDS.none { it in row.javaClass.name }) continue
            val getter = actualHeight.getOrPut(row.javaClass) { runCatching { row.javaClass.getMethod("getActualHeight") }.getOrNull() }
            val height = getter?.let { runCatching { it.invoke(row) as Int }.getOrNull() } ?: row.height
            row.getLocationOnScreen(at)
            val top = max(at[1], shownTop)
            val bottom = min(at[1] + height, shownBottom)
            if (top >= bottom) continue
            first = min(first, top)
            last = max(last, bottom)
        }
        return y < first || y >= last
    }

    /** Back to vivo's own look: matrix off, the sheet's views hidden, vivo's titles shown. */
    private fun reset() {
        Choreographer.getInstance().removeFrameCallback(frame)
        phase = Phase.IDLE
        s = 0f
        wall = 0f
        velocity = 0f
        lastFrame = 0L
        samples.clear()
        own = Float.NaN
        swipeFrom = null
        tapOn = null
        leaving = false
        keepWall = false
        frost = 0f
        exitPlayed = false
        Edge.stop()
        BarClock.release()
        // The list is the shade's again before its padding goes back.
        SheetLock.reset(barState())
        SheetList.hide()
        liftClock()
        panel?.get()?.setAnimationMatrix(null)
        panelMoved = false
        guardTitles(null)
        for (ref in listOf(wallView, pane, clockView)) ref?.get()?.visibility = View.GONE
        pane?.get()?.off()
        lockLook = false
        toolFrom = null
        toolTracker?.recycle()
        toolTracker = null
        forceClose = false
        // vivo is still putting its titles away (its status bar clock flies back from the header):
        // shown in this frame, the clock flashed big where the header stands. Shown once it is done,
        // unless a new sheet has hidden them again meanwhile; the return of an earlier sheet's,
        // still pending when a quick one opened and closed, is left to this one.
        val titles = hidden.toList()
        hidden.clear()
        val turn = ++titlesTurn
        val back = Runnable {
            if (phase == Phase.IDLE && turn == titlesTurn) {
                for (ref in titles) ref.get()?.setAnimationMatrix(null)
                SheetList.showHeading()
            }
        }
        if (panel?.get()?.postDelayed(back, TITLES_BACK_MS) != true) back.run()
        Cards.onSheet(false)
        ClearAll.onSheet(false)
        GlassStyleHook.sheet(false)
        // Gone with the control center on screen: its blur as vivo set it, no longer scaled.
        if (bgShare > 0f) {
            bgShare = 0f
            refreshBg()
        }
    }

    /**
     * The status bar's time stays on top of the sheet, as iOS keeps its status bar over the cover
     * sheet. vivo hides its status bar clock (alpha 0) while a copy of it (`fake_bar_clock`) flies
     * into its panel's header, and the sheet hides that copy: the time was gone. The status bar
     * itself lies under the shade's window, behind the pane's glass and the cards, so its clock is
     * drawn again in the shade window's overlay (over everything in it), where the status bar has
     * it and in its look. It is drawn again whenever the status bar draws (the minute changed, the
     * tint changed), and kept until vivo shows its own clock again once the sheet is gone. When the
     * Origin Island hides the clock, it is not drawn.
     */
    private object BarClock {
        private var host: WeakReference<View>? = null
        private var root: WeakReference<ViewGroup>? = null
        private var watched: WeakReference<View>? = null
        private var island: Any? = null
        private var islandHides: Field? = null
        private var alpha = 1f
        private var until = 0L
        private val at = IntArray(2)
        private val origin = IntArray(2)
        /** The lock screen look's share of the status bar, 0..1: its carrier label comes in place of the time ([lock]). */
        private var share = 0f
        /** The lock screen's carrier label (in vivo's hidden keyguard header) and the status bar's notification icons, hidden meanwhile. */
        private var carrier: WeakReference<View>? = null
        private var icons: WeakReference<View>? = null
        private var hiddenClock: WeakReference<View>? = null
        private val place = FloatArray(2)

        private val drawable = object : android.graphics.drawable.Drawable() {
            override fun draw(canvas: Canvas) = paint(canvas)
            override fun setAlpha(alpha: Int) = Unit
            override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit
            @Deprecated("Deprecated in Java")
            override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }
        private val redraw = Runnable { drawable.invalidateSelf() }
        /** The status bar drew: the shade's copy draws again, after it (not from inside its draw). */
        private val statusBarDrew = android.view.ViewTreeObserver.OnDrawListener {
            root?.get()?.let { it.removeCallbacks(redraw); it.post(redraw) }
        }
        /** Gone once vivo shows its own clock again (or after [BAR_CLOCK_BACK_MS]), unless a new sheet came. */
        private val back = object : Runnable {
            override fun run() {
                if (phase != Phase.IDLE) return
                val clock = host?.get()
                if (clock == null || clock.alpha >= 1f || !clock.isShown || SystemClock.uptimeMillis() >= until) detach()
                else root?.get()?.postDelayed(this, 16L)
            }
        }

        fun show(shade: View, lock: Boolean) {
            val rootView = shade.rootView as? ViewGroup ?: return
            val clock = runCatching {
                dependency(SPLIT_STATUS_BAR)?.let { it.javaClass.getField("mClock").get(it) as? View }
            }.onFailure { HookDiagnostics.event("CoverSheet", "NOT_FOUND", "status bar clock", it) }.getOrNull()
            if (clock == null) {
                detach()
                return
            }
            host = WeakReference(clock)
            if (root?.get() !== rootView) {
                detach()
                rootView.overlay.add(drawable)
                root = WeakReference(rootView)
            }
            rootView.removeCallbacks(back)
            drawable.setBounds(0, 0, rootView.width, rootView.height)
            val bar = clock.rootView
            if (watched?.get() !== bar) {
                watched?.get()?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnDrawListener(statusBarDrew)
                bar.viewTreeObserver.addOnDrawListener(statusBarDrew)
                watched = WeakReference(bar)
            }
            if (island == null) runCatching {
                island = dependency(ISLAND_POLICY)
                islandHides = island?.javaClass?.getField("mStatusBarHideForIsland")
            }.onFailure { HookDiagnostics.event("CoverSheet", "NOT_FOUND", "island clock hiding", it) }
            alpha = 1f
            share = 0f
            carrier = if (lock) SheetLock.carrier()?.let(::WeakReference) else null
            if (lock) hideIcons(bar, clock) else showIcons()
            drawable.invalidateSelf()
        }

        /**
         * The lock screen look: as on vivo's lock screen, the status bar shows the carrier label
         * where the time is and no notification icons ([value]: how far the sheet is down).
         */
        fun lock(value: Float) {
            if (value == share) return
            share = value
            drawable.invalidateSelf()
        }

        /** The status bar's notification icons and vivo's own time are hidden: the sheet draws its copy of the time as it comes ([paint]). */
        private fun hideIcons(bar: View, clock: View) {
            clock.setAnimationMatrix(NOTHING)
            hiddenClock = WeakReference(clock)
            val area = icons?.get()?.takeIf { it.rootView === bar } ?: find(bar, ICON_AREA)?.also { icons = WeakReference(it) } ?: return
            area.setAnimationMatrix(NOTHING)
        }

        private fun showIcons() {
            icons?.get()?.setAnimationMatrix(null)
            hiddenClock?.get()?.setAnimationMatrix(null)
            hiddenClock = null
        }

        /** The sheet's fade on the way to the control center. */
        fun fade(value: Float) {
            if (value == alpha) return
            alpha = value
            drawable.invalidateSelf()
        }

        fun release() {
            share = 0f
            carrier = null
            showIcons()
            val rootView = root?.get() ?: return detach()
            until = SystemClock.uptimeMillis() + BAR_CLOCK_BACK_MS
            rootView.removeCallbacks(back)
            rootView.post(back)
        }

        private fun detach() {
            root?.get()?.let {
                it.removeCallbacks(back)
                it.removeCallbacks(redraw)
                it.overlay.remove(drawable)
            }
            root = null
            watched?.get()?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnDrawListener(statusBarDrew)
            watched = null
            showIcons()
        }

        private fun paint(canvas: Canvas) {
            val rootView = root?.get() ?: return
            if (alpha <= 0f) return
            val time = alpha * (1f - share)
            val clock = host?.get()
            // vivo's own alpha 0 is the one the copy stands in for; hidden any other way, it stays hidden.
            if (time > 0f && clock != null && clock.isAttachedToWindow && clock.isShown &&
                !runCatching { islandHides?.getBoolean(island) == true }.getOrDefault(false)) {
                clock.getLocationOnScreen(at)
                rootView.getLocationOnScreen(origin)
                drawAt(canvas, rootView, clock, (at[0] - origin[0]).toFloat(), (at[1] - origin[1]).toFloat(), time)
            }
            // The label is laid out where the lock screen has it; its header is hidden over the unlocked phone.
            val label = carrier?.get()
            if (share > 0f && label != null && label.isAttachedToWindow && SheetLock.offset(label, rootView, place)) {
                drawAt(canvas, rootView, label, place[0], place[1], alpha * share)
            }
        }

        private fun drawAt(canvas: Canvas, rootView: View, view: View, x: Float, y: Float, alpha: Float) {
            val saved = if (alpha < 1f) {
                canvas.saveLayerAlpha(0f, 0f, rootView.width.toFloat(), rootView.height.toFloat(), (255 * alpha).toInt())
            } else {
                canvas.save()
            }
            canvas.translate(x, y)
            view.draw(canvas)
            canvas.restoreToCount(saved)
        }
    }

    /**
     * A swipe up from the very bottom of the open sheet closes it, as iOS's home bar does. The
     * windows over the shade's take the touches there (vivo's gesture bar `SideSlideGestureBar-
     * Bottom`, a gesture app's strip), and the shade never saw them. While the sheet is on, an
     * input monitor of its own (`InputMonitorCompat`, as SystemUI's and the launcher's gesture
     * monitors) watches every touch; one that starts at the bottom edge and passes the touch slop
     * going up is taken from those windows (`pilferPointers`: they get a cancel), and the sheet
     * follows it. Touches the shade window got are left to [swipe].
     */
    private object Edge {
        private var monitor: Any? = null
        private var receiver: Any? = null
        private var fromX = 0f
        private var fromY = Float.NaN
        private var taken = false
        private var slop = 0
        private var edge = 0f

        fun start(shade: View) {
            if (monitor != null) return
            val loader = loader ?: return
            runCatching {
                val type = Class.forName(INPUT_MONITOR, false, loader)
                val listener = Class.forName(INPUT_LISTENER, false, loader)
                val display = shade.display?.displayId ?: android.view.Display.DEFAULT_DISPLAY
                monitor = type.getConstructor(String::class.java, Int::class.javaPrimitiveType).newInstance("ZeroXWareCoverSheet", display)
                val events = java.lang.reflect.Proxy.newProxyInstance(listener.classLoader, arrayOf(listener)) { proxy, method, args ->
                    when (method.name) {
                        "onInputEvent" -> { (args?.getOrNull(0) as? MotionEvent)?.let(::touch); null }
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.getOrNull(0)
                        "toString" -> "ZeroXWareCoverSheetEdge"
                        else -> null
                    }
                }
                receiver = type.getMethod("getInputReceiver", android.os.Looper::class.java, Choreographer::class.java, listener)
                    .invoke(monitor, android.os.Looper.getMainLooper(), Choreographer.getInstance(), events)
                slop = android.view.ViewConfiguration.get(shade.context).scaledTouchSlop
                edge = shade.rootView.height - EDGE_DP * shade.resources.displayMetrics.density
            }.onFailure {
                HookDiagnostics.event("CoverSheet", "NOT_APPLIED", "bottom edge monitor", it)
                stop()
            }
        }

        fun stop() {
            fromY = Float.NaN
            taken = false
            val events = receiver
            val made = monitor
            receiver = null
            monitor = null
            runCatching { events?.javaClass?.getMethod("dispose")?.invoke(events) }
                .onFailure { HookDiagnostics.event("CoverSheet", "CALLBACK_ERROR", "bottom edge receiver", it) }
            runCatching { made?.javaClass?.getMethod("dispose")?.invoke(made) }
                .onFailure { HookDiagnostics.event("CoverSheet", "CALLBACK_ERROR", "bottom edge monitor", it) }
        }

        private fun touch(event: MotionEvent) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    taken = false
                    fromX = event.rawX
                    fromY = if (event.rawY >= edge && openOrOpening() && own.isNaN()) event.rawY else Float.NaN
                }
                MotionEvent.ACTION_MOVE -> {
                    if (taken) {
                        own = event.rawY
                        schedule()
                        return
                    }
                    if (fromY.isNaN()) return
                    // The shade window got this touch: swipe() follows it.
                    if (windowDown == event.downTime) {
                        fromY = Float.NaN
                        return
                    }
                    val dx = event.rawX - fromX
                    val dy = event.rawY - fromY
                    if (abs(dx) <= slop && abs(dy) <= slop) return
                    fromY = Float.NaN
                    if (dy >= 0f || abs(dx) >= abs(dy) || !openOrOpening() || !own.isNaN()) return
                    val pilfered = runCatching { monitor?.javaClass?.getMethod("pilferPointers")?.invoke(monitor) }
                        .onFailure { HookDiagnostics.event("CoverSheet", "CALLBACK_ERROR", "bottom edge pilfer", it) }.isSuccess
                    if (!pilfered) return
                    taken = true
                    followUp(event.rawY)
                    HookDiagnostics.applied("CoverSheet", "swipe up from the bottom edge")
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    fromY = Float.NaN
                    if (!taken) return
                    taken = false
                    letGo(event.rawY)
                }
            }
        }
    }

    /**
     * The lock screen wallpaper ([SheetWallpaper]), still and full screen, a little dimmed for the
     * clock (the dim is in the bitmaps). Coming in it is a blurred copy first that then comes into
     * focus ([setSharp]).
     */
    private class Wall(context: Context) : View(context) {
        init { keepColors(this) }

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val src = Rect()
        private val dst = RectF()
        private var sharp = -1f

        /** The pictures are drawn one over the other at their own alpha: no layer for the view's. */
        override fun hasOverlappingRendering() = false

        fun setSharp(value: Float) {
            if (value == sharp) return
            sharp = value
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val wallpaper = SheetWallpaper.bitmap
            val blurred = SheetWallpaper.blurred
            if (wallpaper == null) {
                canvas.drawColor(0xFF181819.toInt())
                if (SheetWallpaper.loading) postInvalidateDelayed(100L)
                return
            }
            if (sharp < 1f && blurred != null) {
                draw(canvas, blurred, w, h, 255)
                if (sharp > 0f) draw(canvas, wallpaper, w, h, (255 * sharp).toInt())
            } else {
                draw(canvas, wallpaper, w, h, 255)
            }
        }

        /** Fills the screen, keeping the picture's proportions (vivo's crop starts at its left). */
        private fun draw(canvas: Canvas, picture: Bitmap, w: Float, h: Float, alpha: Int) {
            val scale = max(w / picture.width, h / picture.height)
            val sw = (w / scale).toInt()
            val sh = (h / scale).toInt()
            val top = ((picture.height - sh) / 2).coerceAtLeast(0)
            src.set(0, top, sw, top + sh)
            dst.set(0f, 0f, w, h)
            paint.alpha = alpha
            canvas.drawBitmap(picture, src, dst, paint)
        }
    }

    /**
     * The pane of glass, the whole sheet: vivo's glass material (as on its folders) bending and
     * tinting what lies under the shade, with the date and a big clock where iOS puts them. Over the
     * wallpaper ([setLook] shown 1) the glass is gone and the clock is solid; going up with the
     * wallpaper kept, the glass comes back over it ([setLook] frost).
     */
    private class Pane(context: Context) : View(context) {
        init { keepColors(this) }

        private val density = resources.displayMetrics.density

        private var wall = -1f
        private var frost = 0f
        /** vivo's fade of the panel on its way to the control center, which the whole pane follows. */
        private var faded = 1f
        /**
         * The glass is set up: unseen it is dropped, as vivo's material keeps sampling and blurring
         * at alpha 0, and set up again in the frame it comes back.
         */
        private var glassOn = false
        /** Whether the glass was set up for the dark theme. */
        private var glassNight = false
        private var glassAlpha = 0f
        private var dateText = ""
        private var timeText = ""
        private var textMinute = -1L
        private var lift = 0f
        private var clockAlpha = 1f
        /** Where the date and the time were drawn last, in the pane's drawing (below its reach above the screen); empty while the anime clock is on. */
        val dateBox = RectF()
        val timeBox = RectF()
        private val datePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, 600, false)
            setShadowLayer(6f * density, 0f, 1f * density, 0x33000000)
        }
        private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, 700, false)
            setShadowLayer(10f * density, 0f, 2f * density, 0x33000000)
        }

        /**
         * How far the pane reaches above the screen (its translation and drawing are shifted by it),
         * so the glass's top edge and corners never come into view.
         */
        var extra = 0
            private set

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            extra = (measuredHeight * PANE_ABOVE_SHARE).toInt()
            setMeasuredDimension(measuredWidth, measuredHeight + extra)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            // Its region is the whole view: set up again for the new size.
            if (glassOn) glass(glassAlpha, force = true)
        }

        /**
         * [shown]: the wallpaper's presence (the glass gives way to it); [frost]: the glass over the
         * kept wallpaper going up; [fade]: vivo's fade of the panel.
         */
        fun setLook(shown: Float, frost: Float, fade: Float) {
            alpha = fade
            if (fade == faded && frost == this.frost && (shown == wall || (abs(shown - wall) < 0.02f && shown > 0f && shown < 1f))) return
            wall = shown
            this.frost = frost
            faded = fade
            glass(max(1f - shown, frost) * fade)
            invalidate()
        }

        /** Shows the glass at [alpha], setting it up when it comes back (or the theme changed), dropping it unseen. */
        private fun glass(alpha: Float, force: Boolean = false) {
            glassAlpha = alpha
            if (alpha <= 0f || width <= 0 || height <= 0) {
                off()
                return
            }
            val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            if (!glassOn || glassNight != night || force) {
                glassOn = Glass.apply(this, CORNER_DP * density, night)
                glassNight = night
            }
            Glass.alpha(this, alpha)
        }

        /** Drops the glass; the next [setLook] sets it up again. */
        fun off() {
            if (glassOn) {
                Glass.clear(this)
                glassOn = false
            }
            if (visibility != View.VISIBLE) wall = -1f
        }

        private val ticker = object : Runnable {
            override fun run() {
                invalidate()
                postDelayed(this, 60_000L - System.currentTimeMillis() % 60_000L + 50L)
            }
        }

        /** The clock ticks only while the sheet is on screen: the pane stays in the holder, gone, between sheets. */
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            removeCallbacks(ticker)
            if (isVisible) post(ticker)
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(ticker)
            super.onDetachedFromWindow()
        }

        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            textMinute = -1L
        }

        /** The clock [up] px higher than its place, [alpha] of it left. */
        fun lift(up: Float, alpha: Float) {
            lift = up
            clockAlpha = alpha
            if (!lockLook && !SettingCache.on(ANIME)) invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            // The anime clock is a view of its own over the pane; the lock screen look has the lock screen's clock.
            if (lockLook || SettingCache.on(ANIME)) {
                dateBox.setEmpty()
                timeBox.setEmpty()
                return
            }
            if (clockAlpha <= 0f) return
            canvas.translate(0f, extra - lift)
            drawClock(canvas, width.toFloat(), 1f - wall.coerceIn(0f, 1f))
        }

        /** Over the clear pane the clock is glassy (see-through), over the wallpaper solid. */
        private fun drawClock(canvas: Canvas, w: Float, clear: Float) {
            datePaint.alpha = (255 * (1f - 0.2f * clear) * clockAlpha).toInt()
            timePaint.alpha = (255 * (1f - 0.3f * clear) * clockAlpha).toInt()
            // Formatted once a minute: the pane redraws on every step of the wallpaper's fade.
            val minute = System.currentTimeMillis() / 60_000L
            if (minute != textMinute) {
                textMinute = minute
                val now = Date()
                val locale = resources.configuration.locales[0] ?: Locale.getDefault()
                dateText = DateFormat.format(DateFormat.getBestDateTimePattern(locale, "EEEEdMMMM"), now).toString()
                    .replaceFirstChar { if (it.isLowerCase()) it.titlecase(locale) else it.toString() }
                timeText = DateFormat.format(if (DateFormat.is24HourFormat(context)) "H:mm" else "h:mm", now).toString()
            }
            val date = dateText
            val time = timeText
            // Where iOS has them: the date under the camera, the time below it, ending above the
            // first notification ([FIRST_ROW_DP]). Sized by [CLOCK_SCALE] from the date's top; a
            // bigger clock moves the list down.
            val scale = clockScale()
            datePaint.textSize = DATE_DP * scale * density
            timePaint.textSize = TIME_DP * scale * density
            timePaint.letterSpacing = -0.02f
            val dateBaseline = (DATE_BASELINE_DP - DATE_DP * DATE_CAP * (1f - scale)) * density
            val timeBaseline = dateBaseline + TIME_GAP_DP * scale * density + timePaint.textSize * DIGIT_HEIGHT
            canvas.drawText(date, w / 2f, dateBaseline, datePaint)
            canvas.drawText(time, w / 2f, timeBaseline, timePaint)
            // Where they are, for a tap on them.
            val dateHalf = datePaint.measureText(date) / 2f
            dateBox.set(w / 2f - dateHalf, dateBaseline - datePaint.textSize * DATE_CAP, w / 2f + dateHalf, dateBaseline + datePaint.textSize * 0.25f)
            val timeHalf = timePaint.measureText(time) / 2f
            timeBox.set(w / 2f - timeHalf, timeBaseline - timePaint.textSize * DIGIT_HEIGHT, w / 2f + timeHalf, timeBaseline)
        }
    }

    /**
     * Notification cards on the sheet look as on the lock screen. The sheet's wallpaper lies in a
     * window behind the shade's, as the lock screen's does, so the cards keep vivo's content type 2
     * (what lies behind the window) and only their look changes: vivo sets a card up for its shade
     * with vivo's static `applyBlur(card)` (the smooth glass style 414) and for
     * its lock screen with `applyBlur(card, fullAodAmount)` (its lock screen glass, 4 blur passes,
     * the lock screen's dynamic colours), with the amount at 1 while the phone is awake. On the sheet
     * the shade set-up gives the lock screen one instead, the cards set up before are switched
     * when the sheet comes, and all go back to the shade look when it is gone. Heads-up cards
     * (background type 1) have a set-up of their own and keep it.
     */
    private object Cards {
        /**
         * Where vivo's static `applyBlur` set-ups lie: one class up to 17.1.13.6; from 17.1.13.26
         * R8 merged them into unrelated classes (the shade one into `AppScaleBlacklist`, the lock
         * screen one into `PluginCapsule`), so each is looked up in all of them by signature.
         */
        private val LOOKS = listOf(
            "com.vivo.fastrenderengine.utils.e",
            "com.vivo.keyguard.unlockanim.AppScaleBlacklist",
            "com.vivo.systemui.plugin.PluginCapsule",
        )
        private const val CARD = "com.android.systemui.statusbar.notification.row.NotificationBackgroundView"
        /** The card's full AOD amount while the phone is awake. */
        private const val AWAKE = 1f

        private var shadeLook: Method? = null
        private var lockLook: Method? = null
        private var backgroundType: Method? = null
        private var onSheet = false
        /**
         * The cards on this sheet wear the home screen's glass under Like Apple ([GlassStyleHook.shellPane]).
         * Not in the lock screen look: those masks tone the glass by what lies behind it alone, and
         * the expanded list over the light top of the wallpaper came out lighter than the stack (the
         * user, build 542); the cards keep vivo's lock screen glass, as on its lock screen.
         */
        private var shell = true
        /** The shade's cards (vivo set them up for it), and whether they have the lock screen look now. */
        private val cards = java.util.WeakHashMap<View, Boolean>()

        fun install(loader: ClassLoader) {
            runCatching {
                val card = Class.forName(CARD, false, loader)
                val looks = LOOKS.mapNotNull { runCatching { Class.forName(it, false, loader) }.getOrNull() }
                fun look(vararg types: Class<*>?) = looks.firstNotNullOfOrNull { type ->
                    runCatching { type.getDeclaredMethod("applyBlur", *types) }.getOrNull()
                        ?.takeIf { java.lang.reflect.Modifier.isStatic(it.modifiers) }
                }?.apply { isAccessible = true } ?: throw NoSuchMethodException("applyBlur(${types.joinToString { it?.simpleName.toString() }})")
                val shade = look(card)
                lockLook = look(card, Float::class.javaPrimitiveType)
                backgroundType = runCatching { card.getMethod("getBackgroundType") }.getOrNull()
                shadeLook = shade
                HookBridge.hookMethod(shade, object : DiagnosticHook() {
                    override fun beforeSafe(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: param.args[0] as? View ?: return
                        cards[view] = onSheet
                        // On the sheet the card is the home screen's glass (under Like Apple).
                        GlassStyleHook.shellPane(view, onSheet && shell)
                        if (onSheet) param.result = lockLook?.invoke(null, view, AWAKE)
                    }
                })
                val content = runCatching {
                    Class.forName("com.vivo.blur.VivoNotificationBlurController", false, loader).getMethod("getContentType").invoke(null)
                }.getOrNull()
                HookDiagnostics.event("CoverSheet", "REGISTERED", "card looks in ${shade.declaringClass.name}/${lockLook?.declaringClass?.name} (lock screen content type $content)")
            }.onFailure { HookDiagnostics.event("CoverSheet", "NOT_FOUND", "card looks", it) }
        }

        fun onSheet(on: Boolean, shellGlass: Boolean = true) {
            if (onSheet == on) return
            onSheet = on
            if (on) shell = shellGlass
            // Detached cards too: a row out of the list keeps its look and may come back into it.
            for ((card, lock) in cards.entries.toList()) {
                if (lock == on) continue
                runCatching {
                    // A card vivo set up for the shade since may have become a heads-up one.
                    if (backgroundType?.invoke(card) != 0) return@runCatching
                    GlassStyleHook.shellPane(card, on && shell)
                    if (on) lockLook?.invoke(null, card, AWAKE) else shadeLook?.invoke(null, card)
                    cards[card] = on
                    card.invalidate()
                }.onFailure { HookDiagnostics.event("CoverSheet", "CALLBACK_ERROR", "card look", it) }
            }
        }
    }

    /**
     * vivo's button that clears the notifications is glass of what lies under it in the shade's own
     * window (content type 1 drawn on the window's underlay: `setMaterial(style, 1)` and
     * `setMaterialDrawOnHwUnderlay`, its icon too). On the sheet the wallpaper is a window of its
     * own behind the shade's and the holder blur is held at 0: with no card behind it the button
     * had nothing to bend and was clear. On the sheet vivo's own set-up of the button
     * (`updateBlurVisible`) gives it glass of what lies behind the window, as the cards; once the
     * sheet is gone it is set up as vivo has it.
     */
    private object ClearAll {
        private const val BUTTON = "com.vivo.systemui.statusbar.ui.NotificationClearAllImageView"
        private const val BUILDER = "com.spacesystem.materialsdk.Builder"
        private const val DELEGATOR = "com.vivo.blur.VivoMaterialBlurDelegator"
        private const val IN_WINDOW = 1
        private const val BEHIND_WINDOW = 2

        private var setUp: Method? = null
        private var onSheet = false
        /** vivo sets a button up while the sheet is on: its in-window glass becomes glass of what lies behind the window. */
        private var behind = false
        private val buttons = java.util.WeakHashMap<View, Boolean>()

        fun install(loader: ClassLoader) {
            runCatching {
                val button = Class.forName(BUTTON, false, loader)
                val update = button.getMethod("updateBlurVisible")
                val builder = Class.forName(BUILDER, false, loader)
                val delegator = Class.forName(DELEGATOR, false, loader)
                val int = Int::class.javaPrimitiveType
                val material = builder.getMethod("setMaterial", int, int)
                val force = delegator.getMethod("setMaterialForce", View::class.java, int, int)
                val underlay = delegator.getMethod("setMaterialDrawOnHwUnderlay", View::class.java, Boolean::class.javaPrimitiveType)
                HookBridge.hookMethod(update, object : DiagnosticHook() {
                    override fun beforeSafe(param: MethodHookParam) {
                        (param.thisObject as? View)?.let { buttons[it] = onSheet }
                        behind = onSheet
                    }

                    override fun afterSafe(param: MethodHookParam) {
                        behind = false
                    }
                })
                // Glass mode (Builder.setMaterial(style, 1)) and plain blur (setMaterialForce(view, 0, 1)).
                HookBridge.hookMethod(material, object : DiagnosticHook() {
                    override fun beforeSafe(param: MethodHookParam) {
                        if (behind && param.args[1] == IN_WINDOW) param.args[1] = BEHIND_WINDOW
                    }
                })
                HookBridge.hookMethod(force, object : DiagnosticHook() {
                    override fun beforeSafe(param: MethodHookParam) {
                        if (behind && param.args[2] == IN_WINDOW) param.args[2] = BEHIND_WINDOW
                    }
                })
                HookBridge.hookMethod(underlay, object : DiagnosticHook() {
                    override fun beforeSafe(param: MethodHookParam) {
                        if (behind && param.args[1] == true) param.args[1] = false
                    }
                })
                setUp = update
            }.onFailure { HookDiagnostics.event("CoverSheet", "NOT_FOUND", "clear all button look", it) }
        }

        fun onSheet(on: Boolean) {
            if (onSheet == on) return
            onSheet = on
            val update = setUp ?: return
            for ((button, look) in buttons.entries.toList()) {
                if (look == on) continue
                runCatching {
                    update.invoke(button)
                    button.invalidate()
                }.onFailure { HookDiagnostics.event("CoverSheet", "CALLBACK_ERROR", "clear all button look", it) }
            }
        }
    }

    /**
     * vivo's glass material on the pane, set up as the launcher sets up its glass folders and icons
     * (its glass theme): content type 2 (what lies behind the shade's window: the app or the home
     * screen), the lens of 140 / 60, a light inner edge, the theme's tint layers over a barely
     * blurred backdrop, refreshed at 120 fps (left at vivo's default the glass lags behind the
     * moving pane and looks jerky) with 4 blur passes. The region is the whole view, so it moves
     * with the pane.
     */
    private object Glass {
        private val f = Float::class.javaPrimitiveType!!
        private val i = Int::class.javaPrimitiveType!!
        private var alphaSetter: Method? = null
        private var alphaAsked = false

        fun apply(view: View, radius: Float, night: Boolean): Boolean = runCatching {
            fun call(name: String, vararg args: Any) {
                val types = args.map { if (it is Float) f else i }.toTypedArray()
                View::class.java.getMethod(name, *types).invoke(view, *args)
            }
            GlassStyleHook.shellPane(view)
            View::class.java.getMethod("setMaterial", i, i).invoke(view, 0, 2)
            runCatching { call("setMaterialFPS", 120) }
                .onFailure { HookDiagnostics.event("CoverSheet", "NOT_FOUND", "View.setMaterialFPS", it) }
            runCatching { call("chooseMaterialBlurIteration", 4) }
            call("setGlassEffectCustomized", 140f, 60f)
            call("setGlassEffectInnerStrokeLight", -1, 0.45f, 0f, 1f, 1f, 4, 0.4f)
            if (night) {
                call("setMaterialCustomized", 0.02f, 40f, 0x000000, 0.35f, 2, 0xBFBFBF, 0.08f, 0, 0xFFFFFF, 0f, 0, 1f, 0)
            } else {
                call("setMaterialCustomized", 0.02f, 20f, 0xE6E6E6, 0.1f, 0, 0x262626, 0.1f, 7, 0xFFFFFF, 0f, 0, 1f, 0)
            }
            call("setMaterialCornerRadius", radius)
            View::class.java.getMethod("setMaterialRegion", RectF::class.java, f)
                .invoke(view, RectF(0f, 0f, view.width.toFloat(), view.height.toFloat()), radius)
            view.invalidate()
        }.onFailure { HookDiagnostics.event("CoverSheet", "NOT_APPLIED", "pane glass material", it) }.isSuccess

        /** Drops the material: unseen it would still sample and blur on every frame. */
        fun clear(view: View) {
            runCatching { View::class.java.getMethod("clearMaterial").invoke(view) }
                .onFailure { HookDiagnostics.event("CoverSheet", "CALLBACK_ERROR", "pane glass off", it) }
        }

        /** The material is drawn past View.alpha and has an alpha of its own; the view's own drawing keeps its alpha. */
        fun alpha(view: View, alpha: Float) {
            if (!alphaAsked) {
                alphaAsked = true
                alphaSetter = runCatching { View::class.java.getMethod("setMaterialAlpha", f) }.getOrNull()
            }
            alphaSetter?.let { runCatching { it.invoke(view, alpha.coerceIn(0f, 1f)) } }
        }
    }
}
