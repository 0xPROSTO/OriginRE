package zrx.zeroxware.applaunch

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.hardware.HardwareBuffer
import android.os.Handler
import android.os.HandlerThread
import android.os.Parcel
import android.os.Process
import android.view.AttachedSurfaceControl
import android.view.Choreographer
import android.view.RoundedCorner
import android.view.SurfaceControl
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import zrx.zeroxware.app.TYPED_MAX
import zrx.zeroxware.app.inset
import zrx.zeroxware.app.int
import zrx.zeroxware.app.on
import zrx.zeroxware.app.t
import zrx.zeroxware.app.typed
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.SettingCache
import zrx.zeroxware.glass.GlassIconMaterial
import zrx.zeroxware.launcher.LauncherNames
import zrx.zeroxware.launcher.ShakeToFall

/**
 * App open and close as a genie, like ColorOS 16 and iOS: the window pours out of the icon, its
 * far end running ahead while its end at the icon stays narrow, and goes back into the icon the
 * same way. Plus the length of vivo's app open and close animations.
 *
 * vivo's launcher draws no frame of these animations: it hands the start and end rects and the
 * springs to SurfaceFlinger (`AnimationServer`, [LauncherNames.animationServer]), which moves the
 * app's leash on its side and answers with a handle. Ending, cancelling, reversing an open into a
 * close and the recents gesture taking the window over are further calls with that handle, and
 * SurfaceFlinger reports the end through the transition's callback binder. All of that stays
 * vivo's. SurfaceFlinger can only move, scale and crop the window, not bend it (its deform shader
 * has fixed shapes, and bending it from here each frame runs out of step with its own clock), so
 * the genie is drawn here, the way HyperSpring draws it on HyperOS:
 *
 * - [GenieLayer], a layer of the launcher's window above all it draws, shows the window bent; the
 *   real windows (vivo's stand-in, the app's leash) are hidden meanwhile, and vivo's icon over the
 *   window (`IconAnimData`, drawn by SurfaceFlinger) is switched off.
 * - Its timing is vivo's own: the springs are solved here frame by frame from the parameters vivo
 *   sent. Its shape keeps to the screen: every edge goes between the icon's and the screen's.
 * - The content is vivo's stand-in (its snapshot buffer) at the start of an open, then captures of
 *   the app's leash; a close captures the window once. The icon is vivo's icon picture.
 * - An open hands over to the real window when it fills the screen; a close lands on the icon and
 *   keeps it until the launcher shows its own icon again. The recents gesture, a cancel or anything
 *   unexpected give the real window back at once.
 */
internal object AppLaunchMotion {
    const val SETTING = "zeroxware_app_genie"
    /** 0: dock icons only, as on ColorOS; 1: every home screen icon. */
    const val SETTING_SCOPE = "zeroxware_app_genie_scope"
    /** How much the window bends, percent. */
    const val SETTING_STRENGTH = "zeroxware_app_genie_strength"
    const val STRENGTH_DEFAULT = 100
    val STRENGTHS = 25..200
    /** Length of vivo's app open and close animations, percent of vivo's own. */
    const val SETTING_DURATION = "zeroxware_app_anim_duration"
    const val DURATION_DEFAULT = 100
    val DURATIONS = 50..200
    /** Shorter than this the animation is a blink vivo's own timing does not keep up with. */
    val DURATIONS_TYPED = 10..TYPED_MAX
    /**
     * How a close goes into the icon, percent: 0 bends it into a funnel like the open (macOS), 100
     * tilts it like a card with straight sides (iOS; [GenieLayer.Frame.tilt]).
     */
    const val SETTING_TILT = "zeroxware_app_genie_tilt"
    const val TILT_DEFAULT = 100
    val TILTS = 0..100
    /** Past 100 the sides bend outward; further than this they cross. */
    val TILTS_TYPED = 0..300
    /** How much a closing window's content bunches up toward its narrow end, percent ([GenieLayer.Frame.perspective]). */
    const val SETTING_PERSPECTIVE = "zeroxware_app_genie_perspective"
    const val PERSPECTIVE_DEFAULT = 70
    val PERSPECTIVES = 0..100
    /**
     * How much of its tilt a close keeps down to the icon, percent: 0 straightens it out early (its
     * powers from 0.4 of the width's growth on, [CLOSE_CALM]; in v2 its rows from 0.48,
     * [CLOSE_BEND_HELD]), 100 keeps it until the last frames turn it into the icon.
     */
    const val SETTING_HOLD = "zeroxware_app_genie_hold"
    const val HOLD_DEFAULT = 70
    val HOLDS = 0..100
    /**
     * How much of the swipe's speed a close from the gesture keeps, percent (0: from rest), from an
     * open app and from one still opening alike.
     */
    const val SETTING_THROW = "zeroxware_app_genie_throw"
    const val THROW_DEFAULT = 100
    val THROWS = 0..200
    /**
     * Which close: [STYLE_V1] is 2.4.0's (build 456): the card keeps its tilt to the last frames and
     * the icon comes in at its own proportions in the card's middle as the card fades around it;
     * [STYLE_V2] flies into the icon more softly and turns into it in its own outline. Opens are the same.
     */
    const val SETTING_STYLE = "zeroxware_app_genie_style"
    const val STYLE_V1 = 1
    const val STYLE_V2 = 2
    const val STYLE_DEFAULT = STYLE_V2

    private const val TAG = "AppLaunchMotion"
    /** `Transition.a` of an icon transition (vivo's `WIN_TOF_ICON`). */
    private const val TYPE_ICON = 1
    private const val ACTIVITY_HOME = 2
    /** Icons whose centre sits below this share of the screen height are in the dock. */
    private const val DOCK_LINE = 0.8f
    /** Genie intensity at 100 %, and how far the far end leads and the near end lags per unit of it. */
    private const val INTENSITY = 2.2f
    private const val LEAD = 0.35f
    private const val LAG = 0.6f
    /** A closing window's far end leads less, so it shrinks more in proportion. */
    private const val CLOSE_RISE = 0.35f
    /**
     * How much of the open's lag the end at the icon keeps in a v2 close (its rows and its edge). With
     * all of it (v1, to 465) the rows at a dock icon were nearly the icon's width by half the close,
     * under a top twice as wide: the card looked sucked into the icon instead of flying into it; half
     * of it (467) still pulled. The far end's rows lead as the open's: the card's top stays wide, so
     * it still tilts (467 took half of that too, and the tilt showed less).
     */
    private const val CLOSE_PULL = 0.3f
    /** Below this growth the shape turns into the icon's rect. */
    private const val NEAR_ICON = 0.12f
    /**
     * A v2 card tilting into the icon straightens evenly at the end of its close: its rows unbend
     * from this width growth at a 100 % hold ([SETTING_HOLD]), [CLOSE_BEND_SPAN] earlier per unit not
     * held (0.2 at the default 70 %), down to the landing, as the growth to the power
     * [CLOSE_BEND_POWER] (about the time left on vivo's width spring). From 0.3 (465–467) the tilt
     * was mostly gone by the time the icon came in.
     */
    private const val CLOSE_BEND_HELD = 0.08f
    private const val CLOSE_BEND_SPAN = 0.4f
    private const val CLOSE_BEND_POWER = 0.6f
    /** However far past 100 % the tilt is held, it is gone below this much width growth. */
    private const val CLOSE_BEND_LEAST = 0.02f
    /**
     * The genie's height grows as its width to this power: wide before tall on the way out, short
     * before narrow on the way back, as HyperOS's window in HyperSpring's video.
     */
    private const val TALL_LAG = 1.6f
    /**
     * Below this width growth a close calms down: the funnel and the height's lag ease off to none
     * at the icon, and the last frames are the window shrinking into it, as on iOS, not sucked in.
     */
    private const val CLOSE_CALM = 0.4f
    /**
     * A close lands once its width spring is this close to the icon: the spring's tail (from 0.05 on
     * it takes ~100 ms) would otherwise creep the icon the last ~50 px into its place.
     */
    private const val LAND_EARLY = 0.03f
    /**
     * How much faster SurfaceFlinger's window rises after the recents gesture than vivo's centre-Y
     * speed says. The launcher divides the finger's speed by a ratio from its config before sending
     * it (`n.e.p0`), and on the X300 the stock window still leaves at ~3100–3400 px/s up for the
     * −739 px/s it gets (Gmail in the grid and Chrome in the dock, fitted on screen recordings to
     * within 14–21 px over the first ~140 ms): it hangs up there for ~60 ms before it comes down.
     * Its sideways speed (`n.e.o0`) shows as sent.
     */
    private const val RISE = 4.4f
    /** The fastest a thrown window's centre starts, px/s (vivo clamps the width's at 10 000). */
    private const val FASTEST_CENTRE = 10_000f
    /**
     * The first leg starts at the genie's first frame, on the icon, and its clock speeds up from 0
     * to real time over this long (vivo's time): the window leaves the icon instead of showing up
     * a fifth of the way out.
     */
    private const val EASE_IN_MS = 40f
    /** Icon height (share of the screen) between which the funnel turns from narrowing down to up. */
    private const val FLIP_LO = 0.4f
    private const val FLIP_HI = 0.6f
    /** Width growth over which the genie turns from icon to app: early in an open, late in a close. */
    private const val OPEN_MIX_START = 0.12f
    private const val OPEN_MIX_END = 0.02f
    private const val CLOSE_MIX_START = 0.14f
    private const val CLOSE_MIX_END = 0.03f
    /** v1's: the icon comes in at its own proportions in the card's middle ([GenieLayer.Frame.iconFit] 0). */
    private const val CLASSIC_MIX_START = 0.18f
    private const val CLASSIC_MIX_END = 0.05f
    /**
     * A v2 close's outline closes in on the icon's proportions from this width growth on, to the
     * landing. From 0.24 with the icon from 0.2 (458–467) it turned into the icon ~40–60 ms before
     * v1 did, a third of the close: by half the way down to the dock it was a short, square card.
     */
    private const val CLOSE_SHAPE_START = 0.15f
    /**
     * A v2 close after the gesture lets go of vivo's centre ([Run.follow]) once that is this close to
     * the icon's (share of the screen's height, ~240 px on the X300).
     */
    private const val FOLLOW_LET_GO = 0.09f
    /**
     * An open with no picture of the window yet (a cold start) shows a splash: the app's background
     * with the icon at its own size in the middle. The background fills in over this much growth.
     */
    private const val SPLASH_FILL = 0.1f
    /** A reversed animation blends the open and close shapes over this long. */
    private const val TURN_MS = 150f
    /** A new capture fades in over the old content over this long. */
    private const val CONTENT_FADE_MS = 110f
    /** Once its slowest edge has come this far an open looks done: the real window fades in over the genie. */
    private const val SETTLED = 0.985f
    /** After that the genie stays under the real window until SurfaceFlinger ends, plus this. */
    private const val HANDOVER_TAIL_MS = 40L
    private const val HANDOVER_LONGEST_MS = 600L
    /** SurfaceFlinger's frame of the same vsync is this far ahead of the genie's (measured on the X300). */
    private const val SF_LEAD_MS = 8f
    /** vivo's morph picture is the icon's if it came this recently. */
    private const val PICTURE_FRESH_MS = 3000L
    /** How far vivo's picture may be off the icon's proportions before it counts as filled ([iconPart]). */
    private const val PICTURE_FILL_SLACK = 3f
    private const val PICTURE_FILL_SHARE = 0.03f
    /** Under this growth a closing window has landed on the icon. */
    private const val LANDED = 0.02f
    /** A landed close keeps the icon this long after SurfaceFlinger ends, until the launcher draws its own. */
    private const val LAND_HOLD_MS = 60L
    /** A close SurfaceFlinger ended before the genie landed waits for it at most this long... */
    private const val LAND_WAIT_MS = 220L
    /**
     * ...though not before this, at duration scale 1: vivo may end a close early (the next app,
     * a cancel at 100–250 ms), and a swipe's genie lands at 400–550 ms.
     */
    private const val LAND_BY_MS = 650f
    private const val CAPTURE_EVERY_MS = 110L
    /** The first capture of a new app window waits this long after vivo swaps it in. */
    private const val FIRST_CAPTURE_DELAY_MS = 80L
    /** vivo's call to SurfaceFlinger waits at most this long for the genie's first frame. */
    private const val FIRST_FRAME_WAIT_MS = 40L
    /** Captures while the window grows are made at this scale: it moves, and they come often. */
    private const val CAPTURE_SCALE = 0.5f
    /** Upper bound on a run, at duration scale 1. */
    private const val LONGEST_MS = 3000f
    /** vivo's END_LAST_APP_WINDOW, END_WINDOW_ANIM and CANCEL_ANIMATION to SurfaceFlinger. */
    private val ENDING_EVENTS = setOf(1, 2, 3)
    private const val EVENT_CANCEL = 3
    /**
     * An open SurfaceFlinger lets go of before the genie handed it over (recents, a cancel): whoever
     * takes the window shows it a few frames later, and the genie's last frame stays under it this long.
     */
    private const val LET_GO_HOLD_MS = 50L
    /**
     * vivo breaks an animation to start the next one from where the window is (a tap on the icon
     * while it closes, home while it opens): the genie keeps its last frame this long for the next
     * transition to go on from, then gives the window back.
     */
    private const val BREAK_WAIT_MS = 150L
    /**
     * The recents gesture taking an open over holds the genie for the close it throws home: that
     * comes 60–110 ms later on a quick swipe, up to ~350 ms while another close still flies (the
     * genie goes with the card meanwhile). Held longer (the finger stays), the card shows.
     */
    private const val HOLD_WAIT_MS = 450L
    /**
     * A held genie gives its card back over this long when the finger stays (into the recents): the
     * card comes in over the first [BACK_CARD_PART] of it, the genie, still on the card, fades over
     * the last [BACK_GENIE_PART]. Whichever is on top, there is no see-through moment between them.
     */
    private const val BACK_MS = 220f
    private const val BACK_CARD_PART = 0.55f
    private const val BACK_GENIE_PART = 0.7f
    /** The card's own updates stop this long before [reapplyCard] brings it in instead, ms. */
    private const val CARD_QUIET_MS = 12L
    /**
     * The give-back fade waits for vivo's card to all but stand: a move under this between two of
     * its updates, px, no update for [BACK_SETTLE_QUIET_MS], or [BACK_SETTLE_MS] at most.
     */
    private const val BACK_SETTLE_PX = 4f
    private const val BACK_SETTLE_QUIET_MS = 40L
    private const val BACK_SETTLE_MS = 300L
    /**
     * The given-back genie fits onto vivo's card over this long, ms; the fade may start
     * [BACK_FIT_LEAD_MS] before that, while the genie is still opaque ([BACK_GENIE_PART]).
     */
    private const val BACK_FIT_MS = 180L
    private const val BACK_FIT_LEAD_MS = 50L
    /**
     * A held genie goes along with a card growing from a point once the card has this share of its
     * width; it glides onto where vivo's card from its rect would have taken it over [CARD_CATCH_MS].
     */
    private const val CARD_CATCH = 0.9f
    private const val CARD_CATCH_MS = 110f
    /**
     * The longest the held genie waits for that card, ms: a card going into the recents may never
     * get its width (a genie grown nearly to the screen before the window showed, a card of some
     * 0.7 of it), and the genie would stand still over a hidden card until it is given back.
     */
    private const val CARD_WAIT_MS = 200L
    /** A circle's inset along the diagonal of its corner, per unit of radius (1 - 1/sqrt 2). */
    private const val DIAGONAL_INSET = 0.2929f
    private const val CLEAR_WINDOWS_KEPT = 8
    /** Where the window's alpha is in what upSlideInterrupt returns. */
    private val INTERRUPT_ALPHAS = listOf(5, 15)
    /** applyCurrentTaskBounds(springProgress, angle, bounds, appBounds, insets, realInsets, radius, alpha, ...): the alpha. */
    private const val CARD_ALPHA = 7
    /** ... and the rect it puts the window in (`appBounds`, `setCurrentRect`). */
    private const val CARD_RECT = 3
    /** Where the rects (left, top, right, bottom) are in that state; the gesture's card starts from the second. */
    private val INTERRUPT_RECTS = listOf(0, 10)
    /** The callback binder's onAnimationFinished. */
    private const val CALLBACK_FINISHED = 1
    /**
     * Runs whose springs and SurfaceFlinger's progress go to the log, to check the genie keeps step,
     * while [SETTING_TRACE] is 1 (`settings put global zeroxware_app_genie_trace 1`): each traced frame
     * asks SurfaceFlinger for its progress.
     */
    private const val TRACED_RUNS = 6
    private const val SETTING_TRACE = "zeroxware_app_genie_trace"
    /** A broken genie whose timers never ended it goes after this long. */
    private const val BROKEN_LONGEST_MS = 2000L
    /** Idle layers give their buffers and window pictures back after this long. */
    private const val TRIM_IDLE_MS = 15_000L

