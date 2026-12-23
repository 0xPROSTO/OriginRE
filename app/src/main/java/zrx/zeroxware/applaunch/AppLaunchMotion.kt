package zrx.zeroxware.applaunch

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Parcel
import android.view.AttachedSurfaceControl
import android.view.RoundedCorner
import android.view.SurfaceControl
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import zrx.zeroxware.app.TYPED_MAX
import zrx.zeroxware.app.typed
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.SettingCache
import zrx.zeroxware.core.smoothstep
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
 *
 * Here are the settings and the hooks. [VivoTransition] reads what vivo sends, [GenieRun] is one
 * window's genie, [GenieStage] plays it, [GenieShape] gives its outline, [IconPicture] its icon, and
 * [GenieCard] keeps it on the recents gesture's card.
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
     * How much of its tilt a close keeps down to the icon, percent: 0 straightens it out early (from
     * 0.4 of the width's growth on; in v2 its rows from 0.48), 100 keeps it until the last frames
     * turn it into the icon ([GenieShape]).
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
     * Which close: [STYLE_V1], the first one, keeps the card's tilt to the last frames and
     * the icon comes in at its own proportions in the card's middle as the card fades around it;
     * [STYLE_V2] flies into the icon more softly and turns into it in its own outline. Opens are the same.
     */
    const val SETTING_STYLE = "zeroxware_app_genie_style"
    const val STYLE_V1 = 1
    const val STYLE_V2 = 2
    const val STYLE_DEFAULT = STYLE_V2

    /** The feature's name in the diagnostics and in its kill switch, for the genie's other classes too. */
    const val FEATURE = "AppLaunchMotion"

    /** Genie intensity at 100 % [SETTING_STRENGTH]. */
    private const val INTENSITY = 2.2f
    /** Icons whose centre sits below this share of the screen height are in the dock. */
    private const val DOCK_LINE = 0.8f
    /** Icon height (share of the screen) between which the funnel turns from narrowing down to up. */
    private const val FLIP_LO = 0.4f
    private const val FLIP_HI = 0.6f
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
    /** vivo's morph picture is the icon's if it came this recently. */
    private const val PICTURE_FRESH_MS = 3000L
    /** vivo's call to SurfaceFlinger waits at most this long for the genie's first frame. */
    private const val FIRST_FRAME_WAIT_MS = 40L
    /** vivo's END_LAST_APP_WINDOW, END_WINDOW_ANIM and CANCEL_ANIMATION to SurfaceFlinger. */
    private val ENDING_EVENTS = setOf(1, 2, 3)
    private const val EVENT_CANCEL = 3
    private const val CLEAR_WINDOWS_KEPT = 8
    /** Where the window's alpha is in what upSlideInterrupt returns. */
    private val INTERRUPT_ALPHAS = listOf(5, 15)
    /** The callback binder's onAnimationFinished. */
    private const val CALLBACK_FINISHED = 1

    private val installed = AtomicBoolean(false)
    private val skips = AtomicInteger(0)
    /** The latest transitions whose window the genie made clear (their handles). */
    private val clearWindows = Collections.synchronizedSet(LinkedHashSet<Int>())
    private val preparing = ThreadLocal<GenieRun?>()
    /** The reverse call on this thread had its alpha cleared (before → after of the same call). */
    private val reverseCleared = ThreadLocal<Boolean>()
    @Volatile private var home: WeakReference<Activity>? = null
    /** The classes of SurfaceFlinger's callback binders hooked so far. */
    private val callbacks = ConcurrentHashMap.newKeySet<Class<*>>()
    /** The last picture vivo put on its flying icon (IconWindow.updateBuffer), and when. */
    @Volatile private var morphPicture: Bitmap? = null
    @Volatile private var morphPictureAt = 0L

    /**
     * The launcher's calls to SurfaceFlinger: static methods of `AnimationServer`, obfuscated to
     * one-letter names, so each is matched by its whole signature.
     */
    private class Server(val type: Class<*>) {
        private val int = Int::class.javaPrimitiveType!!
        private val float = Float::class.javaPrimitiveType!!
        private val boolean = Boolean::class.javaPrimitiveType!!
        private val statics = type.declaredMethods.filter { Modifier.isStatic(it.modifiers) }

        private fun method(name: String, returns: Class<*>, vararg params: Class<*>) =
            statics.firstOrNull { it.name == name && it.returnType == returns && it.parameterTypes.contentEquals(params) }

        val starts = listOfNotNull(method("m", int, Any::class.java), method("n", int, Any::class.java))
        /** (handle, event): an animation ends or is cancelled. */
        val event = method("a", Void.TYPE, int, int)
        /** upSlideInterrupt(handle): the window is taken over; returns where it is. */
        val interrupt = method("o", ArrayList::class.java, int)
        val retarget = method("q", Void.TYPE, int, RectF::class.java)
        /**
         * updateOffset: (handle, dx, dy) from where the home screen's page scroll began; the window
         * rides along with the page it closes onto.
         */
        val offset = method("h", Void.TYPE, int, float, float)
        val progress = method("c", float, int)
        /** updateTargetAlpha(handle, alpha). */
        val targetAlpha = method("p", Void.TYPE, int, float)
        /**
         * replaceAppWindow / updateWindowLeashs: (handle, app leashes, transaction). An open starts
         * on the stand-in alone; the app's leash arrives here once the app has a window.
         */
        val swaps = listOfNotNull(
            method("d", Void.TYPE, int, ArrayList::class.java, SurfaceControl.Transaction::class.java),
            method("r", Void.TYPE, int, ArrayList::class.java, SurfaceControl.Transaction::class.java)
        )
        /** reverseAppWindow / reverseAppWindow(spring set) / reverseVAppWindow: (handle, isOpenWindow, params...). */
        val reverses = statics.filter {
            it.name in setOf("e", "f", "g") && it.returnType == boolean &&
                it.parameterTypes.size >= 3 && it.parameterTypes[0] == int && it.parameterTypes[1] == boolean
        }

        override fun toString() = "${type.name}: starts=${starts.size} event=${event != null} interrupt=${interrupt != null} " +
            "reverses=${reverses.size} swaps=${swaps.size} alpha=${targetAlpha != null}"
    }

    fun install(loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        val server = Server(HookDiagnostics.findClass(LauncherNames.animationServer(loader), false, loader))
        if (server.starts.size != 2) {
            HookDiagnostics.event(FEATURE, "UNSUPPORTED_SIGNATURE", "$server")
            return
        }
        // The length works on its own; the genie needs every call that ends, turns or shows a window.
        val event = server.event
        val interrupt = server.interrupt
        val genie = event != null && interrupt != null && server.reverses.isNotEmpty() && server.swaps.size == 2 && server.targetAlpha != null
        if (!genie) HookDiagnostics.event(FEATURE, "UNSUPPORTED_SIGNATURE", "$server")
        hookStarts(server, genie)
        if (!genie) return
        GenieStage.progressOf = server.progress
        GenieStage.targetAlpha = server.targetAlpha
        hookHome(loader)
        hookPicture(loader)
        GenieCard.install(loader)
        hookEvents(event)
        hookInterrupt(interrupt)
        server.offset?.let(::hookOffset)
            ?: HookDiagnostics.event(FEATURE, "UNSUPPORTED_SIGNATURE", "${server.type.name}: no updateOffset, the genie stays put while the page scrolls")
        server.retarget?.let(::hookRetarget)
        server.swaps.forEach(::hookSwap)
        server.reverses.forEach(::hookReverse)
    }

    /** A transition goes to SurfaceFlinger: it gets its length, and the genie starts with it. */
    private fun hookStarts(server: Server, genie: Boolean) = server.starts.forEach {
        HookBridge.hookMethod(it, object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val transition = param.args[0] ?: return
                val vivo = VivoTransition.of(transition)
                val scale = vivo?.let(::stretch) ?: 1f
                preparing.set(null)
                if (!genie || !SettingCache.on(SETTING)) return
                val asked = System.nanoTime()
                val run = runCatching { if (vivo == null) skip("not a Transition: ${transition.javaClass.name}") else prepare(vivo, scale) }.getOrElse { e ->
                    HookDiagnostics.event(FEATURE, "CALLBACK_ERROR", "prepare: $e", e)
                    null
                } ?: return
                preparing.set(run)
                // The genie starts now and is on screen before SurfaceFlinger gets the
                // transition: from SurfaceFlinger's first frame on the real window is clear.
                val prepared = System.nanoTime()
                GenieStage.post { GenieStage.begin(run) }
                run.shown.await(FIRST_FRAME_WAIT_MS, TimeUnit.MILLISECONDS)
                run.heldMs = "${(prepared - asked) / 1_000_000L}+${(System.nanoTime() - prepared) / 1_000_000L}"
            }

            override fun afterSafe(param: MethodHookParam) {
                val run = preparing.get() ?: return
                preparing.set(null)
                val handle = param.result as? Int ?: -1
                run.handle = handle
                if (handle < 0) {
                    GenieStage.post { GenieStage.finish(run, why = "no handle") }
                    return
                }
                // Ended before its handle was known (its first frame failed): the window fades in.
                if (run.finished && run.open && !run.released && !run.handedOver) GenieStage.fadeIn(handle)
                synchronized(clearWindows) {
                    clearWindows += handle
                    if (clearWindows.size > CLEAR_WINDOWS_KEPT) clearWindows.remove(clearWindows.first())
                }
            }
        })
    }

    private fun hookEvents(event: Method) {
        HookBridge.hookMethod(event, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val what = param.args[1] as Int
                if (what !in ENDING_EVENTS) return
                val run = GenieStage.runOf(param.args[0] as Int) ?: return
                // A broken genie waits for the next transition (or gives the window back itself).
                if (run.broken != 0L) return
                val why = if (what == EVENT_CANCEL) "cancel" else "ended by vivo ($what)"
                if (run.open) {
                    // SurfaceFlinger has stopped animating the window: it shows from here on.
                    GenieStage.release(run, why)
                    GenieStage.post { if (GenieStage.alive(run)) GenieStage.finish(run, why) }
                } else {
                    // vivo ends a close before the genie lands: a hard swipe's window is in the icon
                    // at ~150 ms, and the next app's start ends the last close. A cancel comes when
                    // the recents gesture starts on the next app while this close still flies. The
                    // window is leaving all the same: it stays clear and the genie still lands, as
                    // after SurfaceFlinger's end.
                    run.trace?.append(" | $why at ${run.ageMs} ms")
                    GenieStage.post { if (GenieStage.alive(run)) GenieStage.sfEnd(run) }
                }
            }
        })
    }

    /**
     * A window taken over in flight: by the recents gesture, which moves it itself, visible, or by
     * vivo's next transition, which goes on from where the window is.
     */
    private fun hookInterrupt(interrupt: Method) {
        HookBridge.hookMethod(interrupt, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val handle = param.args[0] as Int
                // Whatever became of the genie by now (SurfaceFlinger may have let go first).
                if (handle !in clearWindows) return
                // The gesture's spring starts from the state SurfaceFlinger hands back (rect, radius,
                // alpha at 0..5 and again at 10..15), whose alpha is the genie's 0: it would fade the
                // window in.
                @Suppress("UNCHECKED_CAST")
                val state = param.result as? ArrayList<Any?>
                fun setAlpha(value: Float) = state?.let { INTERRUPT_ALPHAS.filter { i -> i < it.size }.forEach { i -> it[i] = value } }
                setAlpha(1f)
                val run = GenieStage.runOf(handle) ?: return
                val drawn = GenieStage.alive(run) && !run.released
                val recents = fromRecents()
                if (drawn && !recents) {
                    GenieStage.breakOff(run)
                    return
                }
                if (drawn && run.frames > 0) {
                    // The gesture's card starts from SurfaceFlinger's rect, and that is not where the
                    // genie is (vivo's height and centre run ahead of its width on the way out): a
                    // plain window would pop up around the genie. The card grows out of the genie's rect.
                    state?.let { GenieCard.handBack(run, it) }
                    if (GenieCard.hooked && run.open && !run.handedOver) {
                        // The genie stands in for the card, whose spring starts clear too.
                        setAlpha(0f)
                        GenieCard.hold(run)
                        return
                    }
                }
                GenieStage.release(run, "recents")
                GenieStage.post { if (GenieStage.alive(run)) GenieStage.finish(run, why = "recents") }
            }
        })
    }

    /** The recents gesture takes the window over (VivoSfAnimaHelper), rather than vivo's next transition. */
    private fun fromRecents() = Thread.currentThread().stackTrace.any { it.className.contains("VivoSfAnimaHelper") }

    private fun hookOffset(offset: Method) {
        HookBridge.hookMethod(offset, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val run = GenieStage.runOf(param.args[0] as Int) ?: return
                run.shiftX = param.args[1] as Float
                run.shiftY = param.args[2] as Float
            }
        })
    }

    /** The icon a close flies to has moved. */
    private fun hookRetarget(retarget: Method) {
        HookBridge.hookMethod(retarget, object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val handle = param.args[0] as Int
                val rect = RectF(param.args[1] as? RectF ?: return)
                GenieStage.post {
                    val run = GenieStage.live(handle)?.takeIf { !it.open } ?: return@post
                    if (rect.isEmpty) return@post
                    run.trace?.append(" | retarget at ${run.ageMs} ms: ${rect.toShortString()}")
                    run.icon.set(rect)
                }
            }
        })
    }

    /**
     * The app's window has come. SurfaceFlinger animates it with the transition's alpha (none): it
     * only has to be captured.
     */
    private fun hookSwap(swap: Method) {
        HookBridge.hookMethod(swap, object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val run = GenieStage.live(param.args[0] as Int) ?: return
                val leashes = (param.args[1] as? List<*>).orEmpty().filterIsInstance<SurfaceControl>()
                leashes.filter { it !in run.targets }.forEach { run.targets += it }
                if (run.released) GenieStage.showTargets(run)
                GenieStage.post { if (run.open && GenieStage.alive(run)) GenieStage.captureSoon(run) }
            }
        })
    }

    private fun hookReverse(reverse: Method) {
        HookBridge.hookMethod(reverse, object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                reverseCleared.set(false)
                val run = GenieStage.live(param.args[0] as Int)?.takeIf { !it.released } ?: return
                // The reversed leg keeps the window as transparent as the first one.
                runCatching { VivoTransition.clearReversedAlpha(param.args) }.onSuccess { reverseCleared.set(true) }.onFailure {
                    HookDiagnostics.event(FEATURE, "NOT_APPLIED", "reverse alpha: $it")
                    GenieStage.release(run, "reverse alpha")
                }
            }

            override fun afterSafe(param: MethodHookParam) {
                val cleared = reverseCleared.get() == true
                reverseCleared.set(false)
                if (param.result != true) return
                val handle = param.args[0] as Int
                val open = param.args[1] as Boolean
                val leg = runCatching { VivoTransition.reversedLeg(param.args) }.getOrNull()
                GenieStage.post { GenieStage.reverse(handle, open, leg, cleared) }
            }
        })
    }

    /**
     * IconWindow.updateBuffer (`u.f.q(Bitmap, SurfaceControl, String, isIcon, ...)`): the picture
     * vivo flies for the icon, glass included ([zrx.zeroxware.glass.GlassIconMaterial] puts it
     * there). Kept as a copy, since vivo recycles its pictures; a software one, which the genie
     * uploads to its own texture.
     */
    private fun hookPicture(loader: ClassLoader) {
        runCatching {
            val window = HookDiagnostics.findClass(LauncherNames.iconWindow(loader), false, loader)
            HookBridge.hookAllMethods(window, LauncherNames.iconWindowUpload(loader), object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    if (param.args.size < 4 || param.args[3] != true || !SettingCache.on(SETTING)) return
                    val picture = param.args[0] as? Bitmap ?: return
                    if (picture.isRecycled) return
                    morphPicture = picture.copy(Bitmap.Config.ARGB_8888, false) ?: return
                    morphPictureAt = System.nanoTime()
                }
            })
        }.onFailure { HookDiagnostics.event(FEATURE, "UNSUPPORTED_SIGNATURE", "IconWindow picture: $it") }
    }

    /** The launcher's activity: its window is where the genie's layer hangs. */
    private fun hookHome(loader: ClassLoader) {
        runCatching {
            HookBridge.hookAllMethods(ShakeToFall.lifecycle(loader), "onResume", object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    ShakeToFall.launcher(param)?.let { home = WeakReference(it) }
                    if (SettingCache.on(SETTING)) GenieStage.warm()
                }
            })
        }.onFailure { HookDiagnostics.event(FEATURE, "UNSUPPORTED_SIGNATURE", "launcher lifecycle: $it") }
    }

    /**
     * SurfaceFlinger's callback binder of a transition (`u.j`): code 1 is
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
                    try {
                        animationFinished(handle = data.readInt(), canceled = data.readBoolean(), interrupted = data.readBoolean())
                    } finally {
                        data.setDataPosition(at)
                    }
                }
            })
        }.onFailure { HookDiagnostics.event(FEATURE, "UNSUPPORTED_SIGNATURE", "callback ${type.name}: $it") }
    }

    private fun animationFinished(handle: Int, canceled: Boolean, interrupted: Boolean) {
        val run = GenieStage.runOf(handle) ?: return
        if (run.broken != 0L) return
        val why = "sf canceled=$canceled interrupted=$interrupted"
        // A canceled close (vivo's cancel, see [hookEvents]) keeps its window clear and its genie
        // landing: shown, the window would stand still as a plain rectangle where SurfaceFlinger stopped.
        val stop = interrupted || canceled && run.open
        if (run.open || stop) GenieStage.release(run, why)
        if (canceled && !stop) run.trace?.append(" | $why at ${run.ageMs} ms")
        GenieStage.post {
            if (!GenieStage.alive(run)) return@post
            if (stop) GenieStage.finish(run, why) else GenieStage.sfEnd(run)
        }
    }

    /** Stretches a transition by the length setting. Returns the duration scale it now has. */
    private fun stretch(transition: VivoTransition): Float {
        val vivo = transition.durationScale
        val percent = SettingCache.int(SETTING_DURATION, DURATION_DEFAULT).coerceIn(DURATIONS_TYPED)
        if (percent == DURATION_DEFAULT || vivo <= 0f) return vivo
        return (vivo * percent / 100f).also { transition.durationScale = it }
    }

    /** Logs why a transition gets no genie (counted: the log drops repeated lines). */
    private fun skip(why: String): Nothing? {
        HookDiagnostics.event(FEATURE, "TRACE", "no genie #${skips.incrementAndGet()}: $why", once = false)
        return null
    }

    /**
     * A transition the genie can play: between the rects [icon] and [full], over the window of
     * [activity]. [from]: the genie vivo broke to start this one, which goes on from it.
     */
    private class Flight(
        val open: Boolean, val icon: RectF, val full: RectF, val from: GenieRun?,
        val activity: Activity, val root: AttachedSurfaceControl, val bounds: Rect
    )

    /** Where [vivo] flies; null if it gets no genie. */
    private fun flight(vivo: VivoTransition, scale: Float): Flight? {
        if (!vivo.hasWindow) return skip("no window rects: $vivo")
        val open = vivo.open
        if (vivo.type != VivoTransition.TYPE_ICON) return skip("type ${vivo.type} $vivo open=$open")
        if (scale <= 0f) return skip("no length")
        val start = vivo.start ?: return null
        val target = vivo.target ?: return null
        // A transition vivo started from a broken one begins where that window was, not at the
        // icon or the screen: it goes on from that genie, between the same icon and screen.
        val from = GenieStage.brokenNow(open)
        val icon = RectF(if (open) from?.icon ?: start else target)
        val full = RectF(if (open) target else from?.full ?: start)
        if (icon.isEmpty || full.isEmpty) return skip("empty rect icon=$icon full=$full")
        if (SettingCache.int(SETTING_SCOPE, 0) == 0 && icon.centerY() < full.top + full.height() * DOCK_LINE) return null
        val activity = home?.get()?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return skip("no launcher activity")
        val root = activity.window?.decorView?.rootSurfaceControl ?: return skip("no root surface")
        val bounds = Rect(activity.windowManager.currentWindowMetrics.bounds)
        if (bounds.isEmpty) return null
        return Flight(open, icon, full, from, activity, root, bounds)
    }

    /** The icon's [bitmap], and [source]: what it was made from, for the log. [morph]: vivo's own flying picture. */
    private class IconShot(val bitmap: Bitmap?, val morph: Bitmap?, val source: String)

    private fun iconShot(vivo: VivoTransition, flight: Flight): IconShot {
        val morph = morphPicture?.takeIf { (System.nanoTime() - morphPictureAt) / 1_000_000L < PICTURE_FRESH_MS && !it.isRecycled }
        val whole = morph ?: IconPicture.of(vivo.iconData, flight.activity)
        val own = whole?.let { IconPicture.ownPart(it, flight.icon) }
        val source = (if (morph != null) "morph " else "data ") + "${whole?.width}x${whole?.height}" +
            (if (own != null && own !== whole) " -> ${own.width}x${own.height}" else "") + " ${own?.colorSpace?.name}"
        return IconShot(own, morph, source)
    }

    /**
     * A transition about to go to SurfaceFlinger: decides whether it gets the genie and gathers
     * what the genie needs. Changes the transition (its window clear, vivo's icon off) only once
     * all of it is there.
     */
    private fun prepare(vivo: VivoTransition, scale: Float): GenieRun? {
        val flight = flight(vivo, scale) ?: return null
        val targets = vivo.leashes
        val content = if (flight.open) vivo.standInPicture()
        else targets.firstNotNullOfOrNull { WindowShots.capture(it, flight.bounds, 1f) } ?: return skip("close: no capture of ${targets.size} targets")
        val icon = iconShot(vivo, flight)
        if (content == null && icon.bitmap == null) return skip("no picture")
        if (!vivo.hasAlpha) {
            content?.closeIfOwned()
            return skip("no alpha channel")
        }
        // On a wide-gamut display the layer draws in Display P3, as the launcher's window does.
        val wide = runCatching { flight.activity.display?.isWideColorGamut == true }.getOrDefault(false)
        val layer = flight.from?.layer ?: GenieStage.attachLayer(flight.root, flight.bounds, wide) ?: run {
            content?.closeIfOwned()
            return null
        }
        // From here on the genie takes the window.
        vivo.clearWindow()
        vivo.hideIcon()
        val run = createRun(vivo, flight, layer, content, icon, scale)
        run.targets += targets
        // The morph picture is this transition's: the next one waits for vivo's own.
        if (icon.morph != null && morphPicture === icon.morph) morphPicture = null
        hookCallback(vivo.callback)
        return run
    }

    private fun createRun(
        vivo: VivoTransition, flight: Flight, layer: GenieLayer, content: WindowShots.Shot?, iconShot: IconShot, scale: Float
    ): GenieRun {
        val open = flight.open
        val icon = flight.icon
        val full = flight.full
        val from = flight.from
        // The full-size window ends as the screen shows it: its corners are the display's, never rounder.
        val corner = displayCorner(flight.activity)
        val vivoRadius = vivo.radius
        val vivoRadiusFull = vivoRadius?.let { if (open) it.second else it.first } ?: 0f
        val vivoRadiusIcon = vivoRadius?.let { if (open) it.first else it.second } ?: 0f
        // At the icon the window lands on the icon's picture: its corners are no rounder than the
        // picture's own (vivo's icons are squircles, flatter than vivo's round corner there).
        val pictureRadius = iconShot.bitmap?.let { bitmap -> IconPicture.corner(bitmap)?.let { it * full.width() / bitmap.width } }
        val iconY = (icon.centerY() - full.top) / max(1f, full.height())
        // A close from the recents gesture starts at the finger's speed ([throwIn]).
        val swiped = !open && vivo.speed(VivoTransition.WIDTH) != 0f
        val gesture = swiped && from == null
        // The gesture took the open over and threw the card home: the close goes on from the card.
        val thrown = swiped && from?.held == true
        val at = if (open) 0f else 1f
        val run = GenieRun(
            layer = layer,
            icon = icon,
            full = full,
            open = open,
            scale = scale,
            intensity = INTENSITY * SettingCache.int(SETTING_STRENGTH, STRENGTH_DEFAULT).coerceIn(STRENGTHS.typed()) / 100f,
            tilt = SettingCache.int(SETTING_TILT, TILT_DEFAULT).coerceIn(TILTS_TYPED) / 100f,
            perspective = SettingCache.int(SETTING_PERSPECTIVE, PERSPECTIVE_DEFAULT).coerceIn(PERSPECTIVES.typed()) / 100f,
            hold = SettingCache.int(SETTING_HOLD, HOLD_DEFAULT).coerceIn(HOLDS.typed()) / 100f,
            classic = SettingCache.int(SETTING_STYLE, STYLE_DEFAULT) == STYLE_V1,
            flip = smoothstep((FLIP_HI - iconY) / (FLIP_HI - FLIP_LO)),
            cx = vivo.channel(VivoTransition.CENTRE_X, at),
            cy = vivo.channel(VivoTransition.CENTRE_Y, at),
            w = vivo.channel(VivoTransition.WIDTH, at),
            h = vivo.channel(VivoTransition.HEIGHT, at),
            r = if (vivo.hasRadius) vivo.channel(VivoTransition.RADIUS, at) else null,
            follow = gesture || thrown || from?.follow == true,
            radiusIcon = from?.radiusIcon ?: pictureRadius?.let { if (vivoRadiusIcon > 0f) min(it, vivoRadiusIcon) else it } ?: vivoRadiusIcon,
            radiusFull = from?.radiusFull ?: if (corner > 0f) min(vivoRadiusFull, corner) else vivoRadiusFull,
            iconBitmap = iconShot.bitmap ?: from?.iconBitmap,
            content = content,
            bounds = flight.bounds,
            background = vivo.taskBackground() ?: themeBackground(flight.activity)
        )
        from?.let { prev ->
            run.from = prev
            prev.taken = true
            run.channels.zip(prev.channels).forEach { (next, old) -> next.continueFrom(old) }
            // Held, it went with the card: its own springs' speed is long gone.
            if (prev.held) run.channels.forEach { it.kick(0f) }
        }
        if (gesture || thrown) throwIn(run, vivo, from?.takeIf { thrown && it.cardTo != null })
        // A thrown window is moving already: its clock runs from the first frame, with no ease-in.
        if (gesture) run.easing = false
        run.springs = "cx ${run.cx} cy ${run.cy} w ${run.w} h ${run.h} r ${run.r?.spring} ${vivoRadius?.first}..${vivoRadius?.second} " +
            "corner $corner picture $pictureRadius" + (from?.let { " | goes on from #${it.handle} at w=%.3f".format(it.w.value) } ?: "")
        run.motion = "${vivo.describe()} start ${vivo.start} target ${vivo.target}"
        run.iconSource = iconShot.source
        return run
    }

    /**
     * Starts a close from the recents gesture at the finger's speed: vivo sends each channel's, and
     * SurfaceFlinger keeps the window going at it. The width's (~−6000 px/s on a hard swipe on the
     * X300) shrinks the window to the icon's size in ~200 ms; the centre's (up, −700…−2300 px/s, and
     * sideways toward the icon) keep it up and moving on its own springs, which bring it down to the
     * icon in ~400 ms, as the home screen zooms in. [card]: the genie the gesture threw home as a
     * card ([GenieShape.throwFromCard]). The width is the genie's at the card's scale, so the
     * finger's speed is the genie's divided by it.
     */
    private fun throwIn(run: GenieRun, vivo: VivoTransition, card: GenieRun?) {
        val share = SettingCache.int(SETTING_THROW, THROW_DEFAULT).coerceIn(THROWS.typed()) / 100f
        val scale = card?.let { GenieCard.move(it, System.nanoTime())?.sx } ?: 1f
        fun kick(channel: Channel, speed: Float, span: Float) {
            if (abs(span) > 1f) channel.kick(speed * share / span)
        }
        val sideways = vivo.speed(VivoTransition.CENTRE_X)
        val up = vivo.speed(VivoTransition.CENTRE_Y) * RISE
        kick(run.w, vivo.speed(VivoTransition.WIDTH) / max(0.2f, scale), run.full.width() - run.icon.width())
        kick(run.cx, sideways.coerceIn(-FASTEST_CENTRE, FASTEST_CENTRE), run.full.centerX() - run.icon.centerX())
        kick(run.cy, up.coerceIn(-FASTEST_CENTRE, FASTEST_CENTRE), run.full.centerY() - run.icon.centerY())
    }

    private fun themeBackground(activity: Activity): Int {
        val night = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        return if (night) Color.BLACK else Color.WHITE
    }

    /** The display's smallest corner radius (px), 0 if it has none. */
    private fun displayCorner(activity: Activity): Float = runCatching {
        val display = activity.display ?: return 0f
        listOf(RoundedCorner.POSITION_TOP_LEFT, RoundedCorner.POSITION_TOP_RIGHT, RoundedCorner.POSITION_BOTTOM_LEFT, RoundedCorner.POSITION_BOTTOM_RIGHT)
            .mapNotNull { display.getRoundedCorner(it)?.radius?.takeIf { r -> r > 0 } }
            .minOrNull()?.toFloat() ?: 0f
    }.getOrDefault(0f)
}
