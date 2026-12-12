package zrx.zeroxware.system

import android.content.Context
import android.content.ContextWrapper
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.PixelCopy
import android.view.View
import android.view.inputmethod.InputMethodManager
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import zrx.zeroxware.app.on
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.ScopeTargets
import zrx.zeroxware.core.SettingCache

/**
 * The keyboard switch key as on AOSP. Under the keyboard, in the gesture bar's strip, the IME
 * process draws its own navigation bar (`android.inputmethodservice.navigationbar.NavigationBarView`)
 * with a switch button (the globe). AOSP's tap walks every language of every keyboard
 * (`InputMethodService.onImeSwitchButtonClickFromClient` -> `InputMethodManagerService
 * .onImeSwitchButtonClickLocked`: the next subtype in the whole list, else the picker). vivo's
 * framework gives the tap and the long press to its own quick-switch list instead
 * (`showVivoQuickSwitchImeView`). With [SETTING] on, a tap switches to the next language of the
 * keyboard in use (its next subtype), and the long press keeps vivo's list for another keyboard.
 *
 * The button lives in the keyboard's own process, so the keyboards are in the scope while the
 * setting or [SETTING_SWAP] is on ([keyboards], [ScopeTargets]). A keyboard gets three hooks, all on
 * framework classes of its bar: the switch key, the tint of the bar's buttons ([installBarTint]) and
 * their order ([installSwap]).
 */
object ImeSwitchKey {
    const val SETTING = "zeroxware_ime_switch_next"
    /** 1: the globe and the hide button of the bar trade places ([installSwap]). */
    const val SETTING_SWAP = "zeroxware_ime_bar_swap"
    private const val FEATURE = "ImeSwitchKey"
    private const val INFLATER = "android.inputmethodservice.navigationbar.NavigationBarInflaterView"
    private const val NAV_BAR = "android.inputmethodservice.navigationbar.NavigationBarView"
    /** vivo's list for a tap (the third argument says long press). */
    private const val QUICK_SWITCH = "showVivoQuickSwitchImeView"

    /** Input methods that are no keyboards and never draw the bar: Google's autofill and voice input. */
    private val NOT_KEYBOARDS = setOf("com.google.android.gms", "com.google.android.tts", "android")

    private val installed = AtomicBoolean(false)

    /** Packages of the enabled keyboards, for the scope (in the app). */
    fun keyboards(context: Context): List<String> = runCatching {
        context.getSystemService(InputMethodManager::class.java).enabledInputMethodList
            .map { it.packageName }.distinct().filter { it !in NOT_KEYBOARDS }
    }.getOrDefault(emptyList())

    /**
     * Packages of every installed keyboard, enabled or not: one newly in the scope is restarted
     * ([ScopeTargets.restartAfterGrant]), and one not yet turned on stays in it ([ScopeTargets.unused]).
     */
    fun installed(context: Context): Set<String> = runCatching {
        context.getSystemService(InputMethodManager::class.java).inputMethodList.map { it.packageName }.toSet() - NOT_KEYBOARDS
    }.getOrDefault(emptySet())