    private val installed = AtomicBoolean(false)
    private val announced = AtomicBoolean(false)
    private val traced = AtomicInteger(0)
    private val skips = AtomicInteger(0)

    // ---------------------------------------------------------------------------------------
    // Springs

    /** A damped spring: natural frequency (rad/s), damping ratio, start delay (ms). */
    private class Spring(val omega: Float, val zeta: Float, val delayMs: Float) {
        /** Distance from the goal after [t] seconds when it starts [d0] away moving at [v0]. */
        fun displacement(d0: Float, v0: Float, t: Float): Float {
            if (t <= 0f) return d0
            val w = omega
            return when {
                zeta < 0.999f -> {
                    val wd = w * sqrt(1f - zeta * zeta)
                    exp(-zeta * w * t) * (d0 * cos(wd * t) + (v0 + zeta * w * d0) / wd * sin(wd * t))
                }
                zeta <= 1.001f -> exp(-w * t) * (d0 + (v0 + w * d0) * t)
                else -> {
                    val root = sqrt(zeta * zeta - 1f)
                    val r1 = -w * (zeta - root)
                    val r2 = -w * (zeta + root)
                    val a = (v0 - r2 * d0) / (r1 - r2)
                    a * exp(r1 * t) + (d0 - a) * exp(r2 * t)
                }
            }
        }

        override fun toString() = "w=%.1f z=%.2f d=%.0f".format(omega, zeta, delayMs)

        companion object {
            val DEFAULT = Spring(2f * PI.toFloat() / 0.42f, 1f, 0f)

            /**
             * vivo's spring channel (`u.o` / `u.u`, fields a..n). The launcher describes a spring by
             * a length and a bounce b (damping ratio 1 / (1 + b), `launcherCommon.util.e1`); model 2
             * and up send the length as the time to the first overshoot instead of the time to
             * settle within 0.1 %. Older channels carry a damping ratio and a stiffness (e, f).
             */
            fun of(channel: Any?, delayOverride: Float? = null): Spring {
                channel ?: return DEFAULT
                return runCatching {
                    fun get(name: String) = field(channel.javaClass, name).get(channel)
                    val delay = delayOverride ?: (get("d") as Int).toFloat()
                    val model = get("i") as Int
                    val length = get("j") as Float
                    val bounce = get("k") as Float
                    if (length > 0f) {
                        val zeta = (if (bounce == -1f) 0f else 1f / (bounce + 1f)).coerceIn(0.05f, 4f)
                        val omega = when {
                            zeta >= 1f -> 2f * PI.toFloat() / (ln(2f) * length)
                            model >= 2 -> PI.toFloat() / (length * sqrt(1f - zeta * zeta))
                            else -> ln(zeta / (sqrt(1f - zeta * zeta) * 0.001f)) / (zeta * length)
                        }
                        if (omega.isFinite() && omega > 0f) return Spring(omega, zeta, delay)
                    }
                    val damping = get("e") as Float
                    val stiffness = get("f") as Float
                    if (stiffness > 0f && damping > 0f) Spring(sqrt(stiffness), damping.coerceIn(0.05f, 4f), delay) else DEFAULT
                }.getOrDefault(DEFAULT)
            }
        }
    }

    /**
     * A channel's path interpolator (`u.u.n`, cubic Bézier x1, y1, x2, y2): SurfaceFlinger runs the
     * spring from 0 to 1 and shows the property at the curve's value for it. vivo's close bends the
     * height with (0.4, 0, 0.6, 1), so the window stays tall at first and then folds down fast.
     */
    private class Curve(private val x1: Float, private val y1: Float, private val x2: Float, private val y2: Float) {
        private fun bezier(t: Float, a: Float, b: Float): Float {
            val u = 1f - t
            return 3f * u * u * t * a + 3f * u * t * t * b + t * t * t
        }

        private fun slope(t: Float, a: Float, b: Float): Float {
            val u = 1f - t
            return 3f * u * u * a + 6f * u * t * (b - a) + 3f * t * t * (1f - b)
        }

        /** The curve at [x]; past either end it goes on straight, so a spring's overshoot stays one. */
        fun at(x: Float): Float {
            if (x <= 0f) return x * slope(0f, y1, y2).let { dy -> dy / max(slope(0f, x1, x2), 1e-3f) }
            if (x >= 1f) return 1f + (x - 1f) * slope(1f, y1, y2).let { dy -> dy / max(slope(1f, x1, x2), 1e-3f) }
            var t = x
            repeat(8) {
                val dx = slope(t, x1, x2)
                if (abs(dx) < 1e-4f) return@repeat
                t = (t - (bezier(t, x1, x2) - x) / dx).coerceIn(0f, 1f)
            }
            return bezier(t, y1, y2)
        }

        companion object {
            fun of(channel: Any?): Curve? = runCatching {
                val points = field(channel!!.javaClass, "n").get(channel) as? FloatArray ?: return null
                if (points.size < 4) return null
                val (x1, y1, x2, y2) = points.toList()
                if (abs(x1) < 1e-3f && abs(y1) < 1e-3f && abs(x2 - 1f) < 1e-3f && abs(y2 - 1f) < 1e-3f) null
                else Curve(x1.coerceIn(0f, 1f), y1, x2.coerceIn(0f, 1f), y2)
            }.getOrNull()
        }

        override fun toString() = "curve($x1,$y1,$x2,$y2)"
    }

    /**
     * One of the window's properties, 0 at the icon and 1 at the full rect, driven by a spring and
     * shown through its curve.
     */
    private class Channel(var spring: Spring, var curve: Curve?, start: Float) {
        /** What shows. */
        var value = start
        /** The spring's own value and speed. */
        private var raw = start
        var speed = 0f
        private var from = start
        private var v0 = 0f
        private var delayed = true

        /** Goes on from [other]'s value and speed, as a new leg with this one's spring and curve. */
        fun continueFrom(other: Channel) {
            value = other.value
            speed = other.speed
            turn(null, curve)
        }

        /** Starts the first leg moving at [v] (per second, on the 0..1 scale). */
        fun kick(v: Float) {
            speed = v
            v0 = v
        }

        /** Puts what shows at [v], keeping the speed: a new leg from there. */
        fun moveTo(v: Float) {
            value = v
            turn(null, curve)
        }

        /** Starts a new leg from what shows now, keeping its speed. */
        fun turn(next: Spring?, nextCurve: Curve?) {
            from = value
            raw = value
            v0 = speed
            delayed = false
            next?.let { spring = it }
            curve = nextCurve
        }

        fun at(goal: Float, ms: Float) {
            val t = (ms - if (delayed) spring.delayMs else 0f) / 1000f
            if (t <= 0f) {
                raw = from
                speed = v0
            } else {
                val d = spring.displacement(from - goal, v0, t)
                raw = goal + d
                speed = (spring.displacement(from - goal, v0, t + 0.001f) - d) / 0.001f
            }
            val span = goal - from
            val curve = curve
            value = if (curve == null || abs(span) < 1e-4f) raw else from + span * curve.at((raw - from) / span)
        }
    }

    // ---------------------------------------------------------------------------------------
    // A run: one window's genie, from vivo's start call to the hand-over.

    private class Run(
        /** The layer this genie is drawn on. */
        val layer: GenieLayer,
        val icon: RectF,
        val full: RectF,
        @Volatile var open: Boolean,
        val scale: Float,
        val intensity: Float,
        /** The close's tilt, perspective and how much tilt it keeps to the icon, 0..1 (settings). */
        val tilt: Float,
        val perspective: Float,
        val hold: Float,
        /** A close as in v1, 2.4.0's ([SETTING_STYLE]). */
        val classic: Boolean,
        val flip: Float,
        val cx: Channel,
        val cy: Channel,
        val w: Channel,
        val h: Channel,
        val r: Channel?,
        /**
         * The genie's place follows vivo's centre springs, as SurfaceFlinger's window (a close from the
         * recents gesture, one it threw from a held open, and whatever goes on from them); otherwise
         * it comes from the width alone.
         */
        val follow: Boolean,
        val radiusIcon: Float,
        val radiusFull: Float,
        val iconBitmap: Bitmap?,
        /** The window's first picture: vivo's stand-in (not ours to close) or a capture (ours). */
        val content: WindowShots.Shot?,
        val bounds: Rect,
        /** The app's background (ARGB), for the splash of an open with no window picture yet. */
        val background: Int,
        val springs: String
    ) {
        val frame = GenieLayer.Frame()
        @Volatile var handle = -1
        /** The app's leashes (SurfaceFlinger keeps them transparent while the genie shows them). */
        val targets = CopyOnWriteArrayList<SurfaceControl>()
        val started = System.nanoTime()
        var legStart = started
        /** The first leg's clock eases in ([EASE_IN_MS]); a reversed leg goes on at full speed. */
        var easing = true
        var dir = if (open) 0f else 1f
        var turnFrom = dir
        var turnStart = 0L
        var frames = 0
        /** SurfaceFlinger no longer animates the window (recents took it, a cancel): it is ours to show. */
        @Volatile var released = false
        /** SurfaceFlinger let go of the open before the hand-over: the genie keeps its last frame. */
        @Volatile var interrupted = false
        /** When vivo broke this animation to start the next one from where the window is (0: never). */
        @Volatile var broken = 0L
        /** The next transition went on from this genie: it took its layer and its window. */
        @Volatile var continued = false
        /** Broken by the recents gesture: the genie stands in for its card (see [cardHidden]). */
        @Volatile var held = false
        /** The gesture's card updates kept clear while it stood in (for the trace). */
        @Volatile var cardCalls = 0
        /** A transition was prepared to go on from it (it begins on the genie thread a little later). */
        @Volatile var taken = false
        /** Held, its card was given back ([giveBack]). */
        @Volatile var givenBack = false
        /**
         * Given back with the finger still down: when the card starts coming in ([BACK_MS]; ahead
         * of now while vivo still moves it, see [BACK_SETTLE_PX]), why, and whether it is all in.
         */
        @Volatile var backStart = 0L
        var backWhy = ""
        @Volatile var backDone = false
        /** When it was given back with the finger still down: the genie fits onto the card from then ([BACK_FIT_MS]). */
        @Volatile var backAsked = 0L
        /** The card's last move between two of its updates, px (largest edge). */
        @Volatile var cardStep = Float.MAX_VALUE
        /**
         * Held: the card's rect when the gesture took the genie (the genie's own, [handBack]) and
         * where the card is now. The genie goes along ([onCard]).
         */
        @Volatile var cardFrom: RectF? = null
        @Volatile var cardTo: RectF? = null
        /**
         * The card's first rect: vivo takes the genie's width and top ([handBack]) but the screen's
         * proportions, so it is taller than a genie midway out. The genie goes along with the card
         * from there, not stretched onto it (a jump of 60–90 px at its bottom as the swipe starts).
         */
        @Volatile var cardStart: RectF? = null
        /** The card grew from a point and the genie waited for it ([CARD_CATCH]) since, ns; when it caught up, ns. */
        @Volatile var cardWaitedAt = 0L
        @Volatile var cardCaught = 0L
        /** The held frame, moved onto the card. */
        val moved = GenieLayer.Frame()
        /** Going on from a genie moved onto the card: that move at this leg's start ([carry]), and the growth then. */
        var carry: Move? = null
        var carryQ0 = -1f
        /**
         * Thrown from the card ([throwFromCard]): the card's scale of the genie, shrinking to none
         * about the genie's centre as it goes ([carry]); its centre is vivo's, on the screen.
         */
        var cardScaled = false
        var cardScaleX = 1f
        var cardScaleY = 1f
        /** The move the last frame was drawn with. */
        var shownMove: Move? = null
        /** The broken genie this one goes on from. */
        var from: Run? = null
        /** Who let go of the window (for the trace). */
        @Volatile var letGo = ""
        /** How far the home screen's page has carried the window (vivo's offset, px). */
        @Volatile var shiftX = 0f
        @Volatile var shiftY = 0f
        /** How long the start call was held: preparing + waiting for the genie's first frame (ms). */
        var heldMs = ""
        /** The open asked SurfaceFlinger to fade the real window in over the genie. */
        var handedOver = false
        var handedOverAt = 0L
        @Volatile var sfEnded = false
        var sfEndedAt = 0L
        var contentFadeStart = 0L
        /** When the first window picture came, if the genie started without one. */
        var revealStart = 0L
        var captureDue = 0L
        var capturing = false
        var captures = 0
        var captureMs = 0L
        var handOverMs = -1L
        var landedAtMs = -1L
        var iconSource = ""
        /** vivo's channels as sent (for the log). */
        var motion = ""
        var reversals = 0
        var finished = false
        /** Written from vivo's, binder and main threads as well as the genie thread: a synchronized buffer. */
        val trace: StringBuffer? = if (SettingCache.on(SETTING_TRACE) && traced.getAndIncrement() < TRACED_RUNS) StringBuffer() else null
        /** The genie's rect on the screen as last drawn, published for vivo's threads ([handBack], [hold]). */
        @Volatile var shownRect: RectF? = null
        /** Counted down once the genie's first frame went out (or it never will). */
        val shown = CountDownLatch(1)
        val channels get() = listOfNotNull(cx, cy, w, h, r)
    }

