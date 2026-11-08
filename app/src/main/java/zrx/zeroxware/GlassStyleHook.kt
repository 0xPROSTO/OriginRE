package zrx.zeroxware

import android.content.Context
import android.database.ContentObserver
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Look of vivo's glass material wherever it is drawn in a hooked process: the white edge strokes
 * and the time-of-day glow can be switched off, and the material's colour masks can be tinted or
 * made lighter / darker.
 *
 * Every path vivo uses (the launcher's MaterialEffectManager, the bundled materialsdk, RemoteViews
 * bundles for widgets) ends in these android.view.View setters, which forward to the framework's
 * VivoView. Each view's last original call of every setter is kept, and a settings change replays
 * them through the hook, so the new look applies live without restarting the process.
 */
internal object GlassStyleHook {
    private const val TAG = "GlassStyleHook"

    val PACKAGES = setOf("com.bbk.launcher2", "com.android.systemui", "com.vivo.systemuiplugin")

    /** 1 (default) keeps vivo's edge strokes and timeline glow, 0 removes them. */
    const val SETTING_HIGHLIGHTS = "zeroxware_glass_highlights"
    /** RGB tint mixed into the glass masks; 0 = none. */
    const val SETTING_TINT = "zeroxware_glass_tint"
    /** 0..100, how far the masks move towards the tint. */
    const val SETTING_TINT_STRENGTH = "zeroxware_glass_tint_strength"
    /** -100 (dark) .. 100 (light), 0 = vivo's own tone. */
    const val SETTING_TONE = "zeroxware_glass_tone"

    class Style(val highlights: Boolean, val tint: Int, val strength: Float, val tone: Float) {
        val recolors get() = tint != 0 && strength > 0f || tone != 0f

        /** [color] (RGB, alpha byte kept) moved towards the tint, then towards white / black. */
        fun color(color: Int): Int {
            var r = Color.red(color).toFloat()
            var g = Color.green(color).toFloat()
            var b = Color.blue(color).toFloat()
            if (tint != 0 && strength > 0f) {
                r += (Color.red(tint) - r) * strength
                g += (Color.green(tint) - g) * strength
                b += (Color.blue(tint) - b) * strength
            }
            val target = if (tone > 0f) 255f else 0f
            val amount = abs(tone)
            r += (target - r) * amount
            g += (target - g) * amount
            b += (target - b) * amount
            return (color and 0xFF000000.toInt()) or (r.toInt().coerceIn(0, 255) shl 16) or
                (g.toInt().coerceIn(0, 255) shl 8) or b.toInt().coerceIn(0, 255)
        }

        /**
         * vivo's plain masks are faint (8–10%), so a tint or tone alone would barely show: they
         * gain opacity with the strength of the change. Blend-mode masks keep theirs.
         */
        fun opacity(opacity: Float, fusion: Int): Float {
            if (fusion != 0) return opacity
            val gain = 0.35f * (if (tint != 0) strength else 0f) + 0.5f * abs(tone)
            return (opacity + (1f - opacity) * gain).coerceAtMost(0.85f)
        }
    }

    private var installed = false
    @Volatile private var cached: Style? = null
    private var cachedAt = 0L
    private var observing = false
    private val calls = Collections.synchronizedMap(WeakHashMap<View, LinkedHashMap<Method, Array<Any?>>>())

    fun style(context: Context): Style {
        val now = SystemClock.uptimeMillis()
        cached?.takeIf { now - cachedAt < STYLE_TTL_MS }?.let { return it }
        val resolver = context.contentResolver
        return Style(
            Settings.Global.getInt(resolver, SETTING_HIGHLIGHTS, 1) != 0,
            Settings.Global.getInt(resolver, SETTING_TINT, 0),
            Settings.Global.getInt(resolver, SETTING_TINT_STRENGTH, 40).coerceIn(0, 100) / 100f,
            Settings.Global.getInt(resolver, SETTING_TONE, 0).coerceIn(-100, 100) / 100f
        ).also {
            cached = it
            cachedAt = now
        }
    }

