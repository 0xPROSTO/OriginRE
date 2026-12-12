package zrx.zeroxware.system

import android.app.Application
import android.app.Instrumentation
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics

/**
 * Pop Out buttons: the screen edge dents in next to a physical key while it is held, and holding
 * power can open the assistant instead of vivo's power menu.
 *
 * Key presses come from one of three places, best first: system_server (when the module runs
 * there), the root key daemon ([PopOutKeyDaemon]), or, inside SystemUI, volume changes, which only
 * tell that a press happened. The first two arrive as an [ACTION_KEY] broadcast. SystemUI draws
 * the dents ([EdgeKeysController], [DentOverlay]) only while the screen is on.
 */
object EdgeKeys {
    private const val KEYS = "zeroxware_pop_out_"
    const val SETTING_ENABLED = KEYS + "buttons"
    /** 1 while [KeyCalibrationActivity] is open: every dent stays out. */
    const val SETTING_EDIT = KEYS + "edit"
    /** Older builds: every dent on the left edge. A key's own [Spot.leftSide] wins over it. */
    private const val LEGACY_LEFT_SIDE = KEYS + "left_side"
    /** How far a dent pushes in, in dp; [DEFAULT_DEPTH] until the user moves the slider. */
    const val SETTING_DEPTH = KEYS + "depth"
    const val DEFAULT_DEPTH = 9f
    val DEPTHS = 2..30
    /** Holding power opens the default assistant (Gemini) instead of vivo's power menu. */
    const val SETTING_POWER_ASSISTANT = "zeroxware_power_assistant"

    /**
     * One side key: where its dent sits, in display pixels from the top in portrait, which edge
     * it is on, and how long the dent is. Defaults are the X300 frame (1216x2640).
     */
    class Spot internal constructor(
        val index: Int, name: String, legacy: String, val defaultPx: Int, val halfDp: Float, val ru: String, val en: String,
    ) {
        val position = KEYS + name + "_px"
        /** "1" on the left edge, "0" on the right; unset follows [LEGACY_LEFT_SIDE]. */
        val leftSide = KEYS + name + "_left"
        /** Older builds kept the position as a percent of the display height. */
        internal val legacyPercent = KEYS + legacy
    }

    val SPOTS = listOf(
        Spot(0, "volume_up", "volume_up_y", 523, 20f, "Громкость вверх", "Volume up"),
        Spot(1, "volume_down", "volume_down_y", 734, 20f, "Громкость вниз", "Volume down"),
        Spot(2, "power", "power_y", 1027, 24f, "Питание", "Power"),
    )

    /** Upper end of the position sliders: the long side of the X300 Pro. */
    const val MAX_POSITION_PX = 2800

    /** Where [spot]'s dent sits, in pixels along a display whose long side is [longSide] pixels. */
    internal fun positionPx(resolver: ContentResolver, spot: Spot, longSide: Float): Float {
        fun number(key: String) = runCatching { Settings.Global.getString(resolver, key)?.trim()?.toFloatOrNull() }.getOrNull()
        val px = number(spot.position) ?: number(spot.legacyPercent)?.let { it / 100f * longSide } ?: spot.defaultPx.toFloat()
        return px.coerceIn(0f, longSide)
    }

    internal fun onLeft(resolver: ContentResolver, spot: Spot): Boolean = runCatching {
        Settings.Global.getString(resolver, spot.leftSide)?.let { it == "1" }
            ?: (Settings.Global.getInt(resolver, LEGACY_LEFT_SIDE, 0) == 1)
    }.getOrDefault(false)

    /** Every setting that moves a dent, for observers. */
    internal val PLACEMENT_SETTINGS: List<String> = SPOTS.flatMap { listOf(it.position, it.leftSide, it.legacyPercent) } + LEGACY_LEFT_SIDE

    /** The display's long side in pixels, whatever the rotation. */
    internal fun longSide(context: Context): Float =
        context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds.let { maxOf(it.width(), it.height()) }.toFloat()

    /**
     * Writes positions saved as percents by older builds as pixels, and the old all-left switch
     * as each key's side, so the app's sliders show what the dents use. Needs WRITE_SECURE_SETTINGS.
     */
    internal fun migrate(context: Context) {
        val resolver = context.contentResolver
        val long = longSide(context)
        for (spot in SPOTS) {
            if (Settings.Global.getString(resolver, spot.position) == null && Settings.Global.getString(resolver, spot.legacyPercent) != null)
                Settings.Global.putString(resolver, spot.position, positionPx(resolver, spot, long).roundToInt().toString())
            if (Settings.Global.getString(resolver, spot.leftSide) == null && Settings.Global.getString(resolver, LEGACY_LEFT_SIDE) != null)
                Settings.Global.putString(resolver, spot.leftSide, if (onLeft(resolver, spot)) "1" else "0")
        }
    }