    /** The latest genie: the transition vivo started last. */
    @Volatile private var active: Run? = null
    /**
     * A close the next transition came over (another app opened while it flew): it goes on to its
     * icon on the other layer, under the new genie, as vivo's window would. Its window is clear, so
     * dropping it would leave nothing there, and its icon stays hidden until SurfaceFlinger ends.
     */
    @Volatile private var leaving: Run? = null
    /** The genie vivo broke last (see [BREAK_WAIT_MS]). */
    @Volatile private var brokenRun: Run? = null
    /**
     * The genie that stands in for the recents gesture's card: an open the gesture took over, then
     * the close that goes on from it. The card stays clear meanwhile (`applyCurrentTaskBounds`).
     */
    @Volatile private var cardHidden: Run? = null
    /** The task whose card is clear (the gesture processor's `mHandledTaskId`, once known). */
    @Volatile private var cardTask: Int? = null
    /** The gesture's last card update, to apply again with its own alpha when the card is given back. */
    private class CardCall(val method: Method, val owner: Any, val args: Array<Any?>, val alpha: Float)
    @Volatile private var lastCard: CardCall? = null
    /** When vivo last moved the card (its own call, not [reapplyCard]). */
    @Volatile private var lastCardAt = 0L
    /** [reapplyCard] is calling vivo's card update: the hook leaves its alpha alone. Main thread. */
    private var reapplying = false
    /** The card's alpha is ours to clear (the gesture processor's method was found). */
    @Volatile private var cardHooked = false
    private val mainHandler by lazy { Handler(android.os.Looper.getMainLooper()) }
    /** The latest transitions whose window the genie made clear (their handles). */
    private val clearWindows = java.util.Collections.synchronizedSet(LinkedHashSet<Int>())
    /** The last open the genie finished before SurfaceFlinger did: its window shows when SurfaceFlinger ends. */
    @Volatile private var lastOpen: Run? = null
    private val preparing = ThreadLocal<Run?>()
    /** The reverse call on this thread had its alpha cleared (before → after of the same call). */
    private val reverseCleared = ThreadLocal<Boolean>()
    /** Two layers: the latest genie and a close still flying under it. */
    private val layers = listOf(GenieLayer(), GenieLayer())
    private val tx = SurfaceControl.Transaction()
    private var choreographer: Choreographer? = null
    private var framePosted = false
    private val thread by lazy { HandlerThread("ZrxGenie", Process.THREAD_PRIORITY_DISPLAY).apply { start() } }
    private val handler by lazy { Handler(thread.looper) }
    private val shotThread by lazy { HandlerThread("ZrxGenieShot", Process.THREAD_PRIORITY_DISPLAY).apply { start() } }
    private val shotHandler by lazy { Handler(shotThread.looper) }
    private val frameCallback = Choreographer.FrameCallback { frameNanos ->
        framePosted = false
        // An exception here would end the genie thread and the launcher with it.
        runCatching {
            leaving?.let { step(it, frameNanos) }
            active?.let { step(it, frameNanos) }
        }.onFailure { failed(it) }
    }
    private val trimLayers = Runnable { trim() }
    @Volatile private var home: WeakReference<Activity>? = null
    private val callbacks = ConcurrentHashMap.newKeySet<Class<*>>()
    /** SurfaceFlinger's progress of a handle (`getProgress`), read for the trace only. */
    private var progressOf: Method? = null
    /** updateTargetAlpha(handle, alpha): fades the animated window to [alpha] on vivo's alpha spring. */
    private var targetAlpha: Method? = null
    /** The last picture vivo put on its flying icon (IconWindow.updateBuffer), and when. */
    @Volatile private var morphPicture: Bitmap? = null
    @Volatile private var morphPictureAt = 0L

    // ---------------------------------------------------------------------------------------
    // Hooks