    fun install() {
        if (installed) return
        installed = true
        val methods = View::class.java.declaredMethods.filter { it.name in HOOKED }
        if (methods.isEmpty()) {
            HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "no vivo glass setters on View")
            return
        }
        methods.forEach { method ->
            HookBridge.hookMethod(method, object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    val args = param.args
                    remember(view, method, args)
                    val style = style(view.context)
                    when (method.name) {
                        "setGlassEffectInnerStrokeLight" -> if (!style.highlights) {
                            // (color, alpha, rotation, lengthL, lengthR, strokeWidth[, saturation]) or a Bundle.
                            if (args[0] is Bundle) args[0] = muted(args[0] as Bundle) else args[1] = 0f
                        }
                        "setGlassEffectHighInnerStrokeLight" -> if (!style.highlights) {
                            // (alpha, rotation, length, strokeWidth) or a Bundle.
                            if (args[0] is Bundle) args[0] = muted(args[0] as Bundle) else args[0] = 0f
                        }
                        "setGlassEffectTimelineEnable", "setGlassEffectTimelineEnableDelayed" -> if (!style.highlights) {
                            if (args[0] is Boolean) args[0] = false
                            else if (args[0] is Bundle) args[0] = Bundle(args[0] as Bundle).apply { putBoolean("enable", false) }
                        }
                        "setMaterialCustomized" -> if (style.recolors && args.size >= 10 && args[2] is Int) recolor(args, style)
                        "setMaterial" -> if (args.size == 1 && args[0] is Bundle && !style.highlights) {
                            // RemoteViews (widgets) carry the stroke light as a nested bundle.
                            val bundle = Bundle(args[0] as Bundle)
                            bundle.getBundle("setGlassEffectInnerStrokeLight")?.let { bundle.putBundle("setGlassEffectInnerStrokeLight", muted(it)) }
                            args[0] = bundle
                        }
                    }
                }
            })
        }
        HookDiagnostics.event(TAG, "REGISTERED", "${methods.size} View glass setters")
    }

    /** Keeps the call (in call order, Bundles copied) before the hook rewrites its arguments. */
    private fun remember(view: View, method: Method, args: Array<Any?>) {
        val copy = copied(args)
        synchronized(calls) {
            val log = calls.getOrPut(view) { LinkedHashMap() }
            log.remove(method)
            log[method] = copy
        }
        if (!observing) observe(view.context)
    }

    private fun observe(context: Context) {
        observing = true
        val resolver = (context.applicationContext ?: context).contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = restyle()
        }
        listOf(SETTING_HIGHLIGHTS, SETTING_TINT, SETTING_TINT_STRENGTH, SETTING_TONE).forEach {
            resolver.registerContentObserver(Settings.Global.getUriFor(it), false, observer)
        }
    }

    /** Replays every live view's glass setters on its own thread; the hook applies the new style. */
    private fun restyle() {
        cached = null
        val replay = synchronized(calls) { calls.map { (view, log) -> view to log.entries.map { it.key to it.value } } }
        replay.forEach { (view, log) ->
            view.post {
                log.forEach { (method, args) ->
                    runCatching { method.invoke(view, *copied(args)) }
                        .onFailure { HookDiagnostics.event(TAG, "RESTYLE_FAILED", method.toString(), it) }
                }
                view.invalidate()
            }
        }
        HookDiagnostics.event(TAG, "RESTYLED", "${replay.size} views")
    }

    private fun copied(args: Array<Any?>): Array<Any?> = Array(args.size) { (args[it] as? Bundle)?.let(::Bundle) ?: args[it] }

    private fun muted(bundle: Bundle) = Bundle(bundle).apply {
        putFloat("alpha", 0f)
        putInt("strokeWidth", 0)
    }

    /**
     * setMaterialCustomized(blurRadius, saturation, color1, opacity1, fusion1, color2, opacity2,
     * fusion2, [color3, opacity3, fusion3,] finalOpacity, finalFusion[, positionType]).
     */
    private fun recolor(args: Array<Any?>, style: Style) {
        val masks = if (args.size >= 13) 3 else 2
        for (mask in 0 until masks) {
            val at = 2 + mask * 3
            val color = args[at] as? Int ?: continue
            val opacity = args[at + 1] as? Float ?: continue
            val fusion = args[at + 2] as? Int ?: continue
            // A dense mask is a state fill (an active tile, a slider's level), not the glass itself.
            if (opacity >= STATE_FILL_OPACITY) continue
            args[at] = style.color(color)
            args[at + 1] = style.opacity(opacity, fusion)
        }
    }

    private const val STYLE_TTL_MS = 2_000L
    private const val STATE_FILL_OPACITY = 0.6f
    private val HOOKED = setOf(
        "setGlassEffectInnerStrokeLight", "setGlassEffectHighInnerStrokeLight",
        "setGlassEffectTimelineEnable", "setGlassEffectTimelineEnableDelayed",
        "setMaterialCustomized", "setMaterial"
    )
}