    /** In a keyboard's process. The bar is a framework class, the same in every keyboard. */
    fun install() {
        if (!installed.compareAndSet(false, true)) return
        val bar = runCatching { HookDiagnostics.findClass(NAV_BAR, false, View::class.java.classLoader) }.getOrElse {
            HookDiagnostics.event(FEATURE, "NOT_FOUND", "IME navigation bar", it)
            return
        }
        val hooked = HookBridge.hookAllMethods(bar, QUICK_SWITCH, object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                if (param.args.getOrNull(2) != false || !SettingCache.on(SETTING)) return
                val view = param.thisObject as? View ?: return
                val service = inputMethod(view) ?: return HookDiagnostics.event(FEATURE, "NOT_APPLIED", "no input method behind the bar")
                // Only this keyboard's languages: other keyboards are for the long press. A keyboard
                // with one language gets vivo's list, as AOSP shows its picker.
                if (!service.switchToNextInputMethod(true)) return
                param.result = null
                buzz(view)
                HookDiagnostics.applied(FEATURE, "switch key: next language of the keyboard")
            }
        })
        if (hooked.isEmpty()) HookDiagnostics.event(FEATURE, "UNSUPPORTED_SIGNATURE", "$NAV_BAR#$QUICK_SWITCH")
        runCatching { installBarTint() }.onFailure { HookDiagnostics.event(FEATURE, "INSTALL_ERROR", "bar tint", it) }
        runCatching { installSwap() }.onFailure { HookDiagnostics.event(FEATURE, "INSTALL_ERROR", "button swap", it) }
    }

    /**
     * The bar's two buttons trade places ([SETTING_SWAP]). `NavigationBarInflaterView
     * .getDefaultLayout` gives the bar's three groups: on vivo's quick switch path
     * `ime_switcher[70AC];home_handle;back[70AC]` (globe left, hide right), on AOSP's the other way
     * round. The first and last groups swap. A bar already built is laid out again at once the way
     * its own `onFinishInflate` does it (`clearViews`, `inflateLayout`): `ButtonDispatcher.addView`
     * gives the new buttons their icon, tint, visibility and listeners back. Not the globe's link to
     * its `NavigationBarView`, which only `setService` makes (once, when vivo installs the bar) and
     * which hold, slide and release in vivo's list needs: it is made again here.
     */
    private fun installSwap() {
        val inflater = HookDiagnostics.findClass(INFLATER, false, View::class.java.classLoader)
        val clearViews = inflater.getDeclaredMethod("clearViews").apply { isAccessible = true }
        val inflateLayout = inflater.getDeclaredMethod("inflateLayout", String::class.java).apply { isAccessible = true }
        val navBar = HookDiagnostics.findClass(NAV_BAR, false, View::class.java.classLoader)
        val navService = navBar.getDeclaredField("mService").apply { isAccessible = true }
        val setService = navBar.getDeclaredMethod("setService", InputMethodService::class.java).apply { isAccessible = true }
        fun relink(bar: View) {
            var parent = bar.parent
            while (parent != null && !navBar.isInstance(parent)) parent = parent.parent
            val service = parent?.let(navService::get) ?: return HookDiagnostics.event(FEATURE, "NOT_APPLIED", "globe not linked to its bar after relayout")
            setService.invoke(parent, service)
        }
        val hooked = HookBridge.hookAllMethods(inflater, "getDefaultLayout", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val layout = param.result as? String ?: return
                val view = param.thisObject as? View ?: return
                inflaters[view] = true
                watchSwap(view) {
                    // A null layout makes inflateLayout ask getDefaultLayout, this hook, again.
                    for (bar in inflaters.keys.toList()) runCatching { clearViews.invoke(bar); inflateLayout.invoke(bar, *arrayOf<Any?>(null)); relink(bar) }
                        .onFailure { HookDiagnostics.event(FEATURE, "CALLBACK_ERROR", "button swap relayout", it) }
                }
                if (swapOn != true) return
                val groups = layout.split(';')
                if (groups.size != 3) return HookDiagnostics.event(FEATURE, "NOT_APPLIED", "bar layout $layout")
                param.result = "${groups[2]};${groups[1]};${groups[0]}"
                HookDiagnostics.applied(FEATURE, "bar buttons swapped")
            }
        })
        if (hooked.isEmpty()) HookDiagnostics.event(FEATURE, "UNSUPPORTED_SIGNATURE", "$INFLATER#getDefaultLayout")
    }

    /** The keyboard bars' layout views of this process (main thread only). */
    private val inflaters = WeakHashMap<View, Boolean>()

    /** [SETTING_SWAP], read by the observer itself: [SettingCache]'s own may not have run yet. */
    @Volatile private var swapOn: Boolean? = null

    /** Reads [SETTING_SWAP] once and lays the bars out again on each change (main thread). */
    private fun watchSwap(view: View, relayout: () -> Unit) {
        if (swapOn != null) return
        val resolver = view.context.contentResolver
        fun read() = runCatching { Settings.Global.getInt(resolver, SETTING_SWAP, 0) == 1 }.getOrDefault(false)
        swapOn = read()
        runCatching {
            resolver.registerContentObserver(Settings.Global.getUriFor(SETTING_SWAP), false, object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    val now = read()
                    if (now == swapOn) return
                    swapOn = now
                    relayout()
                }
            })
        }.onFailure { HookDiagnostics.event(FEATURE, "NOT_APPLIED", "observe $SETTING_SWAP", it) }
    }

    /**
     * The bar's buttons (globe, hide) are dark or light by vivo's `NavigationBarController
     * .calculateTargetDarkIntensity`. On vivo's quick switch path (`InputMethodService
     * .supportQuickSwitchIme`) that is the luminance of the bar colour of the keyboard's window
     * (`mLastNavColor`, light from 194) when it has one, else a flag the system sends with the button
     * flags (16, `mIconUseBlackColor`) for the app below. Neither need be what lies under the buttons
     * when the keyboard draws its own background there: a keyboard drawn edge to edge may keep a
     * bar colour in its window that is never shown. Build 509 read the background only with a clear
     * bar colour, and the user still saw a dark globe. With [SETTING] on, the buttons follow the
     * keyboard's background under the bar ([BarSample]) whatever the window's colour; where that is
     * translucent, or not read yet, vivo's choice stays. The background is read when vivo works the
     * tint out and each time the keyboard is shown (`onWindowShown`). The AOSP path follows the keyboard's own
     * light bar flag and is left alone.
     */
    private fun installBarTint() {
        val controller = HookDiagnostics.findClass(CONTROLLER, false, View::class.java.classLoader)
        fun field(name: String) = controller.getDeclaredField(name).apply { isAccessible = true }
        val frameField = field("mNavigationBarFrame")
        val serviceField = field("mService")
        val destroyed = field("mDestroyed")
        val lastColor = field("mLastNavColor")
        val quickSwitch = InputMethodService::class.java.getDeclaredMethod("supportQuickSwitchIme").apply { isAccessible = true }
        val setTint = controller.getDeclaredMethod("setIconTintInternal", Float::class.javaPrimitiveType).apply { isAccessible = true }
        fun byFlag(self: Any) = quickSwitch.invoke(serviceField.get(self)) == true
        fun follow(self: Any, frame: View, service: InputMethodService, delay: Long = 0L) =
            samples.getOrPut(frame) { BarSample(frame) }.refresh(service, delay) { light ->
                // Read when copied: the setting or the bar may be gone meanwhile.
                if (destroyed.getBoolean(self) || frameField.get(self) !== frame || !SettingCache.on(SETTING) || !byFlag(self)) return@refresh
                // Too translucent now: vivo's own tint comes back in place of the last reading's.
                val tint = if (light == null) samples[frame]?.vivo ?: return@refresh else if (light) 1f else 0f
                runCatching { setTint.invoke(self, tint) }
                    .onSuccess { HookDiagnostics.applied(FEATURE, if (light == null) "bar buttons by vivo again" else "bar buttons by the keyboard's background, as read") }
                    .onFailure { HookDiagnostics.event(FEATURE, "CALLBACK_ERROR", "bar tint", it) }
            }
        val hooked = HookBridge.hookAllMethods(controller, "calculateTargetDarkIntensity", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val self = param.thisObject
                val own = param.result as? Float ?: return
                if (!SettingCache.on(SETTING) || !byFlag(self)) return
                val frame = frameField.get(self) as? View ?: return
                val service = serviceField.get(self) as? InputMethodService ?: return
                val sample = samples.getOrPut(frame) { BarSample(frame) }
                sample.vivo = own
                // A new bar colour (vivo has just stored it) is a keyboard drawn anew, a theme switch
                // say: the last reading is of the old one, and the screen still shows it. vivo's tint
                // stays until the background is read again a little later.
                val recolored = sample.recolor(lastColor.getInt(self))
                sample.light?.let {
                    param.result = if (it) 1f else 0f
                    HookDiagnostics.applied(FEATURE, "bar buttons by the keyboard's background")
                }
                follow(self, frame, service, if (recolored) FRESH_MS else 0L)
            }
        })
        if (hooked.isEmpty()) HookDiagnostics.event(FEATURE, "UNSUPPORTED_SIGNATURE", "$CONTROLLER#calculateTargetDarkIntensity")
        // vivo works the tint out when it installs the bar, before the keyboard is ever on screen, at
        // each input start, and when the bar colour or the app's bars change: build 510 read the
        // background at the first, found nothing drawn and did not read again for a while. Read it
        // each time the keyboard is shown too.
        val shown = HookBridge.hookAllMethods(controller, "onWindowShown", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val self = param.thisObject
                if (!SettingCache.on(SETTING) || destroyed.getBoolean(self) || !byFlag(self)) return
                val frame = frameField.get(self) as? View ?: return
                val service = serviceField.get(self) as? InputMethodService ?: return
                follow(self, frame, service)
            }
        })
        if (shown.isEmpty()) HookDiagnostics.event(FEATURE, "UNSUPPORTED_SIGNATURE", "$CONTROLLER#onWindowShown")
    }

    /** The keyboard bars of this process (main thread only). */
    private val samples = WeakHashMap<View, BarSample>()

    /**
     * Whether the keyboard is light under the middle of the bar (no buttons there), copied from the
     * window's surface with [PixelCopy]: what is on screen, without drawing the keyboard's views
     * again. Read at most once in [REREAD_MS]; while nothing is drawn there yet, again every
     * [RETRY_MS], [TRIES] times. [light] is null until read, and when the keyboard is so translucent
     * there that what is under the window (unknown) would decide: then vivo's choice stays.
     * It reaches its bar only weakly: it is the bar's own entry in [samples].
     */
    private class BarSample(frame: View) {
        private val frame = java.lang.ref.WeakReference(frame)
        var light: Boolean? = null
            private set
        /** vivo's own tint for this bar, from its last `calculateTargetDarkIntensity`. */
        var vivo: Float? = null
        /** The window's bar colour the reading belongs to. */
        private var color: Int? = null
        private var readAt = 0L
        private var busy = false
        private var tries = 0
        /** Counts new bar colours: a copy started before one is of the old keyboard. */
        private var generation = 0

        /** The bar colour vivo has just stored; true when it is a new one and the reading is dropped. */
        fun recolor(value: Int): Boolean {
            if (color == value) return false
            val first = color == null
            color = value
            if (first) return false
            light = null
            readAt = 0L
            generation++
            return true
        }

        /** [changed] gets a new reading that differs from [light], null when it is now too translucent. */
        fun refresh(service: InputMethodService, delay: Long, changed: (Boolean?) -> Unit) {
            if (busy || readAt != 0L && SystemClock.uptimeMillis() - readAt < REREAD_MS) return
            busy = true
            tries = 0
            if (delay > 0L) handler.postDelayed({ read(service, changed) }, delay) else read(service, changed)
        }

        private fun read(service: InputMethodService, changed: (Boolean?) -> Unit) {
            val window = service.window?.window
            // The bar is gone with its keyboard window: nothing left to read for.
            val frame = frame.get() ?: return done()
            if (window == null || !frame.isAttachedToWindow || frame.width == 0 || frame.height == 0) return retry(service, changed)
            val started = generation
            val at = IntArray(2).also(frame::getLocationInWindow)
            val x = at[0] + frame.width / 2
            val y = at[1] + frame.height / 2
            val rect = Rect(x - SAMPLE / 2, y - SAMPLE / 2, x + SAMPLE / 2, y + SAMPLE / 2)
            val probe = Bitmap.createBitmap(SAMPLE, SAMPLE, Bitmap.Config.ARGB_8888)
            runCatching {
                PixelCopy.request(window, rect, probe, { result ->
                    val seen = if (result == PixelCopy.SUCCESS) classify(probe) else NOT_DRAWN
                    probe.recycle()
                    // The bar colour changed while copying: what was copied is the old keyboard.
                    if (started != generation) {
                        handler.postDelayed({ read(service, changed) }, FRESH_MS)
                        return@request
                    }
                    if (seen == NOT_DRAWN) return@request retry(service, changed)
                    done()
                    val value = if (seen == TRANSLUCENT) null else seen == LIGHT
                    val old = light
                    light = value
                    if (value != old) changed(value)
                }, handler)
            }.onFailure {
                // No surface yet.
                probe.recycle()
                retry(service, changed)
            }
        }

        private fun retry(service: InputMethodService, changed: (Boolean?) -> Unit) {
            if (++tries > TRIES) {
                HookDiagnostics.event(FEATURE, "NOT_APPLIED", "keyboard not drawn under the bar yet")
                return done()
            }
            handler.postDelayed({ read(service, changed) }, RETRY_MS)
        }

        private fun done() {
            busy = false
            readAt = SystemClock.uptimeMillis()
        }

        private val handler get() = frame.get()?.handler ?: Handler(Looper.getMainLooper())

        /**
         * The keyboard may draw its background under the bar a little translucent (GboardWu's dark
         * theme does), so the probe is judged as it would look over black and over white: light or
         * dark only when both agree, whatever lies under the window.
         */
        private fun classify(probe: Bitmap): Int {
            var overBlack = 0f
            var overWhite = 0f
            var opacity = 0f
            var drawn = 0
            for (py in 0 until SAMPLE) for (px in 0 until SAMPLE) {
                val c = probe.getPixel(px, py)
                val alpha = Color.alpha(c) / 255f
                if (alpha > 0f) drawn++
                val luma = alpha * (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c))
                overBlack += luma
                overWhite += luma + (1f - alpha) * 255f
                opacity += alpha
            }
            val n = SAMPLE * SAMPLE
            val seen = when {
                drawn == 0 -> NOT_DRAWN
                overBlack / n >= LIGHT_GRAY -> LIGHT
                overWhite / n < LIGHT_GRAY -> DARK
                else -> TRANSLUCENT
            }
            if (seen == TRANSLUCENT) HookDiagnostics.event(FEATURE, "NOT_APPLIED",
                "keyboard too translucent under the bar (opacity ${(opacity * 100 / n).toInt()}%): vivo's tint stays")
            return seen
        }
    }

    private const val CONTROLLER = "android.inputmethodservice.NavigationBarController"
    private const val SAMPLE = 6
    /** vivo's own line between a light and a dark bar colour. */
    private const val LIGHT_GRAY = 194f
    private const val REREAD_MS = 1000L
    private const val RETRY_MS = 100L
    /** After a new bar colour: time for the keyboard drawn anew to reach the screen. */
    private const val FRESH_MS = 250L
    private const val TRIES = 20
    private const val NOT_DRAWN = 0
    private const val TRANSLUCENT = 1
    private const val DARK = 2
    private const val LIGHT = 3

    /**
     * A tick for the language change. vivo's bar buttons skip their own haptic in quick-switch mode,
     * so the switch alone was silent. The system's touch feedback
     * setting still applies; only the button's own (off) flag is ignored.
     */
    private fun buzz(view: View) {
        if (view.performHapticFeedback(HapticFeedbackConstants.CONFIRM, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING)) return
        HookDiagnostics.event(FEATURE, "NOT_APPLIED", "switch key haptic refused")
    }

    /** The bar is built on the input method service's context (NavigationBarController passes it). */
    private fun inputMethod(view: View): InputMethodService? {
        var context: Context? = view.context
        repeat(8) {
            when (context) {
                is InputMethodService -> return context as InputMethodService
                is ContextWrapper -> context = (context as ContextWrapper).baseContext
                else -> return null
            }
        }
        return null
    }
}