    fun install(loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        val int = Int::class.javaPrimitiveType!!
        val transaction = SurfaceControl.Transaction::class.java
        val server = HookDiagnostics.findClass(LauncherNames.animationServer(loader), false, loader)
        val statics = server.declaredMethods.filter { Modifier.isStatic(it.modifiers) }
        fun method(name: String, returns: Class<*>, vararg params: Class<*>) =
            statics.firstOrNull { it.name == name && it.returnType == returns && it.parameterTypes.contentEquals(params) }
        val starts = listOfNotNull(method("m", int, Any::class.java), method("n", int, Any::class.java))
        val event = method("a", Void.TYPE, int, int)
        val interrupt = method("o", java.util.ArrayList::class.java, int)
        val retarget = method("q", Void.TYPE, int, RectF::class.java)
        // updateOffset: (handle, dx, dy) from where the home screen's page scroll began; the window
        // rides along with the page it closes onto.
        val float = Float::class.javaPrimitiveType!!
        val offset = method("h", Void.TYPE, int, float, float)
        progressOf = method("c", Float::class.javaPrimitiveType!!, int)
        targetAlpha = method("p", Void.TYPE, int, Float::class.javaPrimitiveType!!)
        // replaceAppWindow / updateWindowLeashs: (handle, app leashes, transaction). An open starts
        // on the stand-in alone; the app's leash arrives here once the app has a window.
        val swaps = listOfNotNull(
            method("d", Void.TYPE, int, java.util.ArrayList::class.java, transaction),
            method("r", Void.TYPE, int, java.util.ArrayList::class.java, transaction)
        )
        // reverseAppWindow / reverseAppWindow(spring set) / reverseVAppWindow: (handle, isOpenWindow, params...).
        val reverses = statics.filter {
            it.name in setOf("e", "f", "g") && it.returnType == Boolean::class.javaPrimitiveType &&
                it.parameterTypes.size >= 3 && it.parameterTypes[0] == int && it.parameterTypes[1] == Boolean::class.javaPrimitiveType
        }
        if (starts.size != 2) {
            HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "${server.name}: starts=${starts.size}")
            return
        }
        // The length works on its own; the genie needs every call that ends, turns or shows a window.
        val genie = event != null && interrupt != null && reverses.isNotEmpty() && swaps.size == 2 && targetAlpha != null
        if (!genie) HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "${server.name}: event=${event != null} interrupt=${interrupt != null} reverses=${reverses.size} swaps=${swaps.size} alpha=${targetAlpha != null}")
        starts.forEach {
            HookBridge.hookMethod(it, object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    val transition = param.args[0] ?: return
                    val scale = stretch(transition)
                    preparing.set(null)
                    if (!genie) return
                    val asked = System.nanoTime()
                    val run = runCatching { prepare(transition, scale) }.getOrElse {
                        HookDiagnostics.event(TAG, "CALLBACK_ERROR", "prepare: $it", it)
                        null
                    } ?: return
                    preparing.set(run)
                    // The genie starts now and is on screen before SurfaceFlinger gets the
                    // transition: from SurfaceFlinger's first frame on the real window is clear.
                    val prepared = System.nanoTime()
                    post { begin(run) }
                    run.shown.await(FIRST_FRAME_WAIT_MS, TimeUnit.MILLISECONDS)
                    run.heldMs = "${(prepared - asked) / 1_000_000L}+${(System.nanoTime() - prepared) / 1_000_000L}"
                }

                override fun afterSafe(param: MethodHookParam) {
                    val run = preparing.get() ?: return
                    preparing.set(null)
                    val handle = param.result as? Int ?: -1
                    run.handle = handle
                    if (handle < 0) {
                        post { finish(run, why = "no handle") }
                        return
                    }
                    // Ended before its handle was known (its first frame failed): the window fades in.
                    if (run.finished && run.open && !run.released && !run.handedOver) runCatching { targetAlpha?.invoke(null, handle, 1f) }
                    synchronized(clearWindows) {
                        clearWindows += handle
                        if (clearWindows.size > CLEAR_WINDOWS_KEPT) clearWindows.remove(clearWindows.first())
                    }
                }
            })
        }
        if (!genie) return
        hookHome(loader)
        hookPicture(loader)
        hookCard(loader)
        HookBridge.hookMethod(event!!, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val handle = param.args[0] as Int
                val what = param.args[1] as Int
                if (what !in ENDING_EVENTS) return
                val run = runOf(handle) ?: return
                // A broken genie waits for the next transition (or gives the window back itself).
                if (run.broken != 0L) return
                // SurfaceFlinger stopped animating the window: an open's window shows from here on.
                val why = if (what == EVENT_CANCEL) "cancel" else "ended by vivo ($what)"
                if (run.open) {
                    release(run, why)
                    post { if (alive(run)) finish(run, why) }
                } else {
                    // vivo ends a close before the genie lands: a hard swipe's window is in the icon
                    // at ~150 ms, and the next app's start ends the last close. The genie still lands,
                    // as after SurfaceFlinger's end ([LAND_WAIT_MS], [LAND_BY_MS]). A cancel comes when the
                    // recents gesture starts on the next app (`a3.i3`, from the recents and remote
                    // animation cancels) while this close still flies: the window is leaving all the
                    // same, and showing it here left a plain rectangle where SurfaceFlinger stopped.
                    run.trace?.append(" | $why at ${(System.nanoTime() - run.started) / 1_000_000L} ms")
                    post { if (alive(run)) sfEnd(run) }
                }
            }
        })
        HookBridge.hookMethod(interrupt!!, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val handle = param.args[0] as Int
                // The recents gesture has taken the window over: it moves it itself, visible. Its
                // spring starts from the state SurfaceFlinger hands back (rect, radius, alpha at
                // 0..5 and again at 10..15: `VivoSfAnimaHelper.startBreakAnimForSFAnim`), whose
                // alpha is the genie's 0: it would fade the window in.
                // Whatever became of the genie by now (SurfaceFlinger may have let go first).
                if (handle !in clearWindows) return
                @Suppress("UNCHECKED_CAST")
                val state = param.result as? java.util.ArrayList<Any?>
                state?.let { INTERRUPT_ALPHAS.filter { i -> i < it.size }.forEach { i -> it[i] = 1f } }
                val run = runOf(handle) ?: return
                val recents = fromRecents()
                if (alive(run) && !run.released && !recents) {
                    // vivo breaks the animation to start the next one from where the window is: the
                    // genie stops on its frame, and the next transition goes on from it.
                    run.broken = System.nanoTime()
                    brokenRun = run
                    handler.postDelayed({ runCatching { breakOver(run, late = false) } }, BREAK_WAIT_MS)
                    run.trace?.append(" | broken at ${(run.broken - run.started) / 1_000_000L} ms")
                    return
                }
                // The gesture's card starts from SurfaceFlinger's rect, and that is not where the genie
                // is (vivo's height and centre run ahead of its width on the way out): a plain window
                // would pop up around the genie. The card starts from the genie's rect and grows out of it.
                if (recents && alive(run) && !run.released && run.frames > 0) state?.let { handBack(run, it) }
                if (recents && cardHooked && run.open && alive(run) && !run.released && !run.handedOver && run.frames > 0) {
                    // Even so the card is the plain window, in place of the genie. A quick swipe throws
                    // it home 60–110 ms later: the genie keeps its frame with the card clear (its spring
                    // starts clear too), and that close goes on from the genie back into the icon.
                    state?.let { INTERRUPT_ALPHAS.filter { i -> i < it.size }.forEach { i -> it[i] = 0f } }
                    hold(run)
                    return
                }
                release(run, "recents")
                post { if (alive(run)) finish(run, why = "recents") }
            }
        })
        offset?.let {
            HookBridge.hookMethod(it, object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    val run = runOf(param.args[0] as Int) ?: return
                    run.shiftX = param.args[1] as Float
                    run.shiftY = param.args[2] as Float
                }
            })
        } ?: HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "${server.name}: no updateOffset, the genie stays put while the page scrolls")
        retarget?.let {
            HookBridge.hookMethod(it, object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    val handle = param.args[0] as Int
                    val rect = RectF(param.args[1] as? RectF ?: return)
                    post {
                        val run = live(handle)?.takeIf { r -> !r.open } ?: return@post
                        if (rect.isEmpty) return@post
                        run.trace?.append(" | retarget at ${(System.nanoTime() - run.started) / 1_000_000L} ms: ${rect.toShortString()}")
                        run.icon.set(rect)
                    }
                }
            })
        }
        swaps.forEach {
            HookBridge.hookMethod(it, object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    val handle = param.args[0] as Int
                    val run = live(handle) ?: return
                    // SurfaceFlinger animates the new window with the transition's alpha (none):
                    // it only has to be captured.
                    val leashes = (param.args[1] as? List<*>).orEmpty().filterIsInstance<SurfaceControl>()
                    leashes.filter { l -> l !in run.targets }.forEach { l -> run.targets += l }
                    if (run.released) showTargets(run)
                    // The app's first frame is still being drawn: a capture now makes SurfaceFlinger
                    // wait for it, and the screen stalls.
                    post { if (run.open && alive(run)) run.captureDue = System.nanoTime() + FIRST_CAPTURE_DELAY_MS * 1_000_000L }
                }
            })
        }
        reverses.forEach {
            HookBridge.hookMethod(it, object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    reverseCleared.set(false)
                    val handle = param.args[0] as Int
                    val run = live(handle)?.takeIf { r -> !r.released } ?: return
                    // The reversed leg keeps the window as transparent as the first one.
                    runCatching { clearReverseAlpha(param.args) }.onSuccess { reverseCleared.set(true) }.onFailure {
                        HookDiagnostics.event(TAG, "NOT_APPLIED", "reverse alpha: $it")
                        release(run, "reverse alpha")
                    }
                }

                override fun afterSafe(param: MethodHookParam) {
                    val cleared = reverseCleared.get() == true
                    reverseCleared.set(false)
                    if (param.result != true) return
                    val handle = param.args[0] as Int
                    val open = param.args[1] as Boolean
                    val leg = runCatching { reverseLeg(param.args) }.getOrNull()
                    post { reverse(handle, open, leg, cleared) }
                }
            })
        }
    }

    /**
     * IconWindow.updateBuffer (`u.f.q(Bitmap, SurfaceControl, String, isIcon, ...)`): the picture
     * vivo flies for the icon, glass included ([GlassIconMaterial] puts it there). Kept as a copy,
     * since vivo recycles its pictures.
     */
    /**
     * The recents gesture's card: `VivoOtherActivityGestureProcessor.applyCurrentTaskBounds` sets the
     * taken-over window's rect, radius and alpha on each frame (`setTargetAlpha`), on the break
     * spring and after it under the finger. While a genie stands in for it ([cardHidden]) its alpha is 0.
     */
    private fun hookCard(loader: ClassLoader) {
        runCatching {
            val type = HookDiagnostics.findClass("com.android.quickstep.gesture.otheractivity.VivoOtherActivityGestureProcessor", false, loader)
            val f = Float::class.javaPrimitiveType!!
            val rect = RectF::class.java
            val apply = type.getDeclaredMethod("applyCurrentTaskBounds", f, f, rect, rect, rect, rect, f, f, f, Boolean::class.javaPrimitiveType!!, rect)
            val taskOf = runCatching { field(type, "mHandledTaskId") }.getOrNull()
            HookBridge.hookMethod(apply, object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    if (reapplying) return
                    val run = cardHidden ?: return
                    if (run.finished) {
                        if (cardHidden === run) cardHidden = null
                        return
                    }
                    val owner = param.thisObject ?: return
                    // Only the card of the task the gesture took over.
                    val task = taskOf?.let { runCatching { it.getInt(owner) }.getOrNull() }
                    val latched = cardTask
                    if (latched == null) cardTask = task else if (task != null && task != latched) return
                    val alpha = param.args[CARD_ALPHA] as? Float ?: return
                    lastCard = CardCall(param.method as Method, owner, Array(param.args.size) { i -> (param.args[i] as? RectF)?.let(::RectF) ?: param.args[i] }, alpha)
                    lastCardAt = System.nanoTime()
                    run.trace?.append(" | vivo card ${(lastCardAt - run.started) / 1_000_000L}ms ${(param.args[CARD_RECT] as? RectF)?.toShortString()}")
                    // Clear while the genie stands in for it; coming in while it is given back ([BACK_MS]).
                    param.args[CARD_ALPHA] = if (run.backStart != 0L) alpha * backCard(run, lastCardAt) else 0f
                    run.cardCalls++
                    // The held genie goes where the card goes, on the next frame.
                    if (run.held && !run.continued) {
                        (param.args[CARD_RECT] as? RectF)?.takeIf { !it.isEmpty }?.let {
                            if (run.cardStart == null) {
                                // A gesture that comes before the window showed (~100 ms into the open)
                                // gets a card growing from a point at the genie's centre, not from the
                                // genie's rect ([handBack]). Moved by the card's change from there, the
                                // genie blew up some 40 times over the screen; from where the card first
                                // had its height (half its width then), still twice and off to a side.
                                // It stays where it is until the card has about its width (or for
                                // [CARD_WAIT_MS] at most), then glides onto where vivo's card from its
                                // rect would have taken it: its width and top, the card's proportions
                                // ([cardMove]).
                                val held = run.cardFrom
                                if (held != null && it.width() < held.width() * CARD_CATCH) {
                                    if (run.cardWaitedAt == 0L) run.cardWaitedAt = lastCardAt
                                    if ((lastCardAt - run.cardWaitedAt) / 1_000_000L < CARD_WAIT_MS) {
                                        post { schedule() }
                                        return
                                    }
                                }
                                cardStarts(run, it, lastCardAt)
                            }
                            run.cardTo?.let { last ->
                                run.cardStep = maxOf(abs(it.left - last.left), abs(it.top - last.top), abs(it.right - last.right), abs(it.bottom - last.bottom))
                            }
                            run.cardTo = RectF(it)
                        }
                        post { schedule() }
                    }
                }
            })
            cardHooked = true
            hookGestureEnd(type)
        }.onFailure { HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "recents card: $it") }
    }

    /**
     * `onGestureEndStartAnimation(..., GestureAnimationStrategy, ...)`: the gesture's end animation
     * starts. Home (`HomeAnimationStrategy`) closes through a transition the held genie goes on into;
     * anywhere else (back into the island, `mIsReturnToIsland`; a small window; ...) vivo moves the card
     * on its own, so the card shows right now, before that, and the genie goes.
     */
    private fun hookGestureEnd(type: Class<*>) {
        runCatching {
            val end = type.declaredMethods.first { it.name == "onGestureEndStartAnimation" }
            val strategyAt = end.parameterTypes.indexOfFirst { it.simpleName == "GestureAnimationStrategy" }
            val island = runCatching { field(type, "mIsReturnToIsland") }.getOrNull()
            HookBridge.hookMethod(end, object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    val run = cardHidden?.takeIf { it.held && !it.continued && !it.finished } ?: return
                    val strategy = param.args.getOrNull(strategyAt)
                    val home = strategy != null && generateSequence(strategy.javaClass as Class<*>) { it.superclass }.any { it.simpleName == "HomeAnimationStrategy" }
                    val toIsland = island?.let { runCatching { it.getBoolean(param.thisObject) }.getOrNull() } == true
                    if (home && !toIsland) return
                    giveBack(run, why = if (toIsland) "to the island" else "to ${strategy?.javaClass?.simpleName}", now = true)
                }
            })
        }.onFailure { HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "gesture end: $it") }
    }

    private fun hookPicture(loader: ClassLoader) {
        runCatching {
            val window = HookDiagnostics.findClass(LauncherNames.iconWindow(loader), false, loader)
            HookBridge.hookAllMethods(window, LauncherNames.iconWindowUpload(loader), object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    if (param.args.size < 4 || param.args[3] != true || !SettingCache.on(SETTING)) return
                    val picture = param.args[0] as? Bitmap ?: return
                    if (picture.isRecycled) return
                    // A software copy: the genie uploads it to its own texture.
                    morphPicture = picture.copy(Bitmap.Config.ARGB_8888, false) ?: return
                    morphPictureAt = System.nanoTime()
                }
            })
        }.onFailure { HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "IconWindow picture: $it") }
    }

    /** Zeroes the alpha a reverse call sends, before it goes to SurfaceFlinger. */
    private fun clearReverseAlpha(args: Array<Any?>) {
        val third = args[2]
        if (third is FloatArray) {
            // reverseAppWindow(handle, open, springs, delays, start, target, startRadius, targetRadius, startAlpha, targetAlpha)
            args[8] = 0f
            args[9] = 0f
            return
        }
        third ?: return
        // reverseVAppWindow's `u.t`: the alpha channel is its `u.u` named "alpha" (start b, end c).
        val alpha = generateSequence(third.javaClass as Class<*>) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .mapNotNull { f -> runCatching { f.isAccessible = true; f.get(third) }.getOrNull() }
            .firstOrNull { value -> runCatching { field(value.javaClass, "a").get(value) == "alpha" }.getOrDefault(false) }
            ?: error("no alpha channel in ${third.javaClass.name}")
        field(alpha.javaClass, "b").setFloat(alpha, 0f)
        field(alpha.javaClass, "c").setFloat(alpha, 0f)
    }

    /** The launcher's activity: its window is where the genie's layer hangs. */
    private fun hookHome(loader: ClassLoader) {
        runCatching {
            HookBridge.hookAllMethods(ShakeToFall.lifecycle(loader), "onResume", object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    ShakeToFall.launcher(param)?.let { home = WeakReference(it) }
                    // The OpenGL context and the program, before the first animation needs them.
                    if (SettingCache.on(SETTING)) handler.post { layers.forEach { it.warm() } }
                }
            })
        }.onFailure { HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "launcher lifecycle: $it") }
    }

    /**
     * SurfaceFlinger's callback binder of a transition (`Transition.e`, `u.j`): code 1 is
     * onAnimationFinished(handle, canceled, interrupted, ...). Hooked once per class.
     */
    private fun hookCallback(binder: Any?) {
        val type = binder?.javaClass ?: return
        if (!callbacks.add(type)) return
        runCatching {
            HookBridge.hookAllMethods(type, "onTransact", object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    if (param.args[0] as Int != CALLBACK_FINISHED) return
                    val data = param.args[1] as? Parcel ?: return
                    val at = data.dataPosition()
                    val handle: Int
                    val canceled: Boolean
                    val interrupted: Boolean
                    try {
                        handle = data.readInt()
                        canceled = data.readBoolean()
                        interrupted = data.readBoolean()
                    } finally {
                        data.setDataPosition(at)
                    }
                    val run = runOf(handle) ?: return
                    if (run.broken != 0L) return
                    val why = "sf canceled=$canceled interrupted=$interrupted"
                    // A canceled close (vivo's cancel, see the event hook) keeps its window clear and
                    // its genie landing: shown, the window stood still as a plain rectangle where
                    // SurfaceFlinger stopped, and the genie vanished mid-flight.
                    val stop = interrupted || canceled && run.open
                    if (run.open || stop) release(run, why)
                    if (canceled && !stop) run.trace?.append(" | $why at ${(System.nanoTime() - run.started) / 1_000_000L} ms")
                    post {
                        if (!alive(run)) return@post
                        if (stop) finish(run, why) else sfEnd(run)
                    }
                }
            })
        }.onFailure { HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "callback ${type.name}: $it") }
    }

    /** The run of [handle]: the genie's, or the open it finished before SurfaceFlinger ended. */
    private fun runOf(handle: Int) = live(handle) ?: lastOpen?.takeIf { it.handle == handle && !it.released }

    /** The genie of [handle], if it is still drawn. */
    private fun live(handle: Int) = active?.takeIf { it.handle == handle } ?: leaving?.takeIf { it.handle == handle }

    private fun alive(run: Run) = active === run || leaving === run

    /** The recents gesture takes the window over (VivoSfAnimaHelper), rather than vivo's next transition. */
    private fun fromRecents() = Thread.currentThread().stackTrace.any { it.className.contains("VivoSfAnimaHelper") }

    /** The genie vivo just broke, if the transition starting now goes on from it. */
    private fun brokenNow(open: Boolean): Run? = brokenRun?.takeIf {
        // A held open goes on only into the close the gesture throws home.
        it.broken != 0L && !it.continued && alive(it) && !(it.held && open) &&
            (System.nanoTime() - it.broken) / 1_000_000L < if (it.held) HOLD_WAIT_MS else BREAK_WAIT_MS
    }

    /** The recents gesture took [run] over: the genie keeps its frame and stands in for the card. */
    private fun hold(run: Run) {
        run.broken = System.nanoTime()
        run.held = true
        brokenRun = run
        cardTask = null
        lastCard = null
        cardHidden = run
        // The card starts from the genie's rect ([handBack]): the genie moves as it does from there.
        run.cardFrom = run.shownRect?.let(::RectF)?.takeIf { !it.isEmpty }
        run.cardStart = null
        run.cardWaitedAt = 0L
        run.cardCaught = 0L
        handler.postDelayed({ runCatching { holdOver(run, late = false) } }, HOLD_WAIT_MS)
        post { schedule() }
        run.trace?.append(" | held by recents at ${(run.broken - run.started) / 1_000_000L} ms")
    }

    /** The break's time is up: the window goes back, unless a transition is about to go on from the genie. */
    private fun breakOver(run: Run, late: Boolean) {
        if (!alive(run) || run.continued) return
        if (run.taken && !late) {
            handler.postDelayed({ runCatching { breakOver(run, late = true) } }, BREAK_WAIT_MS)
            return
        }
        release(run, "break")
        finish(run, why = "broken, nothing went on")
    }

    /** The hold's time is up: the card comes back, unless a close is about to go on from the genie. */
    private fun holdOver(run: Run, late: Boolean) {
        if (!alive(run) || run.continued) return
        if (run.taken && !late) {
            run.trace?.append(" | close on its way")
            handler.postDelayed({ runCatching { holdOver(run, late = true) } }, HOLD_WAIT_MS)
            return
        }
        giveBack(run)
    }

    /**
     * No close comes for the held genie (the finger stays, or the gesture ends elsewhere): the card
     * shows where it is, the genie goes. [now]: on the main thread, before vivo animates the card on.
     */
    private fun giveBack(run: Run, why: String = "recents, held", now: Boolean = false) {
        if (run.givenBack) {
            // The gesture ends while the card comes in: it shows at once, before vivo animates it on.
            if (now && run.backStart != 0L) completeBack(run, sync = true)
            return
        }
        run.givenBack = true
        if (brokenRun === run) brokenRun = null
        // Still waiting for a card that grew from a point (the finger stopped before it caught up):
        // the genie fits onto where the card last was, not onto the rect it was held at.
        if (run.cardStart == null && run.cardWaitedAt != 0L) {
            (lastCard?.args?.getOrNull(CARD_RECT) as? RectF)?.takeIf { !it.isEmpty }?.let {
                cardStarts(run, it, System.nanoTime())
                run.cardTo = RectF(it)
            }
        }
        if (!now && lastCard != null && run.cardFrom != null && alive(run)) {
            // The finger stays (into the recents): the card comes in under or over the genie, which
            // goes along with it and fades out ([BACK_MS]), instead of their shapes swapping in one frame.
            // vivo is usually still moving the card into the recents then, and the genie follows a
            // frame behind: the fade waits until the card all but stands ([onCard]), or no longer
            // than [BACK_SETTLE_MS], so the two do not show side by side.
            run.backWhy = why
            run.backAsked = System.nanoTime()
            run.backStart = run.backAsked + BACK_SETTLE_MS * 1_000_000L
            run.trace?.append(" | card back after ${run.cardCalls} updates ($why), fading")
            post { schedule() }
            return
        }
        if (cardHidden === run) cardHidden = null
        // The gesture may not move the card again (the finger is still): its last update goes again,
        // with its own alpha.
        lastCard?.let { call ->
            lastCard = null
            val back = {
                runCatching {
                    call.args[CARD_ALPHA] = call.alpha
                    call.method.invoke(call.owner, *call.args)
                }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "card back: $it") }
            }
            if (now) back() else mainHandler.post { back() }
        }
        run.trace?.append(" | card back after ${run.cardCalls} updates ($why)")
        val end = {
            if (alive(run) && !run.continued) {
                release(run, "recents")
                finish(run, why = why)
            }
        }
        if (now) post(end) else end()
    }

    /** How far the given-back card has come in ([BACK_MS]): over the first part of it. */
    private fun backCard(run: Run, now: Long) = smooth((now - run.backStart) / 1_000_000f / BACK_MS / BACK_CARD_PART)

    /** How much of the genie still shows over the given-back card: it fades over the last part. */
    private fun backGenie(run: Run, now: Long) = 1f - smooth(((now - run.backStart) / 1_000_000f / BACK_MS - (1f - BACK_GENIE_PART)) / BACK_GENIE_PART)

    /** vivo's last card update again, at [share] of its own alpha (main thread). */
    private fun reapplyCard(share: Float, card: CardCall? = lastCard) {
        val call = card ?: return
        reapplying = true
        try {
            call.args[CARD_ALPHA] = call.alpha * share
            call.method.invoke(call.owner, *call.args)
        } catch (e: Throwable) {
            HookDiagnostics.event(TAG, "NOT_APPLIED", "card back: $e")
        } finally {
            reapplying = false
        }
    }

    /**
     * The card is all in: it shows at its own alpha, the genie goes. [sync]: on the main thread
     * (the gesture ends, vivo animates the card on right after); otherwise on the genie thread.
     */
    private fun completeBack(run: Run, sync: Boolean) {
        if (run.backDone) return
        run.backDone = true
        if (cardHidden === run) cardHidden = null
        val back = {
            reapplyCard(1f)
            lastCard = null
        }
        if (sync) back() else mainHandler.post { back() }
        run.trace?.append(" | card in at ${(System.nanoTime() - run.started) / 1_000_000L} ms")
        val end = {
            if (alive(run) && !run.continued) {
                release(run, "recents")
                finish(run, why = run.backWhy)
            }
        }
        if (sync) post(end) else end()
    }

    private fun post(block: () -> Unit) {
        handler.post { runCatching(block).onFailure { failed(it) } }
    }

    /** Something failed on the genie thread: the windows show, the genies go. */
    private fun failed(error: Throwable) {
        HookDiagnostics.event(TAG, "CALLBACK_ERROR", error.toString(), error)
        listOfNotNull(leaving, active).forEach { run ->
            runCatching {
                if (run.open) release(run, "error")
                finish(run, why = "error")
            }
        }
    }

    /** No genie for a while: the layers give their buffers and window pictures back (genie thread). */
    private fun trim() {
        if (active != null || leaving != null || brokenRun != null || cardHidden != null) {
            handler.postDelayed(trimLayers, TRIM_IDLE_MS)
            return
        }
        layers.forEach { if (it.owner == null) it.trim() }
    }

    // ---------------------------------------------------------------------------------------
    // Start

    /** Stretches a transition by the length setting. Returns the duration scale it now has. */
    private fun stretch(transition: Any): Float {
        val base = baseOf(transition) ?: return 1f
        val scale = field(base, "f")
        val vivo = scale.getFloat(transition)
        val percent = SettingCache.int(SETTING_DURATION, DURATION_DEFAULT).coerceIn(DURATIONS_TYPED)
        if (percent == DURATION_DEFAULT || vivo <= 0f) return vivo
        scale.setFloat(transition, vivo * percent / 100f)
        return vivo * percent / 100f
    }

    private fun baseOf(transition: Any) = generateSequence(transition.javaClass as Class<*>) { it.superclass }
        .firstOrNull { it.name == "apptransition.sfanim.Transition" }

    /**
     * A transition about to go to SurfaceFlinger: decides whether it gets the genie and gathers
     * what the genie needs. Changes the transition (vivo's icon off) only once all of it is there.
     */
    /** Logs why a transition gets no genie (counted: the log drops repeated lines). */
    private fun skip(why: String): Run? {
        HookDiagnostics.event(TAG, "TRACE", "no genie #${skips.incrementAndGet()}: $why", once = false)
        return null
    }

    private fun prepare(transition: Any, scale: Float): Run? {
        if (!SettingCache.on(SETTING)) return null
        val chain = generateSequence(transition.javaClass as Class<*>) { it.superclass }.toList()
        val base = chain.firstOrNull { it.name == "apptransition.sfanim.Transition" } ?: return skip("not a Transition: ${transition.javaClass.name}")
        val window = chain.firstOrNull { owner -> owner.declaredFields.any { it.name == "q" } } ?: return skip("no window rects: ${transition.javaClass.name}")
        val type = field(base, "a").getInt(transition)
        if (type != TYPE_ICON) return skip("type $type ${transition.javaClass.simpleName} open=${field(base, "d").getBoolean(transition)}")
        val open = field(base, "d").getBoolean(transition)
        if (scale <= 0f) return skip("no length")
        val rects = field(window, "q").get(transition) ?: return null
        val start = field(rects.javaClass, "a").get(rects) as? RectF ?: return null
        val target = field(rects.javaClass, "b").get(rects) as? RectF ?: return null
        // A transition vivo started from a broken one begins where that window was, not at the
        // icon or the screen: it goes on from that genie, between the same icon and screen.
        val from = brokenNow(open)
        val icon = RectF(if (open) from?.icon ?: start else target)
        val full = RectF(if (open) target else from?.full ?: start)
        if (icon.isEmpty || full.isEmpty) return skip("empty rect icon=$icon full=$full")
        if (SettingCache.int(SETTING_SCOPE, 0) == 0 && icon.centerY() < full.top + full.height() * DOCK_LINE) return null
        val activity = home?.get()?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return skip("no launcher activity")
        val root = activity.window?.decorView?.rootSurfaceControl ?: return skip("no root surface")
        val bounds = Rect(activity.windowManager.currentWindowMetrics.bounds)
        if (bounds.isEmpty) return null

        // vivo's stand-in windows (`Transition.h`, `u.a`: layer in `a`, its snapshot in a weak ref).
        val standIns = (field(base, "h").get(transition) as? List<*>).orEmpty().filterNotNull()
        val apps = (field(base, "g").get(transition) as? List<*>).orEmpty().filterNotNull()
            .filter { target -> target.javaClass.getField("activityType").getInt(target) != ACTIVITY_HOME }
        val targets = apps.mapNotNull { target ->
            val leash = target.javaClass.getField("leash").get(target) ?: return@mapNotNull null
            leash.javaClass.getMethod("getSurfaceControl").invoke(leash) as? SurfaceControl
        }
        val content = if (open) standIns.firstNotNullOfOrNull { standInPicture(it) }
        else targets.firstNotNullOfOrNull { WindowShots.capture(it, bounds, 1f) } ?: return skip("close: no capture of ${targets.size} targets")

        val iconData = iconData(transition)
        val picture = morphPicture?.takeIf { (System.nanoTime() - morphPictureAt) / 1_000_000L < PICTURE_FRESH_MS && !it.isRecycled }
        val vivoPicture = picture ?: iconPicture(iconData, activity)
        val iconBitmap = vivoPicture?.let { iconPart(it, icon) }
        if (content == null && iconBitmap == null) return skip("no picture")
        // The window's alpha channel (`WindowVTransition.r`, start b, end c): SurfaceFlinger keeps
        // the real window transparent the whole way, on each of its frames.
        val alpha = runCatching { field(window, "r").get(transition) }.getOrNull()
            ?.takeIf { runCatching { field(it.javaClass, "a").get(it) == "alpha" }.getOrDefault(false) } ?: run {
                content?.closeIfOwned()
                return skip("no alpha channel")
            }
        // On a wide-gamut display the layer draws in Display P3, as the launcher's window does.
        val wide = runCatching { activity.display?.isWideColorGamut == true }.getOrDefault(false)
        val layer = from?.layer ?: attachLayer(root, bounds, wide) ?: run {
            content?.closeIfOwned()
            return null
        }
        // From here on the genie takes the window: vivo's icon over it goes, the window goes clear
        // from SurfaceFlinger's first frame (no delay, no progress the fade waits for: an open or a
        // close otherwise shows the window at full alpha until then).
        field(alpha.javaClass, "b").setFloat(alpha, 0f)
        field(alpha.javaClass, "c").setFloat(alpha, 0f)
        field(alpha.javaClass, "d").setInt(alpha, 0)
        runCatching {
            field(window, "l").setFloat(transition, -1f)
            field(window, "m").setFloat(transition, -1f)
            field(window, "n").setBoolean(transition, false)
        }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "alpha start: $it") }
        hideIcon(iconData)

        fun channel(name: String) = runCatching { field(rects.javaClass, name).get(rects) }.getOrNull()
        val startAt = if (open) 0f else 1f
        val radiusData = runCatching { field(window, "s").get(transition) }.getOrNull()
        val radius = radiusData?.let { runCatching { field(it.javaClass, "b").getFloat(it) to field(it.javaClass, "c").getFloat(it) }.getOrNull() }
        // The full-size window ends as the screen shows it: its corners are the display's, never rounder.
        val corner = displayCorner(activity)
        val radiusFull = from?.radiusFull ?: (radius?.let { if (open) it.second else it.first } ?: 0f).let { if (corner > 0f) min(it, corner) else it }
        // At the icon the window lands on the icon's picture: its corners are no rounder than the
        // picture's own (vivo's icons are squircles, flatter than vivo's round corner there).
        val pictureRadius = iconBitmap?.let { bitmap -> pictureCorner(bitmap)?.let { it * full.width() / bitmap.width } }
        val vivoRadiusIcon = radius?.let { if (open) it.first else it.second } ?: 0f
        val radiusIcon = from?.radiusIcon ?: pictureRadius?.let { if (vivoRadiusIcon > 0f) min(it, vivoRadiusIcon) else it } ?: vivoRadiusIcon
        val strength = SettingCache.int(SETTING_STRENGTH, STRENGTH_DEFAULT).coerceIn(STRENGTHS.typed()) / 100f
        val iconY = (icon.centerY() - full.top) / max(1f, full.height())
        fun channelOf(data: Any?) = Channel(Spring.of(data), Curve.of(data), startAt)
        val cx = channelOf(channel("c"))
        val cy = channelOf(channel("d"))
        val w = channelOf(channel("e"))
        val h = channelOf(channel("f"))
        val r = radiusData?.let { channelOf(it) }
        // Each channel's start, end and start speed (`u.o` b, c, h): a close from the recents gesture
        // starts with the finger's speed.
        val motion = listOf("c", "d", "e", "f").joinToString(" ") { name ->
            channel(name)?.let { data ->
                runCatching { "%s %.3f..%.3f v%.3f".format(name, field(data.javaClass, "b").getFloat(data), field(data.javaClass, "c").getFloat(data), field(data.javaClass, "h").getFloat(data)) }
                    .getOrDefault("$name ?")
            } ?: "$name -"
        }
        from?.let { prev ->
            listOf(cx to prev.cx, cy to prev.cy, w to prev.w, h to prev.h).forEach { (next, old) -> next.continueFrom(old) }
            prev.r?.let { old -> r?.continueFrom(old) }
            // Held, it went with the card: its own springs' speed is long gone.
            if (prev.held) (listOf(cx, cy, w, h) + listOfNotNull(r)).forEach { it.kick(0f) }
        }
        // A close from the recents gesture starts at the finger's speed: vivo sends each channel's in
        // px/s (`u.o.h`), and SurfaceFlinger keeps the window going at it. The width's (~−6000 px/s
        // on a hard swipe on the X300) shrinks the window to the icon's size in ~200 ms; the centre's
        // (up, −700…−2300 px/s, and sideways toward the icon) keep it up and moving on its own
        // springs, which bring it down to the icon in ~400 ms, as the home screen zooms in.
        fun speedOf(name: String) = channel(name)?.let { data -> runCatching { field(data.javaClass, "h").getFloat(data) }.getOrNull() } ?: 0f
        val widthSpeed = speedOf("e")
        val gesture = !open && from == null && widthSpeed != 0f
        // The gesture took the open over and threw the card home: the close goes on from the card
        // with the same throw ([throwFromCard]). Its centre is on the screen as the card's; its width
        // is the genie's at the card's scale, so the finger's speed is the genie's divided by it.
        val thrown = !open && from?.held == true && widthSpeed != 0f
        if (gesture || thrown) {
            val share = SettingCache.int(SETTING_THROW, THROW_DEFAULT).coerceIn(THROWS.typed()) / 100f
            val scale = if (!thrown) 1f else from?.takeIf { it.cardTo != null }?.let { cardMove(it, System.nanoTime())?.sx } ?: 1f
            fun kick(channel: Channel, speed: Float, span: Float) {
                if (abs(span) > 1f) channel.kick(speed * share / span)
            }
            kick(w, widthSpeed / max(0.2f, scale), full.width() - icon.width())
            kick(cx, speedOf("c").coerceIn(-FASTEST_CENTRE, FASTEST_CENTRE), full.centerX() - icon.centerX())
            kick(cy, (speedOf("d") * RISE).coerceIn(-FASTEST_CENTRE, FASTEST_CENTRE), full.centerY() - icon.centerY())
        }
        val run = Run(
            layer = layer,
            icon = icon,
            full = full,
            open = open,
            scale = scale,
            intensity = INTENSITY * strength,
            tilt = SettingCache.int(SETTING_TILT, TILT_DEFAULT).coerceIn(TILTS_TYPED) / 100f,
            perspective = SettingCache.int(SETTING_PERSPECTIVE, PERSPECTIVE_DEFAULT).coerceIn(PERSPECTIVES.typed()) / 100f,
            hold = SettingCache.int(SETTING_HOLD, HOLD_DEFAULT).coerceIn(HOLDS.typed()) / 100f,
            classic = SettingCache.int(SETTING_STYLE, STYLE_DEFAULT) == STYLE_V1,
            flip = smooth((FLIP_HI - iconY) / (FLIP_HI - FLIP_LO)),
            cx = cx,
            cy = cy,
            w = w,
            h = h,
            r = r,
            follow = gesture || thrown || from?.follow == true,
            radiusIcon = radiusIcon,
            radiusFull = radiusFull,
            iconBitmap = iconBitmap ?: from?.iconBitmap,
            content = content,
            bounds = bounds,
            background = apps.firstNotNullOfOrNull { taskBackground(it) } ?: themeBackground(activity),
            springs = "cx ${cx.spring} ${cx.curve} cy ${cy.spring} ${cy.curve} w ${w.spring} ${w.curve} h ${h.spring} ${h.curve} " +
                "r ${r?.spring} ${radius?.first}..${radius?.second} corner $corner picture $pictureRadius" +
                (from?.let { " | goes on from #${it.handle} at w=%.3f".format(it.w.value) } ?: "")
        )
        run.from = from
        from?.taken = true
        // A thrown window is moving already: its clock runs from the first frame, with no ease-in.
        if (gesture) run.easing = false
        run.motion = "$motion start $start target $target"
        run.iconSource = (if (picture != null) "morph " else "data ") + "${vivoPicture?.width}x${vivoPicture?.height}" +
            (if (iconBitmap != null && iconBitmap !== vivoPicture) " -> ${iconBitmap.width}x${iconBitmap.height}" else "") +
            " ${iconBitmap?.colorSpace?.name}"
        run.targets += targets
        // The morph picture is this transition's: the next one waits for vivo's own.
        if (picture != null && morphPicture === picture) morphPicture = null
        hookCallback(runCatching { field(base, "e").get(transition) }.getOrNull())
        return run
    }

    /** The springs and rects of a reversed leg, from the reverse call's arguments. */
    private class Leg(val springs: List<Spring?>, val curves: List<Curve?>, val start: RectF?, val target: RectF?)

    private fun reverseLeg(args: Array<Any?>): Leg? {
        val third = args[2]
        if (third is FloatArray) {
            // reverseAppWindow(handle, open, springParams[24], delays, startRect, targetRect, ...):
            // per channel (centX, centY, width, height) a damping ratio at i and a stiffness at i + 6.
            val delays = args[3] as? LongArray
            val springs = (0..3).map { i ->
                val damping = third.getOrNull(i) ?: return@map null
                val stiffness = third.getOrNull(i + 6) ?: return@map null
                if (damping <= 0f || stiffness <= 0f) null
                else Spring(sqrt(stiffness), damping.coerceIn(0.05f, 4f), if (i == 3) (delays?.getOrNull(1) ?: 0L).toFloat() else 0f)
            }
            return Leg(springs, emptyList(), args[4] as? RectF, args[5] as? RectF)
        }
        third ?: return null
        // A spring set (`u.k` / `u.t`): its rect holder has the rects at a, b and the channels at c..f.
        val holder = generateSequence(third.javaClass as Class<*>) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .mapNotNull { f -> runCatching { f.isAccessible = true; f.get(third) }.getOrNull() }
            .firstOrNull { value ->
                val names = value.javaClass.declaredFields.filter { it.type == RectF::class.java }.map { it.name }
                "a" in names && "b" in names
            } ?: return null
        fun get(name: String) = runCatching { field(holder.javaClass, name).get(holder) }.getOrNull()
        val channels = listOf("c", "d", "e", "f").map { get(it) }
        return Leg(channels.map { it?.let { channel -> Spring.of(channel) } }, channels.map { Curve.of(it) }, get("a") as? RectF, get("b") as? RectF)
    }

    /** The stand-in's picture (`u.a`: the HardwareBuffer it shows, held in a weak reference). */
    private fun standInPicture(standIn: Any): WindowShots.Shot? = runCatching {
        val ref = generateSequence(standIn.javaClass as Class<*>) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull { WeakReference::class.java.isAssignableFrom(it.type) }
            ?.apply { isAccessible = true }?.get(standIn) as? WeakReference<*>
        val buffer = ref?.get() as? HardwareBuffer ?: return null
        if (buffer.isClosed) return null
        WindowShots.Shot(buffer, null, owned = false)
    }.getOrNull()

    /**
     * vivo's icon over the window: the transition's `IconAnimData` (`u.q` in 17.0.0.422, the only
     * field type with the icon's layer, buffer and rect).
     */
    private fun iconData(transition: Any): Any? = runCatching {
        generateSequence(transition.javaClass as Class<*>) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull { holder ->
                val types = holder.type.declaredFields.map { it.type.name }
                RectF::class.java.name in types && SurfaceControl::class.java.name in types && "android.graphics.GraphicBuffer" in types
            }
            ?.apply { isAccessible = true }?.get(transition)
    }.getOrNull()

    /**
     * Switches vivo's icon over the window off (its isShow, `a`). Its layer (IconWindow) stays
     * where the launcher hung it, clear, at the top left corner: SurfaceFlinger no longer moves it.
     * [GlassIconMaterial] may have given it a blur, which would show there as a frosted square.
     */
    private fun hideIcon(data: Any?) {
        runCatching {
            data ?: return
            field(data.javaClass, "a").setBoolean(data, false)
            generateSequence(data.javaClass as Class<*>) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .filter { it.type == SurfaceControl::class.java }
                .mapNotNull { f -> f.isAccessible = true; f.get(data) as? SurfaceControl }
                .forEach { GlassIconMaterial.clearMorphBlur(it) }
        }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "vivo's icon stays over the window: $it") }
    }

    /**
     * The icon's picture: vivo's icon buffer when it sends one, else the launcher's floating icon
     * view, which SurfaceFlinger draws by its drawing id (the data's long fields).
     */
    private fun iconPicture(data: Any?, activity: Activity): Bitmap? = runCatching {
        data ?: return null
        val fields = generateSequence(data.javaClass as Class<*>) { it.superclass }.flatMap { it.declaredFields.asSequence() }.toList()
        fields.firstOrNull { it.type.name == "android.graphics.GraphicBuffer" }?.let { f ->
            f.isAccessible = true
            f.get(data)?.let { graphic ->
                val buffer = HardwareBuffer::class.java.getMethod("createFromGraphicBuffer", graphic.javaClass).invoke(null, graphic) as? HardwareBuffer
                buffer?.let { b ->
                    val picture = Bitmap.wrapHardwareBuffer(b, null)?.let { hw -> hw.copy(Bitmap.Config.ARGB_8888, false).also { hw.recycle() } }
                    b.close()
                    picture?.let { return it }
                }
            }
        }
        val ids = fields.filter { it.type == Long::class.javaPrimitiveType }.mapNotNull { f ->
            f.isAccessible = true
            f.getLong(data).takeIf { it != Long.MIN_VALUE && it != 0L && it != -1L }
        }.toSet()
        if (ids.isEmpty()) return null
        val view = findView(activity.window.decorView) { it.uniqueDrawingId in ids } ?: return null
        pictureOf(view)
    }.getOrNull()

    /**
     * The icon's own part of vivo's picture. Unless glass binds the icon ([GlassIconMaterial] turns
     * the fill off), the launcher fills the picture out to the screen's proportions for SurfaceFlinger
     * (`IconControllerUtils` getFilledBitmap, `c1.d.a`), which crops it as the window's proportions go:
     * the icon at the top and its plate's last row stretched below it, 203×441 for a 203 px icon
     * (an icon taller than the screen's proportions is widened about its middle instead). The genie
     * draws its picture in the icon's proportions, so a filled one came in squashed to half its height,
     * the plate's stretched row filling the lower half, on every close and at the start of each open.
     */
    private fun iconPart(bitmap: Bitmap, icon: RectF): Bitmap {
        if (bitmap.isRecycled || icon.width() <= 0f || icon.height() <= 0f) return bitmap
        val w = bitmap.width
        val h = bitmap.height
        val aspect = icon.height() / icon.width()
        val ownH = (w * aspect).toInt().coerceIn(1, h)
        val ownW = (h / aspect).toInt().coerceIn(1, w)
        fun off(full: Int, own: Int) = full - own > max(PICTURE_FILL_SLACK, full * PICTURE_FILL_SHARE)
        return runCatching {
            when {
                off(h, ownH) -> Bitmap.createBitmap(bitmap, 0, 0, w, ownH)
                off(w, ownW) -> Bitmap.createBitmap(bitmap, (w - ownW) / 2, 0, ownW, h)
                else -> bitmap
            }
        }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "icon picture ${w}x$h in ${icon.toShortString()}: $it") }
            .getOrDefault(bitmap)
    }

    private fun findView(view: View, match: (View) -> Boolean): View? {
        if (match(view)) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findView(view.getChildAt(i), match)?.let { return it }
        return null
    }

    private fun pictureOf(view: View): Bitmap? {
        val image = view as? ImageView ?: findView(view) { it is ImageView && it.drawable != null } as? ImageView
        val drawable = image?.drawable
        if (drawable is BitmapDrawable && drawable.bitmap != null) return drawable.bitmap
        val source: View = image ?: view
        val w = if (drawable != null && drawable.intrinsicWidth > 0) drawable.intrinsicWidth else source.width
        val h = if (drawable != null && drawable.intrinsicHeight > 0) drawable.intrinsicHeight else source.height
        if (w <= 0 || h <= 0) return null
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        if (drawable != null) {
            val old = Rect(drawable.bounds)
            drawable.setBounds(0, 0, w, h)
            drawable.draw(canvas)
            drawable.bounds = old
        } else {
            source.draw(canvas)
        }
        return bitmap
    }

    /**
     * Picks the new genie's layer and creates or re-hangs it on the genie thread, waiting a little
     * for it: not the layer of a close that keeps flying under the new genie ([begin]).
     */
    private fun attachLayer(root: AttachedSurfaceControl, bounds: Rect, wide: Boolean): GenieLayer? {
        var chosen: GenieLayer? = null
        val done = CountDownLatch(1)
        handler.post {
            val keep = active?.takeIf { flies(it) }?.layer ?: leaving?.layer
            val layer = layers.firstOrNull { it !== keep && it.owner == null } ?: layers.first { it !== keep }
            val ok = runCatching { layer.attach(root, bounds.width(), bounds.height(), wide) }.getOrElse {
                HookDiagnostics.event(TAG, "CALLBACK_ERROR", "layer: $it", it)
                false
            }
            if (ok) chosen = layer
            done.countDown()
        }
        val ready = done.await(150, TimeUnit.MILLISECONDS)
        return if (ready) chosen else null
    }

    /** A close still on its way to the icon: it keeps flying when the next transition starts. */
    private fun flies(run: Run) = !run.open && !run.released && !run.finished

    /** The app's background as its task describes it (what its splash screen shows), if opaque. */
    private fun taskBackground(target: Any): Int? = runCatching {
        val info = target.javaClass.getField("taskInfo").get(target) ?: return null
        val description = field(info.javaClass, "taskDescription").get(info) ?: return null
        val color = description.javaClass.getMethod("getBackgroundColor").invoke(description) as Int
        color.takeIf { Color.alpha(it) == 255 }
    }.getOrNull()

    private fun themeBackground(activity: Activity): Int {
        val night = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        return if (night) Color.BLACK else Color.WHITE
    }

    /**
     * The corner of an icon picture (px of the picture): the radius of a circle cutting the corner
     * as deep along the diagonal, measured from the plate's edges in its alpha.
     */
    private fun pictureCorner(bitmap: Bitmap): Float? = runCatching {
        if (bitmap.isRecycled || bitmap.config == Bitmap.Config.HARDWARE) return null
        val w = bitmap.width
        val h = bitmap.height
        fun solid(x: Int, y: Int) = Color.alpha(bitmap.getPixel(x, y)) >= 128
        val left = (0 until w / 2).firstOrNull { solid(it, h / 2) } ?: return null
        val top = (0 until h / 2).firstOrNull { solid(w / 2, it) } ?: return null
        val inset = (0 until min(w, h) / 2).firstOrNull { solid(left + it, top + it) } ?: return null
        (inset / DIAGONAL_INSET).takeIf { it > 0f }
    }.getOrNull()

    /** The display's smallest corner radius (px), 0 if it has none. */
    private fun displayCorner(activity: Activity): Float = runCatching {
        val display = activity.display ?: return 0f
        listOf(RoundedCorner.POSITION_TOP_LEFT, RoundedCorner.POSITION_TOP_RIGHT, RoundedCorner.POSITION_BOTTOM_LEFT, RoundedCorner.POSITION_BOTTOM_RIGHT)
            .mapNotNull { display.getRoundedCorner(it)?.radius?.takeIf { r -> r > 0 } }
            .minOrNull()?.toFloat() ?: 0f
    }.getOrDefault(0f)

    private val fields = ConcurrentHashMap<Pair<Class<*>, String>, Field>()
    private fun field(owner: Class<*>, name: String): Field = fields.getOrPut(owner to name) {
        generateSequence(owner) { it.superclass }
            .firstNotNullOf { type -> runCatching { type.getDeclaredField(name) }.getOrNull() }
            .apply { isAccessible = true }
    }

    // ---------------------------------------------------------------------------------------
    // Genie thread

    private fun begin(run: Run) {
        if (run.finished) {
            run.content?.closeIfOwned()
            return
        }
        run.from?.let { prev ->
            // The broken genie's frame is still up: this one takes its layer and goes on from it.
            run.layer.owner = run
            prev.continued = true
            // Its window is the new transition's now: it is never shown for it.
            prev.released = true
            if (brokenRun === prev) brokenRun = null
            // The close the gesture threw home: the card stays clear while it flies.
            if (cardHidden === prev) cardHidden = if (run.open) null else run
            // It starts where the genie was drawn: moved onto the card, if it was held.
            val held = prev.cardTo?.let { cardMove(prev, System.nanoTime()) }?.takeIf { prev.held }
            run.carry = held?.let { prev.shownMove?.then(it) ?: it } ?: prev.shownMove
            run.carryQ0 = -1f
            run.carry?.let { run.trace?.append(" | carried $it") }
            finish(prev, why = "went on in the next transition")
            run.dir = prev.dir
            run.turnFrom = prev.dir
            run.turnStart = System.nanoTime()
            run.easing = false
            if (run.follow && !run.open && prev.held) throwFromCard(run, prev)
            run.layer.raise()
        }
        active?.takeIf { it !== run }?.let { old ->
            if (flies(old) && old.layer !== run.layer) {
                // It goes on to its icon under the new genie, as vivo's window would.
                leaving?.takeIf { it !== old }?.let { finish(it, why = "replaced") }
                leaving = old
                old.layer.lower()
                old.trace?.append(" | under the next genie at ${(System.nanoTime() - old.started) / 1_000_000L} ms")
            } else {
                finish(old, why = "replaced")
            }
        }
        leaving?.takeIf { it.layer === run.layer }?.let { finish(it, why = "replaced") }
        active = run
        val layer = run.layer
        layer.owner = run
        run.content?.let { shot ->
            // Going on from a broken genie, its picture of the window fades into the new one.
            val fade = run.from != null && layer.hasContent
            if (layer.setContent(shot.buffer, shot.space, fadeIn = fade) && fade) run.contentFadeStart = System.nanoTime()
            shot.closeIfOwned()
        }
        layer.setIcon(run.iconBitmap)
        // An open's window may be there already (a warm start) or come through vivo's swap; a
        // close has its capture already.
        run.captureDue = if (run.open && run.targets.isNotEmpty()) System.nanoTime() + FIRST_CAPTURE_DELAY_MS * 1_000_000L else Long.MAX_VALUE
        run.trace?.append(run.springs)
        if (announced.compareAndSet(false, true)) HookDiagnostics.applied(TAG, "genie layer on icon transitions")
        // The first frame goes out now, on the icon (or the full window): SurfaceFlinger already
        // shows the window clear. The genie's clock starts here, a little behind SurfaceFlinger's.
        run.legStart = System.nanoTime()
        step(run, run.legStart)
        if (!run.finished) layer.show()
        run.shown.countDown()
    }

    private fun reverse(handle: Int, open: Boolean, leg: Leg?, cleared: Boolean) {
        val run = live(handle)?.takeIf { !it.released }
        if (run == null) {
            // The genie ended between the reverse call and now: its leg went to SurfaceFlinger clear.
            if (cleared) runCatching { targetAlpha?.invoke(null, handle, 1f) }
            return
        }
        if (run.open == open) return
        val now = System.nanoTime()
        run.open = open
        run.reversals++
        // The rect at the icon may have moved (the launcher finds the icon again for a close).
        val icon = if (open) leg?.start else leg?.target
        if (icon != null && !icon.isEmpty) run.icon.set(icon)
        val springs = leg?.springs.orEmpty()
        val curves = leg?.curves.orEmpty()
        listOf(run.cx, run.cy, run.w, run.h).forEachIndexed { i, channel -> channel.turn(springs.getOrNull(i), curves.getOrNull(i)) }
        run.r?.turn(null, null)
        run.legStart = now
        run.easing = false
        run.turnFrom = run.dir
        run.turnStart = now
        run.landedAtMs = -1L
        run.sfEnded = false
        // Still on the way off the card: it comes back onto the new leg's way from where it is.
        run.carry = run.shownMove
        run.carryQ0 = -1f
        run.cardScaled = false
        // An open that was handing over turns into a close: vivo's reverse brought the alpha to 0 again.
        run.handedOver = false
        run.captureDue = if (open) 0L else Long.MAX_VALUE
        run.trace?.append(" | reverse to ${if (open) "open" else "close"} at ${(now - run.started) / 1_000_000L} ms: ${springs.joinToString()}")
        schedule()
    }

    private fun sfEnd(run: Run) {
        if (run.sfEnded) return
        run.sfEnded = true
        run.sfEndedAt = System.nanoTime()
        // SurfaceFlinger has let go of the window: an open's window must show whatever the genie does.
        if (run.open) release(run, "sf end")
        schedule()
    }

    private fun schedule() {
        if (framePosted) return
        val choreographer = choreographer ?: Choreographer.getInstance().also { choreographer = it }
        framePosted = true
        choreographer.postFrameCallback(frameCallback)
    }

    /** Draws a frame of [run]. Called by the frame callback, or right away (it then posts no second callback). */
    private fun step(run: Run, frameNanos: Long) {
        if (run.finished) return
        // Broken: its last frame stays for the next transition to go on from (held by the recents
        // gesture, it goes where the gesture's card is).
        if (run.broken != 0L) {
            // Its timers end it; should they not have, it still goes.
            if ((System.nanoTime() - run.broken) / 1_000_000L > BROKEN_LONGEST_MS && !run.continued) {
                if (cardHidden === run) completeBack(run, sync = false)
                release(run, "broken too long")
                finish(run, why = "broken too long")
                return
            }
            if (run.held && !run.continued && run.cardFrom != null) {
                // No new captures: once the gesture runs, an app may show less for a while (Chrome's
                // page goes for ~100–200 ms). The picture that is fading in still does.
                onCard(run)
                schedule()
            }
            return
        }
        if (run.interrupted) {
            finish(run, why = run.letGo)
            return
        }
        val now = max(frameNanos, run.legStart)
        val sinceLeg = (now - run.legStart) / 1_000_000f / run.scale
        // A reversed leg starts with vivo's reverse call, in step with SurfaceFlinger.
        val elapsed = if (run.easing) easeIn(sinceLeg) else sinceLeg + SF_LEAD_MS
        val goal = if (run.open) 1f else 0f
        run.channels.forEach { it.at(goal, elapsed) }
        if (run.turnStart != 0L) {
            val t = smooth((now - run.turnStart) / 1_000_000f / TURN_MS)
            run.dir = run.turnFrom + ((if (run.open) 0f else 1f) - run.turnFrom) * t
            if (t >= 1f) run.turnStart = 0L
        }
        val frame = run.frame
        val layer = run.layer
        val (least, most) = shape(run, frame)
        carry(run, frame)
        pictures(run, frame, now)
        if (!layer.draw(frame)) {
            // The window is clear at SurfaceFlinger: without the genie it must show. An open's
            // window fades in as it ends ([finish]); a close's is shown where it is.
            if (!run.open) release(run, "draw failed")
            finish(run, why = "draw failed")
            return
        }
        run.shownRect = RectF(frame.rect).apply { offset(frame.shiftX, frame.shiftY) }
        run.frames++
        val sinceStart = (now - run.started) / 1_000_000L
        run.trace?.let { trace ->
            // Every frame, to the landing: the first goes out before vivo returns the handle, and a
            // close flies on after SurfaceFlinger's end. Neither has SurfaceFlinger's progress.
            run.let {
                val sf = progressOf?.takeIf { run.handle >= 0 && !run.sfEnded }?.let { m -> runCatching { m.invoke(null, run.handle) as Float }.getOrNull() }
                trace.append(" | ${sinceStart}ms w=%.3f h=%.3f c=%.3f/%.3f s=%.0f/%.0f y=%.0f..%.0f x=%.0f..%.0f sf=%s".format(run.w.value, run.h.value, run.cx.value, run.cy.value, frame.shiftX, frame.shiftY,
                    frame.rect.top + frame.shiftY, frame.rect.bottom + frame.shiftY, frame.rect.left + frame.shiftX, frame.rect.right + frame.shiftX, sf?.let { "%.3f".format(it) }))
            }
        }
        if (run.open && run.captureDue <= now && !run.capturing && !run.handedOver) capture(run, now)

        if (run.open) {
            if (!run.handedOver && (least >= SETTLED || run.released)) {
                // The real window lies above the launcher's: vivo's alpha spring fades it in over
                // the genie, which stays under it until SurfaceFlinger is done.
                run.handedOver = true
                run.handedOverAt = now
                run.handOverMs = sinceStart
                if (!run.released) runCatching { targetAlpha?.invoke(null, run.handle, 1f) }
            }
            if (run.handedOver) {
                val since = (now - run.handedOverAt) / 1_000_000L
                val sfDone = run.released && (!run.sfEnded || (now - run.sfEndedAt) / 1_000_000L >= HANDOVER_TAIL_MS)
                if (sfDone || since >= HANDOVER_LONGEST_MS) {
                    finish(run, why = if (sfDone) "opened" else "opened, sf still running")
                    return
                }
            }
        } else {
            if (run.landedAtMs < 0 && most <= LANDED) run.landedAtMs = sinceStart
            if (run.sfEnded) {
                val since = (now - run.sfEndedAt) / 1_000_000L
                if ((run.landedAtMs >= 0 && since >= LAND_HOLD_MS) || (since >= LAND_WAIT_MS && sinceStart / run.scale >= LAND_BY_MS)) {
                    finish(run, why = "closed")
                    return
                }
            }
        }
        if (sinceStart / run.scale > LONGEST_MS) {
            finish(run, why = "timeout")
            return
        }
        schedule()
    }

    /**
     * The genie's shape for [run] now, into [out]. Returns how far its slowest edge has come from
     * the icon toward the screen's (an open is done at 1) and how far its fastest one has (a close
     * has landed at 0).
     *
     * vivo's width spring drives the shape. vivo's own height spring is left out, and so is its
     * centre, except after the recents gesture: they run apart (the height leads on the way out, the
     * centre on the way back), and the window they make goes past the top or the bottom of the
     * screen for icons up there or in the dock. Here every edge goes between the icon's and the
     * screen's, so it reaches the screen's edge as the spring settles and never goes past it.
     *
     * A close from the gesture is moved to vivo's centre ([Run.follow]), as SurfaceFlinger's window
     * is: thrown, its width is at the icon's size in ~200 ms while the centre, up with the finger,
     * comes down to the icon in ~400 ms, as the home screen zooms in. Tying the place to the width
     * would make the whole close faster the harder the swipe and pull it down as the finger goes up.
     * Only the last stretch of the centre's way is let go ([FOLLOW_LET_GO]): its slow tail.
     */
    private fun shape(run: Run, out: GenieLayer.Frame): Pair<Float, Float> {
        val icon = run.icon
        val full = run.full
        val q = grown(run, run.w.value)
        val span = span(run, q)
        val tall = span.tall
        val lead = span.lead
        val lag = span.lag
        val far = span.far
        val near = span.near
        var top = span.top
        var bottom = span.bottom
        val width = lerp(icon.width(), full.width(), q)
        val cx = lerp(icon.centerX(), full.centerX(), q)
        val cy = lerp(icon.centerY(), full.centerY(), tall)
        val classic = run.classic
        val mixStart = lerp(OPEN_MIX_START, if (classic) CLASSIC_MIX_START else CLOSE_MIX_START, run.dir)
        val mixEnd = lerp(OPEN_MIX_END, if (classic) CLASSIC_MIX_END else CLOSE_MIX_END, run.dir)
        val iconMix = 1f - smooth((q - mixEnd) / (mixStart - mixEnd))
        // The rows' bend ([GenieLayer.Frame.bend]): an open's, a funnel's and a v1 card's goes below
        // [NEAR_ICON]; a v2 card's from earlier, evenly, to the landing. Held to ~0.12 of growth
        // (460–464), its tilt came off in the last ~60 ms, all of it as the icon came in.
        val bendNear = smooth(q / NEAR_ICON)
        // Held past 100 % the tilt stays still closer to the icon; a steeper tilt is held no differently.
        val bendEven = min(1f, (q / max(CLOSE_BEND_LEAST, CLOSE_BEND_HELD + (1f - run.hold) * CLOSE_BEND_SPAN)).pow(CLOSE_BEND_POWER))
        val bend = if (classic) bendNear else lerp(bendNear, lerp(bendNear, bendEven, min(1f, run.tilt)), run.dir)
        // After the gesture the shape goes where SurfaceFlinger's window centre is, on the screen.
        var placeX = 0f
        var placeY = 0f
        var away = 0f
        if (run.follow) {
            val screen = run.bounds
            val mid = (top + bottom) / 2f
            placeX = lerp(icon.centerX(), full.centerX(), run.cx.value) - cx
            placeY = lerp(icon.centerY(), full.centerY(), run.cy.value) - mid
            // It stays on the screen as it shows: at the card's scale, if thrown from it ([carry]).
            val left = if (run.cardScaled) carryLeft(run, q) else 0f
            val halfW = width / 2f * (1f + (run.cardScaleX - 1f) * left)
            val halfH = (bottom - top) / 2f * (1f + (run.cardScaleY - 1f) * left)
            placeX = max(screen.left + halfW - cx, min(screen.right - halfW - cx, placeX))
            placeY = max(screen.top + halfH - mid, min(screen.bottom - halfH - mid, placeY))
            away = max(abs(run.cx.value), abs(run.cy.value))
            // vivo's centre comes in slower than the width at the end: held to it, the genie landed
            // at the icon's size 20–60 px off it (above a dock icon), went up as the centre lagged
            // and dropped into place after the icon had come in. It lets go of the centre on its
            // last stretch and lands on its own way, as the icon comes in. The stretch is measured on
            // the screen: where the card's centre and the icon's are level, as for the top rows, the
            // spring's value is many times the way left (10 for 25 px). u(2 − u) lets go the gentlest
            // way: the genie is never more than 4/3 as fast as the centre. A smoothstep made it 1.7 times
            // as fast on a hard throw, a push at the end (as letting go by the width did in 437).
            // v1 stays with the centre all the way.
            if (!classic) {
                val toIcon = hypot((full.centerX() - icon.centerX()) * run.cx.value, (full.centerY() - icon.centerY()) * run.cy.value)
                val u = min(1f, toIcon / (screen.height() * FOLLOW_LET_GO))
                val keep = lerp(1f, u * (2f - u), run.dir)
                placeX *= keep
                placeY *= keep
            }
        }
        // A close turns into the icon in its own outline ([GenieLayer.Frame.iconFit]): as the icon
        // comes in, the outline's height closes in on the icon's proportions, reaching them as it
        // lands, so the icon shows hardly stretched. The end at the icon keeps its own way (the
        // springs bring it onto the icon's edge and never past it) and only the far end comes in:
        // closed in about the middle (457–460), the end at the icon went past the icon's edge and
        // came back, ~50 px for the dock, and the icon dropped into place as it straightened. The
        // place after the gesture is the outline's before this, as it was before the icon lay on it.
        // The tilt is left alone: it straightens with the springs, as the rows' widths come down to
        // the icon's. Flattened on its own (458–459), the card straightened too early, then too sharply.
        // v1 keeps its outline and draws the icon in a box of its own proportions instead.
        val morph = if (classic) 0f else (1f - smooth(q / CLOSE_SHAPE_START)) * run.dir
        if (morph > 0f) {
            val boxH = width * icon.height() / max(1f, icon.width())
            val boxTop = lerp(bottom - boxH, top, run.flip)
            top = lerp(top, boxTop, morph)
            bottom = lerp(bottom, boxTop + boxH, morph)
        }
        out.rect.set(cx - width / 2f, top, cx + width / 2f, bottom)
        out.centerX = full.centerX()
        out.icon.set(icon)
        out.fullHalf = full.width() / 2f
        out.q = q
        out.lead = lead
        out.lag = lag
        out.bend = bend
        out.flip = run.flip
        // A close tilts like a card instead of pouring back as a funnel (settings).
        out.tilt = run.tilt * run.dir
        out.perspective = run.perspective * min(1f, run.tilt) * run.dir
        // vivo's radius is the full-size window's: SurfaceFlinger scales it with the window, so at
        // the icon it is the icon's own corner (305 of a 1216 px window is 51 px on a 203 px icon).
        // The shader scales it by the width of each end (the end at the icon is much narrower than
        // the window) and by how far the height has grown (it grows behind the width), mapped onto
        // the width's scale: the corners never look too round for how narrow or short the genie is.
        val grownY = ((bottom - top - icon.height()) / max(1f, full.height() - icon.height())).coerceIn(0f, 1f)
        out.heightScale = lerp(icon.width() / max(1f, full.width()), 1f, grownY)
        out.radius = lerp(run.radiusIcon, run.radiusFull, (run.r?.value ?: q).coerceIn(0f, 1f))
        out.shiftX = run.shiftX + placeX
        out.shiftY = run.shiftY + placeY
        out.iconMix = iconMix
        out.iconFit = if (classic) 0f else run.dir
        val boxHalfW = width / 2f
        val boxHalfH = boxHalfW * icon.height() / max(1f, icon.width())
        out.iconBox.set(cx - boxHalfW, cy - boxHalfH, cx + boxHalfW, cy + boxHalfH)
        // The splash: the icon at its own size in the middle, on the app's background filling in.
        val midY = (top + bottom) / 2f
        out.splashBox.set(cx - icon.width() / 2f, midY - icon.height() / 2f, cx + icon.width() / 2f, midY + icon.height() / 2f)
        val fill = smooth(q / SPLASH_FILL)
        val bg = run.background
        out.bg[0] = Color.red(bg) / 255f * fill
        out.bg[1] = Color.green(bg) / 255f * fill
        out.bg[2] = Color.blue(bg) / 255f * fill
        out.bg[3] = fill
        // The row at the icon grows as q^lag (the shader's), the end at the icon as `near`.
        val rowNear = q + (q.pow(lag) - q) * bend
        return min(near, rowNear) to max(max(q, far), away)
    }

    /** On the screen: x → sx·x + bx, y → sy·y + by. */
    private class Move(val sx: Float, val sy: Float, val bx: Float, val by: Float) {
        /** [weight] of the way from staying put to this. */
        fun part(weight: Float) = Move(1f + (sx - 1f) * weight, 1f + (sy - 1f) * weight, bx * weight, by * weight)

        /** This, then [next]. */
        fun then(next: Move) = Move(next.sx * sx, next.sy * sy, next.sx * bx + next.bx, next.sy * by + next.by)

        override fun toString() = "%.2f×%.2f%+.0f%+.0f".format(sx, sy, bx, by)

        companion object {
            /** Puts the rect [from] onto [to], each axis on its own. */
            fun of(from: RectF, to: RectF): Move {
                val kx = to.width() / max(1f, from.width())
                val ky = to.height() / max(1f, from.height())
                return Move(kx, ky, to.left - from.left * kx, to.top - from.top * ky)
            }
        }
    }

    /** How much of the new window picture shows over the previous one, and of the splash over it. */
    private fun pictures(run: Run, frame: GenieLayer.Frame, now: Long) {
        frame.fade = if (run.contentFadeStart != 0L) smooth((now - run.contentFadeStart) / 1_000_000f / CONTENT_FADE_MS) else 1f
        if (frame.fade >= 1f) run.contentFadeStart = 0L
        // An open with no window picture yet shows the splash; the first capture fades in over it.
        frame.splash = when {
            !run.layer.hasContent -> 1f
            run.revealStart != 0L -> {
                val reveal = smooth((now - run.revealStart) / 1_000_000f / CONTENT_FADE_MS)
                if (reveal >= 1f) run.revealStart = 0L
                1f - reveal
            }
            else -> 0f
        }
    }

    /**
     * The held genie goes along with the card from [rect] on. After waiting for a card that grew
     * from a point, from the genie's own width and top in the card's proportions, gliding there
     * over [CARD_CATCH_MS] from [at].
     */
    private fun cardStarts(run: Run, rect: RectF, at: Long) {
        val held = run.cardFrom
        run.cardStart = if (held != null && run.cardWaitedAt != 0L) {
            run.cardCaught = at
            RectF(held.left, held.top, held.right, held.top + held.width() * rect.height() / max(1f, rect.width()))
        } else RectF(rect)
        run.trace?.append(" | card caught up at ${(at - run.started) / 1_000_000L}ms")
    }

    /**
     * Where the held genie goes with the card at [now]: as the card has moved and grown since
     * [Run.cardStart]. After a card that grew from a point caught up, it glides into that over
     * [CARD_CATCH_MS] from where it waited. Null before the genie was held.
     */
    private fun cardMove(run: Run, now: Long): Move? {
        val from = run.cardStart ?: run.cardFrom ?: return null
        val move = Move.of(from, run.cardTo ?: from)
        return if (run.cardCaught == 0L) move else move.part(smooth((now - run.cardCaught) / 1_000_000f / CARD_CATCH_MS))
    }

    /**
     * The held genie on the gesture's card: its frame moved from the rect it was held at to the
     * card's. Its pictures go on fading (captures still come).
     */
    private fun onCard(run: Run) {
        val now = System.nanoTime()
        var move = cardMove(run, now) ?: return
        val to = run.cardTo ?: run.cardStart ?: run.cardFrom ?: return
        pictures(run, run.frame, now)
        val fit = if (run.backAsked != 0L) smooth((System.nanoTime() - run.backAsked) / 1_000_000f / BACK_FIT_MS) else 0f
        val held = run.frame
        if (fit > 0f) {
            // Given back: the genie keeps its own proportions on the card ([Run.cardStart]), a few
            // per cent shorter than vivo's card, and still bends toward the icon (narrower at that
            // end); their pictures would show side by side as one fades into the other. It first
            // straightens into the full window's rect and fits onto the card (no close can go on
            // from it any more), its picture stretching with it as the card's does.
            val box = RectF(
                held.centerX - held.fullHalf + held.shiftX, held.rect.top + held.shiftY,
                held.centerX + held.fullHalf + held.shiftX, held.rect.bottom + held.shiftY
            )
            val exact = Move.of(box, to)
            move = Move(
                move.sx + (exact.sx - move.sx) * fit, move.sy + (exact.sy - move.sy) * fit,
                move.bx + (exact.bx - move.bx) * fit, move.by + (exact.by - move.by) * fit
            )
        }
        moveFrame(held, run.moved, move)
        if (fit > 0f) run.moved.apply {
            q += (1f - q) * fit
            lead += (1f - lead) * fit
            lag += (1f - lag) * fit
            bend += (1f - bend) * fit
            perspective *= 1f - fit
        }
        run.layer.draw(run.moved)
        if (run.backStart != 0L && !run.backDone) {
            // Giving the card back: the genie fades on it, the card comes in (with the finger still,
            // vivo sends no updates: its last one goes again at the alpha so far).
            val now = System.nanoTime()
            val fitted = (now - run.backAsked) / 1_000_000L >= BACK_FIT_MS - BACK_FIT_LEAD_MS
            val settled = run.cardStep < BACK_SETTLE_PX || (now - lastCardAt) / 1_000_000L >= BACK_SETTLE_QUIET_MS
            if (run.backStart > now && fitted && settled) {
                run.backStart = now
                run.trace?.append(" | fade from ${(now - run.started) / 1_000_000L} ms (card step %.1f px)".format(run.cardStep))
            }
            run.layer.show(backGenie(run, now))
            if ((now - lastCardAt) / 1_000_000L >= CARD_QUIET_MS) {
                val share = backCard(run, now)
                mainHandler.post { if (!run.backDone) reapplyCard(share) }
            }
            if ((now - run.backStart) / 1_000_000f >= BACK_MS) completeBack(run, sync = false)
        }
        run.trace?.let { trace ->
            val m = run.moved
            trace.append(" | card ${(System.nanoTime() - run.started) / 1_000_000L}ms y=%.0f..%.0f x=%.0f..%.0f".format(m.rect.top + m.shiftY, m.rect.bottom + m.shiftY, m.rect.left + m.shiftX, m.rect.right + m.shiftX))
        }
    }

    /**
     * A genie that goes on from one moved onto the gesture's card starts there and comes back onto
     * its own way as it goes: moved in proportion to how much growth is left to its goal (all of it
     * at its first frame, none at the icon or the screen).
     */
    private fun carry(run: Run, frame: GenieLayer.Frame) {
        if (run.cardScaled) {
            // Thrown from the card: its scale shrinks to none about the genie's centre.
            val left = carryLeft(run, frame.q)
            if (left <= 0f) {
                run.cardScaled = false
                run.shownMove = null
                return
            }
            val sx = 1f + (run.cardScaleX - 1f) * left
            val sy = 1f + (run.cardScaleY - 1f) * left
            val cx = frame.rect.centerX() + frame.shiftX
            val cy = frame.rect.centerY() + frame.shiftY
            val move = Move(sx, sy, cx * (1f - sx), cy * (1f - sy))
            run.shownMove = move
            moveFrame(frame, frame, move)
            return
        }
        val carry = run.carry ?: return
        val left = carryLeft(run, frame.q)
        if (left <= 0f) {
            run.carry = null
            run.shownMove = null
            return
        }
        val move = carry.part(left)
        run.shownMove = move
        moveFrame(frame, frame, move)
    }

    /**
     * A close thrown from a held open goes on from the card as vivo's goes on from an open app's
     * ([Run.follow]): its centre starts where the card's is on the screen (vivo's centre channels,
     * keeping the finger's speed: up and along the swipe, then down into the icon), and the genie
     * is at the card's scale there, coming back to its own about its centre as it shrinks ([carry]).
     * Coming back onto its own way instead (the card's move faded out with the growth, as an
     * unthrown one does) pulled a card dragged up straight down, ~350 px over the close, and the
     * throw upward never showed.
     */
    private fun throwFromCard(run: Run, prev: Run) {
        val icon = run.icon
        val full = run.full
        // What showed last: the genie on the card.
        val shown = if (prev.cardFrom != null && prev.moved.rect.width() > 0f) prev.moved else prev.frame
        val centreX = shown.rect.centerX() + shown.shiftX
        val centreY = shown.rect.centerY() + shown.shiftY
        val q = grown(run, run.w.value)
        val span = span(run, q)
        val width = lerp(icon.width(), full.width(), q)
        run.cardScaleX = shown.rect.width() / max(1f, width)
        run.cardScaleY = shown.rect.height() / max(1f, span.bottom - span.top)
        run.cardScaled = true
        run.carry = null
        run.carryQ0 = -1f
        fun at(channel: Channel, place: Float, from: Float, to: Float) {
            if (abs(to - from) > 1f) channel.moveTo((place - from) / (to - from))
        }
        at(run.cx, centreX, icon.centerX(), full.centerX())
        at(run.cy, centreY, icon.centerY(), full.centerY())
        run.trace?.append(" | thrown from the card at %.0f/%.0f ×%.2f/%.2f: centre %.3f/%.3f v%.2f/%.2f".format(
            centreX, centreY, run.cardScaleX, run.cardScaleY, run.cx.value, run.cy.value, run.cx.speed, run.cy.speed))
    }

    /** How much of the way from the carried leg's start to its goal is left ([carry]): 1 at its first frame, 0 there. */
    private fun carryLeft(run: Run, q: Float): Float {
        val goal = if (run.open) 1f else 0f
        if (run.carryQ0 < 0f) run.carryQ0 = q
        val span = abs(run.carryQ0 - goal)
        return if (span < 1e-3f) 0f else (abs(q - goal) / span).coerceIn(0f, 1f)
    }

    /**
     * [src] moved by [move] into [out] (may be the same). The shader's shape lies in the frame's own
     * space, put on the screen by the shift: the space is scaled, the shift scaled and moved.
     */
    private fun moveFrame(src: GenieLayer.Frame, out: GenieLayer.Frame, move: Move) {
        if (out !== src) out.set(src)
        val sx = move.sx
        val sy = move.sy
        fun RectF.scaled() = set(left * sx, top * sy, right * sx, bottom * sy)
        out.rect.scaled()
        out.icon.scaled()
        out.iconBox.scaled()
        out.splashBox.scaled()
        out.centerX *= sx
        out.fullHalf *= sx
        out.radius *= min(sx, sy)
        out.shiftX = out.shiftX * sx + move.bx
        out.shiftY = out.shiftY * sy + move.by
    }

    /** The genie's height for a width growth [q]: how tall it has grown, the funnel's powers, its ends. */
    private class Span(val tall: Float, val lead: Float, val lag: Float, val far: Float, val near: Float, val top: Float, val bottom: Float)

    /** How far a width spring at [value] has grown: a close lands [LAND_EARLY] before the spring does. */
    private fun grown(run: Run, value: Float): Float {
        val early = LAND_EARLY * run.dir
        return ((value - early) / (1f - early)).coerceIn(0f, 1f)
    }

    private fun span(run: Run, q: Float): Span {
        val icon = run.icon
        val full = run.full
        // 1 while it opens; a close's deformation fades out on its way into the icon ([CLOSE_CALM]):
        // the height's lag always, the ends' powers as far as the tilt is not held ([SETTING_HOLD]).
        val settle = smooth(q / CLOSE_CALM)
        val calm = lerp(1f, settle, run.dir)
        val ends = lerp(1f, lerp(settle, 1f, min(1f, run.hold * run.tilt)), run.dir)
        val tall = q.pow(1f + (TALL_LAG - 1f) * calm)
        val g = run.intensity
        val lead = 1f + (1f / (1f + LEAD * g) - 1f) * ends
        val lag = 1f + LAG * g * ends * lerp(1f, if (run.classic) 1f else CLOSE_PULL, run.dir)
        // Height: the far end runs ahead, the end at the icon stays behind; both fade out near the
        // icon, where the shape is the icon's rect.
        val env = smooth(tall / NEAR_ICON)
        val far = tall + (tall.pow(lead) - tall) * env * lerp(1f, CLOSE_RISE, run.dir)
        val near = tall + (tall.pow(lag) - tall) * env
        var top = lerp(icon.top, full.top, lerp(far, near, run.flip))
        var bottom = lerp(icon.bottom, full.bottom, lerp(near, far, run.flip))
        val shortest = max(8f, icon.height() * 0.5f)
        if (bottom - top < shortest) {
            val anchor = lerp(bottom - shortest, top, run.flip)
            top = anchor
            bottom = anchor + shortest
        }
        return Span(tall, lead, lag, far, near, top, bottom)
    }

    /** The first leg's clock: from standstill to real time over [EASE_IN_MS], then [EASE_IN_MS] / 2 behind. */
    private fun easeIn(ms: Float) = if (ms < EASE_IN_MS) ms * ms / (2f * EASE_IN_MS) else ms - EASE_IN_MS / 2f

    /** Asks for a capture of the app's window; it fades in over the content when it comes. */
    private fun capture(run: Run, now: Long) {
        val leash = run.targets.lastOrNull { it.isValid } ?: return
        run.capturing = true
        run.captureDue = now + CAPTURE_EVERY_MS * 1_000_000L
        val asked = System.nanoTime()
        // Small while the window is small; full size once it nearly fills the screen.
        val scale = if (run.w.value < 0.75f) CAPTURE_SCALE else 1f
        shotHandler.post {
            val shot = runCatching { WindowShots.capture(leash, run.bounds, scale) }.getOrNull()
            val took = (System.nanoTime() - asked) / 1_000_000L
            post {
                run.capturing = false
                run.trace?.append(" | capture ${(asked - run.started) / 1_000_000L}ms took ${took}ms ${if (shot == null) "failed" else ""}")
                if (shot == null) return@post
                val first = !run.layer.hasContent
                if (alive(run) && !run.handedOver && run.layer.setContent(shot.buffer, shot.space, fadeIn = !first)) {
                    run.captures++
                    run.captureMs = took
                    run.contentFadeStart = System.nanoTime()
                    // An open with no stand-in showed the splash so far: the window fades in over it.
                    if (first) run.revealStart = run.contentFadeStart
                    // A held genie draws no frames of its own: this one fades in all the same.
                    schedule()
                }
                shot.closeIfOwned()
            }
        }
    }

    /** Shows the app's leashes at full alpha, once SurfaceFlinger no longer animates them. */
    private fun showTargets(run: Run) {
        runCatching {
            val show = SurfaceControl.Transaction()
            run.targets.forEach { if (it.isValid) show.setAlpha(it, 1f) }
            show.apply()
        }
    }

    /** Puts the genie's rect, as it shows now, into the state vivo hands the recents gesture. */
    private fun handBack(run: Run, state: java.util.ArrayList<Any?>) {
        val rect = run.shownRect ?: return
        if (rect.isEmpty) return
        run.trace?.append(" | vivo's state ${INTERRUPT_RECTS.filter { it + 3 < state.size }.joinToString { i -> (i..i + 3).joinToString(",") { "${state[it]}" } }}")
        INTERRUPT_RECTS.filter { it + 3 < state.size && state[it] is Float }.forEach { i ->
            state[i] = rect.left
            state[i + 1] = rect.top
            state[i + 2] = rect.right
            state[i + 3] = rect.bottom
        }
        run.trace?.append(" | recents from ${rect.toShortString()}")
    }

    /** SurfaceFlinger let go of the window (end, cancel, recents): it shows as it is, from any thread. */
    private fun release(run: Run, why: String) {
        if (run.released) return
        run.letGo = why
        // From here on the genie draws no more frames: its last one stays under the window.
        if (run.open && !run.handedOver) run.interrupted = true
        run.released = true
        showTargets(run)
    }

    /**
     * Ends the genie of [run]. An open's window is shown (SurfaceFlinger fades it in, or it is set
     * visible if SurfaceFlinger let go of it); a close's window stays clear: it is leaving.
     */
    private fun finish(run: Run, why: String) {
        if (run.finished) return
        run.finished = true
        run.shown.countDown()
        if (run.open && !run.released) {
            if (!run.handedOver) runCatching { targetAlpha?.invoke(null, run.handle, 1f) }
            // When SurfaceFlinger ends, the window shows whatever its alpha came to.
            lastOpen = run
        }
        if (active === run) active = null
        if (leaving === run) leaving = null
        if (cardHidden === run) cardHidden = null
        if (run.backStart != 0L && !run.backDone) {
            // Ended while its card came in (the next transition took over): the card shows in full.
            run.backDone = true
            val call = lastCard
            mainHandler.post { if (lastCard === call) reapplyCard(1f, call) }
        }
        val layer = run.layer
        if (layer.owner === run) {
            if (!run.interrupted) {
                layer.hide()
                layer.owner = null
            } else {
                handler.postDelayed({
                    if (layer.owner === run) {
                        layer.hide()
                        layer.owner = null
                    }
                }, LET_GO_HOLD_MS)
            }
        }
        if (active == null && leaving == null) {
            handler.removeCallbacks(trimLayers)
            handler.postDelayed(trimLayers, TRIM_IDLE_MS)
        }
        HookDiagnostics.event(TAG, "TRACE", "#${run.handle} ${if (run.open) "open" else "close"} $why: " +
            "${run.frames} frames in ${(System.nanoTime() - run.started) / 1_000_000L} ms, hand-over at ${run.handOverMs} ms, " +
            "landed at ${run.landedAtMs} ms, sf end ${if (run.sfEnded) (run.sfEndedAt - run.started) / 1_000_000L else -1} ms, " +
            "held ${run.heldMs} ms, reversals ${run.reversals}, captures ${run.captures} (last ${run.captureMs} ms), content ${run.content?.let { it.space?.name ?: "untagged" }}, icon ${run.iconSource}, ${if (run.classic) "v1" else "v2"}, ${run.motion}" +
            (run.trace?.let { "\n$it" } ?: ""), once = false)
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    /** Smoothstep of [x] clamped to 0..1. */
    private fun smooth(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}

/** Captures of a window's layer through SurfaceFlinger (the launcher may read the frame buffer). */
internal object WindowShots {
    private val api by lazy {
        runCatching {
            val owner = listOf("android.window.ScreenCaptureInternal", "android.window.ScreenCapture")
                .firstNotNullOf { runCatching { Class.forName(it) }.getOrNull() }
            val args = Class.forName("${owner.name}\$LayerCaptureArgs")
            val builder = Class.forName("${owner.name}\$LayerCaptureArgs\$Builder")
            Api(
                builder.getConstructor(SurfaceControl::class.java),
                builder.getMethod("setChildrenOnly", Boolean::class.javaPrimitiveType),
                builder.getMethod("setSourceCrop", Rect::class.java),
                builder.getMethod("setFrameScale", Float::class.javaPrimitiveType),
                builder.methods.first { it.name == "build" && args.isAssignableFrom(it.returnType) },
                owner.getMethod("captureLayers", args)
            )
        }.onFailure { HookDiagnostics.event("AppLaunchMotion", "UNSUPPORTED_SIGNATURE", "layer capture: $it") }.getOrNull()
    }

    private class Api(
        val builder: java.lang.reflect.Constructor<*>,
        val childrenOnly: Method,
        val crop: Method,
        val scale: Method,
        val build: Method,
        val capture: Method
    )

    /** A window picture: a hardware buffer and its colour space. */
    class Shot(val buffer: HardwareBuffer, val space: ColorSpace?, val owned: Boolean = true) {
        fun closeIfOwned() {
            if (owned) runCatching { buffer.close() }
        }
    }

    /** The children of [leash] (the window under the animation's leash). */
    fun capture(leash: SurfaceControl, bounds: Rect, scale: Float): Shot? {
        val api = api ?: return null
        if (!leash.isValid) return null
        val builder = api.builder.newInstance(leash)
        api.childrenOnly.invoke(builder, true)
        api.crop.invoke(builder, Rect(0, 0, bounds.width(), bounds.height()))
        api.scale.invoke(builder, scale)
        val shot = api.capture.invoke(null, api.build.invoke(builder)) ?: return null
        val buffer = shot.javaClass.getMethod("getHardwareBuffer").invoke(shot) as? HardwareBuffer ?: return null
        val space = shot.javaClass.getMethod("getColorSpace").invoke(shot) as? ColorSpace
        return Shot(buffer, space)
    }
}