    /** Broadcast to SystemUI with [EXTRA_KEY] (one of the KEY_ values) and [EXTRA_DOWN]. */
    const val ACTION_KEY = "zrx.zeroxware.POP_OUT_KEY"
    internal const val EXTRA_KEY = "key"
    internal const val EXTRA_DOWN = "down"
    /** Only senders holding this (system_server, shell) may deliver key edges. */
    internal const val SENDER_PERMISSION = "android.permission.INJECT_EVENTS"

    internal const val KEY_VOLUME_UP = 0
    internal const val KEY_VOLUME_DOWN = 1
    internal const val KEY_POWER = 2
    internal const val KEY_COUNT = 3
    /** Android key codes in KEY_ order: the index is the key number SystemUI gets. */
    private val OUR_KEYS = intArrayOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_POWER)

    private const val FEATURE = "EdgeKeys"
    private const val SYSTEMUI = "com.android.systemui"

    private val inSystemServer = AtomicBoolean(false)
    private val inSystemUi = AtomicBoolean(false)

    // ------------------------------------------------------------------ system_server

    /**
     * Watches interceptKeyBeforeQueueing at every layer a key passes (the input manager, the WM
     * callback, the policy). Each edge of each key is forwarded once; auto-repeat is ignored.
     */
    fun installSystemServer(loader: ClassLoader) {
        if (!inSystemServer.compareAndSet(false, true)) return
        val relay = KeyRelay()
        val hook = object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val event = param.args.getOrNull(0) as? KeyEvent ?: return
                val key = OUR_KEYS.indexOf(event.keyCode).takeIf { it >= 0 } ?: return
                val pressed = event.action == KeyEvent.ACTION_DOWN
                if (pressed && event.repeatCount > 0 || !pressed && event.action != KeyEvent.ACTION_UP) return
                relay.edge(key, pressed)
            }
        }
        val layers = listOf(
            "com.android.server.input.InputManagerService",
            "com.android.server.wm.InputManagerCallback",
            "com.android.server.policy.PhoneWindowManager",
        )
        val hooked = layers.filter { name ->
            val type = runCatching { HookDiagnostics.findClass(name, false, loader) }.getOrNull() ?: return@filter false
            runCatching { HookBridge.hookAllMethods(type, "interceptKeyBeforeQueueing", hook) }.getOrNull().orEmpty().isNotEmpty()
        }
        HookDiagnostics.event(FEATURE, "INSTALLED", "system_server key layers: ${hooked.ifEmpty { listOf("none") }}")
    }

    /** Sends key edges to SystemUI from its own thread, dropping repeats of the same state. */
    private class KeyRelay {
        private val handler = Handler(HandlerThread("ZeroXWareEdgeKeys").apply { start() }.looper)
        private val state = BooleanArray(KEY_COUNT)
        private var enabled = false
        private var assistant = false
        private var enabledReadAt = 0L
        private var logged = 0

        fun edge(key: Int, down: Boolean) = handler.post {
            if (state[key] == down) return@post
            state[key] = down
            val context = systemContext() ?: return@post
            val now = SystemClock.uptimeMillis()
            if (now - enabledReadAt > 1500L) {
                val resolver = context.contentResolver
                enabled = runCatching { Settings.Global.getInt(resolver, SETTING_ENABLED, 0) == 1 }.getOrDefault(false)
                assistant = runCatching { Settings.Global.getInt(resolver, SETTING_POWER_ASSISTANT, 0) == 1 }.getOrDefault(false)
                enabledReadAt = now
            }
            // Releases always go out, so a dent never stays in after the feature is turned off.
            // The power assistant needs real power presses even with the dents off, and volume up's
            // too: power with volume up is the power menu chord, not a hold.
            if (down && !enabled && !(assistant && (key == KEY_POWER || key == KEY_VOLUME_UP))) return@post
            if (down && logged < 20) { logged++; HookBridge.log("ZeroXWare edge key $key down") }
            val edge = Intent(ACTION_KEY).apply {
                `package` = SYSTEMUI
                flags = Intent.FLAG_RECEIVER_REGISTERED_ONLY or Intent.FLAG_RECEIVER_FOREGROUND
                putExtra(EXTRA_DOWN, down)
                putExtra(EXTRA_KEY, key)
            }
            runCatching { context.sendBroadcastAsUser(edge, everyone) }
                .onFailure { HookDiagnostics.event(FEATURE, "CALLBACK_ERROR", "key broadcast", it) }
        }

        /** UserHandle.ALL is hidden from the SDK. */
        private val everyone by lazy { UserHandle::class.java.getField("ALL").get(null) as UserHandle }

        private fun systemContext(): Context? = runCatching {
            val type = HookDiagnostics.findClass("android.app.ActivityThread")
            type.getMethod("getSystemContext").invoke(type.getMethod("currentActivityThread").invoke(null)) as Context
        }.getOrNull()
    }

    // ------------------------------------------------------------------ SystemUI

    @Volatile internal var controller: EdgeKeysController? = null
    @Volatile internal var assistManager: java.lang.ref.WeakReference<Any>? = null

    fun installSystemUi(loader: ClassLoader) {
        if (!inSystemUi.compareAndSet(false, true)) return
        HookBridge.hookAllMethods(Instrumentation::class.java, "callApplicationOnCreate", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val app = param.args.firstOrNull() as? Application ?: return
                if (app.packageName != SYSTEMUI || Application.getProcessName() != SYSTEMUI) return
                runCatching { controller = EdgeKeysController(app).also { it.start() } }
                    .onFailure { HookDiagnostics.event(FEATURE, "CALLBACK_ERROR", "SystemUI start", it) }
                runCatching { PredictiveBack.syncInSystemUi(app) }
                    .onFailure { HookDiagnostics.event("PredictiveBack", "CALLBACK_ERROR", "SystemUI start", it) }
            }
        })
        hookVolumeChanges(loader)
        hookPowerWakefulness(loader)
        hookAssistant(loader)
    }

    /** AudioManager flags of a key-driven change: FLAG_SHOW_UI, FLAG_FROM_KEY. */
    private const val VOLUME_KEY_FLAGS = 1 or (1 shl 12)

    /**
     * Fallback without system_server or the daemon: a volume key reaches SystemUI's volume
     * controller as a change with key flags; slider drags and apps carry neither flag.
     */
    private fun hookVolumeChanges(loader: ClassLoader) = runCatching {
        val callbacks = HookDiagnostics.findClass("com.android.systemui.volume.VolumeDialogControllerImpl\$VC", false, loader)
        HookBridge.hookAllMethods(callbacks, "volumeChanged", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val stream = param.args.getOrNull(0) as? Int ?: return
                val flags = param.args.getOrNull(1) as? Int ?: return
                if (flags and VOLUME_KEY_FLAGS == 0) return
                controller?.onVolumeKey(stream) ?: HookDiagnostics.event(FEATURE, "NOT_APPLIED", "volume key before SystemUI start")
            }
        })
    }.onFailure { HookDiagnostics.event(FEATURE, "NOT_FOUND", "volume controller", it) }

    /** PowerManager's sleep reason of the power key. */
    private const val POWER_SLEEP_REASON = 4

    /**
     * OriginOS 7 tells SystemUI about wake and sleep through the IKeyguardService binder, with
     * the reason. Every wake and sleep keeps the dents in step with the screen; a power sleep may
     * also undo the release after the power-hold assistant. A wake or sleep press is not guessed
     * into a dent: the screen is dark during the one and goes dark after the other.
     */
    private fun hookPowerWakefulness(loader: ClassLoader) = runCatching {
        val binder = HookDiagnostics.findClass("com.android.systemui.keyguard.KeyguardService\$2", false, loader)
        val hook = object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val reason = param.args.getOrNull(0) as? Int ?: return
                val target = controller ?: return
                if (param.method.name == "onStartedWakingUp") {
                    target.onWake()
                    return
                }
                target.onSleep()
                if (reason == POWER_SLEEP_REASON) target.onPowerSleep()
            }
        }
        HookBridge.hookAllMethods(binder, "onStartedWakingUp", hook)
        HookBridge.hookAllMethods(binder, "onStartedGoingToSleep", hook)
    }.onFailure { HookDiagnostics.event(FEATURE, "NOT_FOUND", "keyguard service binder", it) }

    /**
     * Keeps SystemUI's AssistManager for the power-hold assistant, and swallows vivo's power menu
     * while that hold is armed: vivo ignores power_button_long_press and always asks SystemUI for
     * its menu after ~400 ms.
     */
    private fun hookAssistant(loader: ClassLoader) {
        runCatching {
            val manager = HookDiagnostics.findClass("com.android.systemui.assist.AssistManager", false, loader)
            HookBridge.hookAllConstructors(manager, object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) { assistManager = java.lang.ref.WeakReference(param.thisObject) }
            })
        }.onFailure { HookDiagnostics.event(FEATURE, "NOT_FOUND", "assist manager", it) }
        runCatching {
            val menu = HookDiagnostics.findClass("com.android.systemui.globalactions.GlobalActionsComponent", false, loader)
            val swallow = object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    if (controller?.powerHeldForAssistant() != true) return
                    param.result = null
                    HookDiagnostics.applied(FEATURE, "power menu replaced by assistant")
                }
            }
            for (name in listOf("handleShowGlobalActionsMenu", "handleShowOrHideGlobalActionsMenu")) HookBridge.hookAllMethods(menu, name, swallow)
        }.onFailure { HookDiagnostics.event(FEATURE, "NOT_FOUND", "global actions", it) }
    }
}
