package zrx.zeroxware.glass

import android.appwidget.AppWidgetHostView
import android.content.Context
import android.database.ContentObserver
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt
import zrx.zeroxware.app.TYPED_MAX
import zrx.zeroxware.app.int
import zrx.zeroxware.app.on
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics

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
    /** Percent of vivo's blur radius everywhere, 100 = vivo's. */
    const val SETTING_BLUR = "zeroxware_glass_blur"
    /** Percent of vivo's blur radius behind the shade and the control center, on top of [SETTING_BLUR]. */
    const val SETTING_SHADE_BLUR = "zeroxware_glass_shade_blur"
    /** Percent of vivo's lens refraction: how strongly the glass bends what is behind it. */
    const val SETTING_REFRACTION = "zeroxware_glass_refraction"
    /** Percent of vivo's refraction range: how far in from the edge the glass bends, its "liquid" look. */
    const val SETTING_LIQUID = "zeroxware_glass_liquid"
    /** Percent of the colour fringes of the glass [GlassShader] draws. */
    const val SETTING_FRINGE = "zeroxware_glass_fringe"
    /** Percent of how far the glass [GlassShader] draws takes its tone from what is behind it. */
    const val SETTING_BACKDROP_TONE = "zeroxware_glass_backdrop_tone"
    /** Percent of vivo's plain mask opacity: under 100 clearer, over 100 more frosted. */
    const val SETTING_FROST = "zeroxware_glass_frost"
    /** Percent of vivo's edge light brightness. */
    const val SETTING_STROKE_ALPHA = "zeroxware_glass_stroke_alpha"
    /** Percent of vivo's edge light width. */
    const val SETTING_STROKE_WIDTH = "zeroxware_glass_stroke_width"
    /** Percent of vivo's backdrop saturation: how colourful the things behind the glass look. */
    const val SETTING_SATURATION = "zeroxware_glass_saturation"
    /** 1 = the screen behind the shade keeps its size (vivo zooms it out to 92 % as the shade opens). */
    const val SETTING_SHADE_NO_ZOOM = "zeroxware_shade_no_zoom"
    /** Like Apple's glass of the cover sheet, and of the home screen as long as [SETTING_ICON_SYNC] ([shell]): an [AppleTheme] by its ordinal. */
    const val SETTING_APPLE_THEME = "zeroxware_glass_apple_theme"
    /** For each [AppleTheme], the percent of the backdrop its glass lets through. */
    val SETTING_APPLE_CLARITY = listOf("zeroxware_glass_apple_clarity", "zeroxware_glass_apple_clarity_light",
        "zeroxware_glass_apple_clarity_dark")
    /** RGB tint of that glass, 0 = none, and 0..100 how far it goes. */
    const val SETTING_APPLE_TINT = "zeroxware_glass_apple_tint"
    const val SETTING_APPLE_TINT_STRENGTH = "zeroxware_glass_apple_tint_strength"
    /** 1 (the default) = the home screen's glass (icons, folders, the dock, widgets) is the system's; 0 = its own, below. */
    const val SETTING_ICON_SYNC = "zeroxware_glass_icon_sync"
    /** The home screen's own glass: its theme, the share of the backdrop each theme lets through, its tint. */
    const val SETTING_ICON_THEME = "zeroxware_glass_icon_theme"
    val SETTING_ICON_CLARITY = listOf("zeroxware_glass_icon_clarity", "zeroxware_glass_icon_clarity_light",
        "zeroxware_glass_icon_clarity_dark")
    const val SETTING_ICON_TINT = "zeroxware_glass_icon_tint"
    const val SETTING_ICON_TINT_STRENGTH = "zeroxware_glass_icon_tint_strength"

    val KEYS = listOf(SETTING_HIGHLIGHTS, SETTING_TINT, SETTING_TINT_STRENGTH, SETTING_TONE,
        SETTING_BLUR, SETTING_SHADE_BLUR, SETTING_REFRACTION, SETTING_LIQUID, SETTING_FROST,
        SETTING_STROKE_ALPHA, SETTING_STROKE_WIDTH, SETTING_SATURATION, SETTING_SHADE_NO_ZOOM, SETTING_FRINGE,
        SETTING_BACKDROP_TONE, SETTING_APPLE_THEME, SETTING_APPLE_TINT, SETTING_APPLE_TINT_STRENGTH,
        SETTING_ICON_SYNC, SETTING_ICON_THEME, SETTING_ICON_TINT, SETTING_ICON_TINT_STRENGTH) + SETTING_APPLE_CLARITY + SETTING_ICON_CLARITY

    /**
     * The shell glass of each theme ([shell]): the grey of its one plain mask, the percent of the
     * backdrop it lets through by default, and the share of the backdrop's colour it keeps.
     * iOS 26 at the edges of its icons (the user's samples): Clear Light 20 lighter than an even
     * backdrop of 162 with the colour at 0.86-0.9 (a fit over its darker parts, 0.61 x + 85, takes in
     * their lighter blur and comes out milky), Clear Dark 0.29 x + 30 with the colour at 0.68.
     */
    enum class AppleTheme(val grey: Int, val clarity: Int, val chroma: Float) {
        /** 0.76 x + 26: the dark 19 lighter, a middle grey as it is, the light 22 darker; the colour kept. */
        CLEAR(0x6C6C6C, 76, 1f),
        /** iOS's Clear Light, a little white over the backdrop rather than milk: 0.82 x + 44. */
        LIGHT(0xF5F5F5, 82, 0.9f),
        /** Smoky, iOS's Clear Dark with a little of its blur taken out: 0.34 x + 28. */
        DARK(0x2A2A2A, 34, 0.7f),
    }

    /**
     * One shell glass as set ([shell]): its [theme], the share of the backdrop it lets through
     * ([clarity]) and its tint.
     */
    class Look(
        val theme: AppleTheme = AppleTheme.CLEAR,
        val clarity: Float = theme.clarity / 100f,
        val tint: Int = 0,
        val tintStrength: Float = SHELL_TINT_STRENGTH
    ) {
        /** The mask (RGB): the theme's grey, its hue moved towards the tint at the grey's own lightness. */
        fun color(): Int = if (tint == 0 || tintStrength <= 0f) theme.grey else Style(true, tint, tintStrength, 0f).color(theme.grey)

        /** The mask's opacity: the share of the backdrop the glass hides; a tint takes a little more. */
        fun opacity(): Float {
            val base = (1f - clarity).coerceIn(0f, MAX_SHELL_OPACITY)
            return if (tint == 0) base else (base + (1f - base) * SHELL_TINT_GAIN * tintStrength).coerceAtMost(MAX_SHELL_OPACITY)
        }

        /**
         * vivo's saturation (HSL, before the masks) that leaves the theme's share of the backdrop's
         * colour: s / 100 multiplies the colour by 1 / (1 - s), the mask by 1 - opacity.
         */
        fun saturation() = ((1f - (1f - opacity()) / theme.chroma) * 100f).coerceIn(0f, MAX_SHELL_SATURATION)
    }

    /** Like Apple's shell glass: the [system]'s (the cover sheet's), and the [home] screen's, the same one unless set apart. */
    class Apple(val system: Look = Look(), val home: Look = system) {
        private fun look(home: Boolean) = if (home) this.home else system
        fun color(home: Boolean) = look(home).color()
        fun opacity(home: Boolean) = look(home).opacity()
        fun saturation(home: Boolean) = look(home).saturation()
    }

    class Style(
        val highlights: Boolean, val tint: Int, val strength: Float, val tone: Float,
        val blur: Float = 1f, val shadeBlur: Float = 1f, val refraction: Float = 1f, val liquid: Float = 1f, val frost: Float = 1f,
        val strokeAlpha: Float = 1f, val strokeWidth: Float = 1f, val saturation: Float = 1f,
        val shadeZoom: Boolean = true,
        val fringe: Float = 1f,
        val backdropTone: Float = 1f,
        /** Battery saver is on: [GlassShader] draws the cheap glass. */
        val saver: Boolean = false,
        val apple: Apple = Apple()
    ) {
        /** vivo's edge light [alpha] at the chosen brightness. */
        fun strokeAlpha(alpha: Float) = (alpha * strokeAlpha).coerceIn(0f, 1f)

        /** vivo's edge light [width] in px at the chosen thickness, never thinner than 1 px. */
        fun strokeWidth(width: Int) = if (width <= 0) width else (width * strokeWidth).roundToInt().coerceIn(1, MAX_STROKE_PX)

        val recolors get() = tint != 0 && strength > 0f || tone != 0f
        /** Masks change: a tint, a tone or another opacity. */
        val remasks get() = recolors || frost != 1f

        /**
         * [color] (RGB, alpha byte kept) moved towards the tint, then towards white / black. The
         * tint changes only the hue: the mask keeps its own lightness, so a pastel tint over vivo's
         * grey and white masks no longer darkens the glass (the shade and the lock screen went navy).
         */
        fun color(color: Int, tinted: Boolean = true): Int {
            var r = Color.red(color).toFloat()
            var g = Color.green(color).toFloat()
            var b = Color.blue(color).toFloat()
            if (tinted && tint != 0 && strength > 0f) {
                val before = luma(r, g, b)
                r += (Color.red(tint) - r) * strength
                g += (Color.green(tint) - g) * strength
                b += (Color.blue(tint) - b) * strength
                val after = luma(r, g, b)
                if (after > 0.5f) {
                    val k = before / after
                    r *= k; g *= k; b *= k
                    // A channel over white: spread the excess over the others, towards white.
                    val over = maxOf(r, g, b) - 255f
                    if (over > 0f) {
                        val lift = (over / 255f).coerceAtMost(1f)
                        r = (r + (255f - r) * lift).coerceAtMost(255f)
                        g = (g + (255f - g) * lift).coerceAtMost(255f)
                        b = (b + (255f - b) * lift).coerceAtMost(255f)
                    }
                }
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
        fun opacity(opacity: Float, fusion: Int, tinted: Boolean = true): Float {
            // A mask at zero is switched off on purpose (the top of the shade fades through them).
            if (fusion != 0 || opacity <= 0f) return opacity
            val gain = 0.35f * (if (tinted && tint != 0) strength else 0f) + 0.5f * abs(tone)
            return ((opacity + (1f - opacity) * gain) * frost).coerceAtMost(0.85f)
        }

        private fun luma(r: Float, g: Float, b: Float) = 0.2126f * r + 0.7152f * g + 0.0722f * b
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
            Settings.Global.getInt(resolver, SETTING_TINT_STRENGTH, 40).coerceIn(0, TYPED_MAX) / 100f,
            Settings.Global.getInt(resolver, SETTING_TONE, 0).coerceIn(-TYPED_MAX, TYPED_MAX) / 100f,
            percent(resolver, SETTING_BLUR, 0),
            percent(resolver, SETTING_SHADE_BLUR, 0),
            percent(resolver, SETTING_REFRACTION, 0),
            percent(resolver, SETTING_LIQUID, 1),
            percent(resolver, SETTING_FROST, 0),
            percent(resolver, SETTING_STROKE_ALPHA, 0),
            percent(resolver, SETTING_STROKE_WIDTH, 1),
            percent(resolver, SETTING_SATURATION, 0),
            Settings.Global.getInt(resolver, SETTING_SHADE_NO_ZOOM, 0) != 1,
            percent(resolver, SETTING_FRINGE, 0),
            percent(resolver, SETTING_BACKDROP_TONE, 0),
            context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true,
            apple(resolver)
        ).also {
            cached = it
            cachedAt = now
        }
    }

    private fun apple(resolver: android.content.ContentResolver): Apple {
        val system = look(resolver, SETTING_APPLE_THEME, SETTING_APPLE_CLARITY, SETTING_APPLE_TINT, SETTING_APPLE_TINT_STRENGTH)
        if (Settings.Global.getInt(resolver, SETTING_ICON_SYNC, 1) != 0) return Apple(system)
        return Apple(system, look(resolver, SETTING_ICON_THEME, SETTING_ICON_CLARITY, SETTING_ICON_TINT, SETTING_ICON_TINT_STRENGTH))
    }

    private fun look(resolver: android.content.ContentResolver, themeKey: String, clarityKeys: List<String>, tintKey: String, strengthKey: String): Look {
        val theme = AppleTheme.entries.getOrElse(Settings.Global.getInt(resolver, themeKey, 0)) { AppleTheme.CLEAR }
        return Look(
            theme,
            Settings.Global.getInt(resolver, clarityKeys[theme.ordinal], theme.clarity).coerceIn(0, 100) / 100f,
            Settings.Global.getInt(resolver, tintKey, 0),
            Settings.Global.getInt(resolver, strengthKey, 40).coerceIn(0, 100) / 100f
        )
    }

    /** A slider's percent, as far past the slider as it can be typed ([IntRange.typed]). */
    private fun percent(resolver: android.content.ContentResolver, key: String, least: Int) =
        Settings.Global.getInt(resolver, key, 100).coerceIn(least, TYPED_MAX) / 100f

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
                    if (method.name == ROTATION) {
                        // vivo's light effect sets its rotation again whenever one of its values
                        // changes (a press, a swipe): the tilt stays on top of it.
                        if (GlassMotion.pushing()) return
                        val turns = args[0] as? Float ?: return
                        sample(view, method, args)
                        if (!vivoTurns(view, turns)) args[0] = turns + GlassMotion.offsetTurns()
                        return
                    }
                    val own = if (method.name == "setGlassEffectInnerStrokeLight") (args.getOrNull(2) as? Float)?.let { vivoTurns(view, it) } == true else false
                    // Our own shell set-up over a preset is not vivo's call: a replay would keep it off the sheet.
                    if (!shaping) remember(view, method, args)
                    sample(view, method, args)
                    val style = style(view.context)
                    when (method.name) {
                        // (color, alpha, rotation, lengthL, lengthR, strokeWidth[, saturation]) or a Bundle.
                        "setGlassEffectInnerStrokeLight" -> when {
                            args[0] is Bundle -> args[0] = stroked(args[0] as Bundle, style)
                            !style.highlights -> args[1] = 0f
                            args.size >= 6 -> {
                                (args[1] as? Float)?.let { args[1] = style.strokeAlpha(it) }
                                (args[5] as? Int)?.let { args[5] = style.strokeWidth(it) }
                                // A card vivo sets up again (a notification rebound while the phone
                                // is still) starts at the tilt's angle, not at vivo's.
                                if (!own) (args[2] as? Float)?.let { args[2] = it + GlassMotion.offsetTurns() }
                            }
                        }
                        // (alpha, rotation, length, strokeWidth) or a Bundle: the highlight vivo's
                        // light effect shows under the finger (tiles, sliders, a swiped card). Its
                        // rotation points at the touch, so the tilt stays out of it.
                        "setGlassEffectHighInnerStrokeLight" -> when {
                            args[0] is Bundle -> args[0] = stroked(args[0] as Bundle, style)
                            !style.highlights -> args[0] = 0f
                            args.size >= 4 -> {
                                (args[0] as? Float)?.let { args[0] = style.strokeAlpha(it) }
                                (args[3] as? Int)?.let { args[3] = style.strokeWidth(it) }
                            }
                        }
                        "setGlassEffectTimelineEnable", "setGlassEffectTimelineEnableDelayed" -> if (!style.highlights) {
                            if (args[0] is Boolean) args[0] = false
                            else if (args[0] is Bundle) args[0] = Bundle(args[0] as Bundle).apply { putBoolean("enable", false) }
                        }
                        "setMaterialCustomized" -> if (args.size >= 10 && args[2] is Int) {
                            if (systemUi() && !shaping) {
                                // Masks of its own now: no longer the preset's, maybe a state fill.
                                presetStyles.remove(view)
                                if (dense(args, 2, if (args.size >= 13) 3 else 2)) stateFills[view] = true else stateFills.remove(view)
                            }
                            (args[0] as? Float)?.let { args[0] = clean(it, it * style.blur) }
                            val shell = shell(view, args, style)
                            (args[1] as? Float)?.let { args[1] = (if (shell) style.apple.saturation(!systemUi()) else it) * style.saturation }
                            // The shell glass takes its colour from Like Apple's own settings alone.
                            if (style.remasks && !shell) recolor(args, style, 2, if (args.size >= 13) 3 else 2, false, !systemUi())
                        }
                        // The shade's blurred background (VivoDynamicBlurBg): grey blend masks only.
                        "setMaterialMaskFusion" -> if (args.size >= 9 && args[1] is Int) {
                            if (view in systemShell) shellFusion(args, style)
                            else {
                                (args[0] as? Float)?.let { args[0] = it * style.saturation }
                                if (style.recolors) recolor(args, style, 1, if (args.size >= 12) 3 else 2, true, !systemUi())
                            }
                        }
                        // Only the shade's background animates its blur this way in SystemUI.
                        "setMaterialBlurRadius" -> (args[0] as? Float)?.let {
                            val shade = if (android.app.Application.getProcessName() == SYSTEM_UI) style.shadeBlur else 1f
                            args[0] = it * (style.blur * shade).coerceAtMost(TYPED_MAX / 100f)
                        }
                        // The shade's blurred backdrop (VivoDynamicBlurBg) shrinks to 92 % as it opens.
                        "setMaterialScale" -> if (!style.shadeZoom && systemUi() && args.firstOrNull() is Float) args[0] = 1f
                        // vivo's second lens along the top and bottom of SurfaceFlinger's cards, and
                        // its rainbow in their corners: under Like Apple neither (see surfaceFlinger).
                        "setGlassEffectLensRefraction" -> if (surfaceFlinger(view) && args.firstOrNull() is Float) args[0] = -1f
                        "setGlassEffectDispersion" -> if (surfaceFlinger(view) && args.firstOrNull() is Float) args[0] = 0f
                        // (refractionIntensity, refractionRange): the lens of the launcher's glass.
                        "setGlassEffectCustomized" -> if (args.size == 2 && args[0] is Float && args[1] is Float) {
                            val flinger = surfaceFlinger(view)
                            args[0] = (args[0] as Float) * style.refraction * (if (flinger) FLINGER_LENS else 1f)
                            args[1] = (args[1] as Float) * style.liquid * (if (flinger) FLINGER_RANGE else 1f)
                        }
                        "setMaterial" -> if (args.size == 1 && args[0] is Bundle) {
                            // RemoteViews (widgets) carry the stroke light as a nested bundle.
                            val bundle = Bundle(args[0] as Bundle)
                            bundle.getBundle("setGlassEffectInnerStrokeLight")?.let { bundle.putBundle("setGlassEffectInnerStrokeLight", stroked(it, style)) }
                            args[0] = bundle
                        }
                    }
                }

                override fun afterSafe(param: MethodHookParam) {
                    if (GlassShader.active && method.name in SHAPING) (param.thisObject as? View)?.let { view ->
                        if (method.name == "setMaterial" && param.args.size >= 2) (param.args[1] as? Int)?.let {
                            val was = contentTypes.put(view, it)
                            // The lens may have come first: once the glass turns out to be
                            // SurfaceFlinger's, it is given again and made shallow.
                            if (was != it && surfaceFlinger(view)) relens(view)
                        }
                        // Plates made to measure (0) and plain blurs (-1) have no lens yet.
                        if (method.name != "setMaterial" || (param.args[0] as? Int ?: 0) > 0) tune(view)
                        widgetLater(view)
                        if (systemUi()) shellLater(view)
                    }
                    // Presets (the control center's tiles, the lock screen buttons) resolve their
                    // masks inside the framework: the tint goes on top as an extra light mask.
                    if (method.name == "setMaterial" && param.args.firstOrNull() is Int) {
                        val view = param.thisObject as? View ?: return
                        // A preset set again puts its edge light back at vivo's angle: the tilt
                        // returns at once instead of jumping in with the next refresh.
                        if (!ownLights.containsKey(view)) GlassMotion.turn(view, vivoRotation(view))
                        // The plugin's views carry its own context: check the process instead.
                        if (!systemUi()) return
                        // Our own style 0 under the card recipe ([cardGlass]): the preset stays the view's.
                        if (shaping) return
                        presets[view] = true
                        val preset = param.args[0] as Int
                        if (preset > 0) presetStyles[view] = preset else presetStyles.remove(view)
                        stateFills.remove(view)
                        presetLook(view, style(view.context))
                    }
                }
            })
        }
        HookDiagnostics.event(TAG, "REGISTERED", "${methods.size} View glass setters")
        runCatching {
            HookBridge.hookMethod(View::class.java.getMethod("setPressed", Boolean::class.javaPrimitiveType), object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    if (!GlassShader.active) return
                    val view = param.thisObject as? View ?: return
                    pressed(view, param.args[0] as? Boolean ?: return)
                }
            })
        }.onFailure { HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "setPressed", it) }
        // Android hands a pressed view the finger's point for its ripple: the glass swells there.
        runCatching {
            val f = Float::class.javaPrimitiveType
            HookBridge.hookMethod(View::class.java.getMethod("drawableHotspotChanged", f, f), object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    if (!GlassShader.active) return
                    val view = param.thisObject as? View ?: return
                    val x = param.args[0] as? Float ?: return
                    val y = param.args[1] as? Float ?: return
                    glassUnder(view).forEach { glass ->
                        val dx = if (glass === view) 0f else glass.left.toFloat()
                        val dy = if (glass === view) 0f else glass.top.toFloat()
                        GlassShader.spot(glass, x - dx, y - dy, style(glass.context))
                    }
                }
            })
        }.onFailure { HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "drawableHotspotChanged", it) }
        if (android.app.Application.getProcessName() == LAUNCHER) rescrim()
    }

    /**
     * A finger on glass drawn by [GlassShader] (the view itself, or a glass background among its
     * children): the lens folds within about two frames and lets go over 400 ms, as on iOS
     * (third-party measurements: full fold two frames after the touch, back in 330-460 ms).
     */
    private fun pressed(view: View, down: Boolean) = glassUnder(view).forEach { press(it, down) }

    /** The glass drawn by [GlassShader] that a touch on [view] is on: the view itself, or a glass background among its children. */
    private fun glassUnder(view: View): List<View> =
        if (contentTypes[view] in 1..3) listOf(view)
        else (view as? android.view.ViewGroup)?.takeIf { it.childCount <= PRESS_CHILDREN }?.let { group ->
            (0 until group.childCount).map { group.getChildAt(it) }.filter { contentTypes[it] in 1..3 }
        } ?: emptyList()

    /**
     * The press animation of each glass, kept after it ends: the release starts from its value.
     * The animator reaches its view only weakly, or the entry would keep its own key alive.
     */
    private val holds = Collections.synchronizedMap(WeakHashMap<View, android.animation.ValueAnimator>())

    private fun press(view: View, down: Boolean) {
        if (down && style(view.context).saver) return
        val from = holds.remove(view)?.let { it.cancel(); it.animatedValue as? Float } ?: if (down) 0f else return
        val to = if (down) 1f else 0f
        if (from == to) return
        val style = style(view.context)
        val target = java.lang.ref.WeakReference(view)
        val hold = android.animation.ValueAnimator.ofFloat(from, to).apply {
            duration = if (down) PRESS_IN_MS else PRESS_OUT_MS
            interpolator = android.view.animation.DecelerateInterpolator(1.6f)
            addUpdateListener { animator -> target.get()?.let { GlassShader.press(it, animator.animatedValue as Float, style) } }
        }
        holds[view] = hold
        hold.start()
    }

    /** The setters after which a view's dispersion may be vivo's again. */
    private val SHAPING = setOf("setMaterial", "setMaterialCustomized", "setGlassEffectCustomized")

    /** Where a view's glass was last asked to be drawn: 1, 2 and 3 by its own process, 0 and 4 by SurfaceFlinger. */
    private val contentTypes = Collections.synchronizedMap(WeakHashMap<View, Int>())

    private fun tune(view: View) {
        if (contentTypes[view] in 1..3) GlassShader.tune(view, style(view.context))
    }

    /**
     * Glass SurfaceFlinger draws (the notification cards) with vivo's own shader, which
     * [GlassShader] cannot reach. Under Like Apple its lens is made about as shallow and narrow as
     * GlassShader's (vivo's 100 px over 60, the button next to the cards 48 over 42), and vivo's
     * second lens goes: it bends a band along the top and bottom by 0.42 of its range whatever the
     * first lens does, and that band showed the text of the card folded into its edge, with the
     * rainbow vivo's dispersion puts in the corners.
     */
    private fun surfaceFlinger(view: View) = GlassShader.active && contentTypes[view].let { it == 0 || it == 4 }

    private fun relens(view: View) {
        val call = synchronized(calls) { calls[view]?.entries?.firstOrNull { it.key.name == "setGlassEffectCustomized" } }
        view.post {
            runCatching { call?.key?.invoke(view, *copied(call.value)) }
            // Through the hook, which turns them off; vivo may never call them itself.
            runCatching { secondLens?.invoke(view, -1f) }
            runCatching { dispersion?.invoke(view, 0f) }
            view.invalidate()
        }
    }

    private val secondLens: Method? by lazy { runCatching { View::class.java.getDeclaredMethod("setGlassEffectLensRefraction", Float::class.java) }.getOrNull() }
    private val dispersion: Method? by lazy { runCatching { View::class.java.getDeclaredMethod("setGlassEffectDispersion", Float::class.java) }.getOrNull() }

    /** Keeps the call (in call order, Bundles copied) before the hook rewrites its arguments. */
    private fun remember(view: View, method: Method, args: Array<Any?>) {
        // A preset is not replayed: it would reset the group and region set after it.
        if (method.name == "setMaterial" && args.firstOrNull() is Int) {
            presetGlass[view] = true
            if (!observing) observe(view.context)
            return
        }
        val copy = copied(args)
        synchronized(calls) {
            val log = calls.getOrPut(view) { LinkedHashMap() }
            log.remove(method)
            log[method] = copy
        }
        if (!observing) observe(view.context)
    }

    /** The first call of every setter with its arguments, once per process: vivo's own values. */
    private val sampled = Collections.synchronizedSet(HashSet<String>())

    private fun sample(view: View, method: Method, args: Array<Any?>) {
        val key = "${view.javaClass.simpleName}.${method.name}/${args.size}"
        if (!sampled.add(key)) return
        @Suppress("DEPRECATION") // Bundle.get: the values are only printed, whatever their type
        val values = args.joinToString { (it as? Bundle)?.let { b -> b.keySet().joinToString(prefix = "{", postfix = "}") { k -> "$k=${b.get(k)}" } } ?: it.toString() }
        HookDiagnostics.event(TAG, "SAMPLE", "$key($values)")
    }

    /** Glass views with a plain edge light and the rotation vivo gave it; for [GlassMotion]. */
    fun strokeRotations(): List<Pair<View, Float>> {
        val turned = synchronized(rotations) {
            rotations.entries.mapNotNull { (view, seen) -> if (ownLights.containsKey(view)) null else view to seen.rotation }
        }
        // Glass from a preset (most notification cards: setMaterial(style, type)) gets its edge
        // light inside the framework, at vivo's rotation 0.
        val seen = turned.mapTo(HashSet()) { it.first }
        val preset = synchronized(presetGlass) { presetGlass.keys.filter { it !in seen && !ownLights.containsKey(it) } }
        return turned + preset.map { it to 0f }
    }

    /** Views given glass by a preset id (setMaterial(Int, ...)): their edge light turns too. */
    private val presetGlass = Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    /** The rotation vivo last gave a view's edge light, and how often it has changed lately. */
    private class Rotation(var rotation: Float, var changes: Int = 0, var since: Long = 0L)

    private val rotations = Collections.synchronizedMap(WeakHashMap<View, Rotation>())

    private fun vivoRotation(view: View): Float = rotations[view]?.rotation ?: 0f

    /**
     * Views whose edge light vivo turns by a sensor of its own (TrailInnerStrokeEffect with
     * setEnableRotateEdgeBySensor): the tiles and sliders of the control center, from 680 ms after
     * the panel opens (QSEffectManager), and the keys of the PIN pad. [GlassMotion] on top of
     * that turned the same edge twice, so these views are left to vivo for good: the panel then
     * opens with vivo's angle and nothing takes over half a second later.
     */
    private val ownLights = Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    /**
     * Notes the [rotation] vivo gives [view]'s edge light, through the rotation setter or the
     * full one, and says whether vivo turns that light itself. One call or a new value now and
     * then is setup (vivo's effect repeats its rotation with every press or swipe); a value that
     * keeps changing is its sensor, which vivo animates at 30 fps over 100 ms per reading. Replays
     * of a kept call carry the rotation it had.
     */
    private fun vivoTurns(view: View, rotation: Float): Boolean {
        if (ownLights.containsKey(view)) return true
        val seen = synchronized(rotations) { rotations.getOrPut(view) { Rotation(rotation) } }
        if (abs(rotation - seen.rotation) < 1e-4f) return false
        val now = SystemClock.uptimeMillis()
        if (now - seen.since > TURNING_WINDOW_MS) {
            seen.changes = 0
            seen.since = now
        }
        seen.rotation = rotation
        if (++seen.changes < TURNING_CHANGES) return false
        ownLights[view] = true
        HookDiagnostics.event(TAG, "OWN_LIGHT", "${view.javaClass.simpleName}: vivo turns its edge light by its own sensor")
        // Whatever the tilt added comes off; the call being made sets vivo's angle.
        GlassMotion.restore(view, rotation)
        return true
    }

    private fun observe(context: Context) {
        observing = true
        val process = android.app.Application.getProcessName()
        if (process == SYSTEM_UI || process == LAUNCHER) {
            Handler(Looper.getMainLooper()).post { runCatching { GlassMotion.start(context) }.onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", "glass motion", it) } }
        }
        val resolver = (context.applicationContext ?: context).contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = restyle()
        }
        KEYS.forEach {
            resolver.registerContentObserver(Settings.Global.getUriFor(it), false, observer)
        }
        // Battery saver on or off changes the glass the shader draws.
        runCatching {
            (context.applicationContext ?: context).registerReceiver(object : android.content.BroadcastReceiver() {
                override fun onReceive(c: Context, intent: android.content.Intent) = restyle()
            }, android.content.IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), null, Handler(Looper.getMainLooper()))
        }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "battery saver receiver", it) }
    }

    /** Replays every live view's glass setters on its own thread; the hook applies the new style. */
    private fun restyle() {
        cached = null
        val replay = synchronized(calls) { calls.keys.toList() }
        val tinted = synchronized(presets) { presets.keys.toList() }
        tinted.forEach { view -> view.post { presetLook(view, style(view.context)); view.invalidate() } }
        // The control center's preset glass keeps the masks just given: a kept customized call
        // may be an earlier state fill that a preset set since has replaced.
        replay.forEach { view -> view.post { if (view !in systemShell || !presetStyles.containsKey(view)) replay(view) } }
        if (GlassShader.active) synchronized(contentTypes) { contentTypes.keys.toList() }.forEach { view ->
            view.post { tune(view); view.invalidate() }
        }
        HookDiagnostics.event(TAG, "RESTYLED", "${replay.size} views, ${tinted.size} presets")
    }

    private fun copied(args: Array<Any?>): Array<Any?> = Array(args.size) { (args[it] as? Bundle)?.let(::Bundle) ?: args[it] }

    private fun muted(bundle: Bundle) = Bundle(bundle).apply {
        putFloat("alpha", 0f)
        putInt("strokeWidth", 0)
    }

    /** A stroke light bundle at the chosen brightness and thickness, or muted. */
    private fun stroked(bundle: Bundle, style: Style): Bundle {
        if (!style.highlights) return muted(bundle)
        return Bundle(bundle).apply {
            if (containsKey("alpha")) putFloat("alpha", style.strokeAlpha(getFloat("alpha")))
            if (containsKey("strokeWidth")) putInt("strokeWidth", style.strokeWidth(getInt("strokeWidth")))
        }
    }

    /**
     * The masks of setMaterialCustomized(blurRadius, saturation, color1, opacity1, fusion1, color2,
     * opacity2, fusion2, [color3, opacity3, fusion3,] finalOpacity, finalFusion[, positionType])
     * from [first] = 2, or of setMaterialMaskFusion(saturation, color1, ...) from [first] = 1.
     * The shade's background is made of dense blend masks ([denseBlend]); elsewhere a dense mask is
     * a state fill (an active tile, a slider's level), not the glass itself.
     */
    private fun recolor(args: Array<Any?>, style: Style, first: Int, masks: Int, denseBlend: Boolean, tinted: Boolean) {
        for (mask in 0 until masks) {
            val at = first + mask * 3
            val color = args[at] as? Int ?: continue
            val opacity = args[at + 1] as? Float ?: continue
            val fusion = args[at + 2] as? Int ?: continue
            if (opacity >= STATE_FILL_OPACITY && !(denseBlend && fusion != 0)) continue
            // In SystemUI the glass is mostly dark masks in blend modes, and a tint on them turns
            // deep navy (also from an extra mask on top): only light plain masks take it there.
            val tint = tinted || fusion == 0 && opacity > 0f && luminance(color) >= LIGHT_MASK
            args[at] = style.color(color, tint)
            args[at + 1] = style.opacity(opacity, fusion, tint)
        }
    }

    private fun systemUi() = android.app.Application.getProcessName() == SYSTEM_UI

    /**
     * Under Like Apple the launcher's app icons wear the glass of its folder plates. vivo draws
     * those as children of a batch (MaterialEffectManager.S): the page's ShortcutAndWidgetContainer
     * draws all their shapes with its own material (no edge light) through its batch shader
     * (`uLiquidGlass_Params`), which [GlassShader] does not replace: vivo's lens, no fringes, no
     * tone but the masks' ([shell]). Icons drawn with Like Apple's glass looked another material
     * beside them (the user, builds 489 to 493); the batch itself cannot take an icon, whose glass
     * is a region of the view (the plate without the label), so [GlassShader] draws that glass for
     * them instead.
     *
     * The same goes for the rest of the home screen's glass the batch leaves out: the dock's plate,
     * the small icons on a folder's plate, and widgets (any glass inside an AppWidgetHostView, or in
     * the host of vivo's card widgets such as the clock); the launcher's own menus, drawer and
     * recents keep Like Apple's glass.
     */
    fun folderGlass(view: View): Boolean = launcherGlass() && (view.javaClass.name in FOLDER_GLASS || inWidget(view))

    private fun launcherGlass() = GlassShader.active && android.app.Application.getProcessName() == LAUNCHER

    private fun inWidget(view: View): Boolean {
        var parent = view.parent
        while (parent != null) {
            if (parent is AppWidgetHostView || cardHost(parent.javaClass)) return true
            parent = parent.parent
        }
        return false
    }

    private val cardHosts = ConcurrentHashMap<Class<*>, Boolean>()

    private fun cardHost(type: Class<*>): Boolean = cardHosts.getOrPut(type) {
        generateSequence<Class<*>>(type) { it.superclass }.any { it.name == CARD_HOST }
    }

    /** Glass views that wait to be attached, for [widgetLater]. */
    private val detached = Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    /**
     * A widget's glass is set while RemoteViews (or vivo's widget views) build it, before it is put
     * in its widget, so [folderGlass] cannot tell it yet. Once attached, its calls are made again
     * and pass through [folderGlass] with the widget around them.
     */
    private fun widgetLater(view: View) {
        if (view.isAttachedToWindow || view.javaClass.name in FOLDER_GLASS || !launcherGlass()) return
        if (detached.put(view, true) != null) return
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                detached.remove(v)
                if (inWidget(v)) v.post { replay(v) }
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        })
    }

    private fun replay(view: View) {
        val log = synchronized(calls) { calls[view]?.entries?.map { it.key to it.value } } ?: return
        log.forEach { (method, args) ->
            runCatching { method.invoke(view, *copied(args)) }
                .onFailure { HookDiagnostics.event(TAG, "RESTYLE_FAILED", method.toString(), it) }
        }
        tune(view)
        view.invalidate()
    }

    /**
     * Under Like Apple the glass of the home screen (folders and the batch that draws them, app
     * icons, the small icons on a folder, the dock, the search pill, widgets) and of the cover
     * sheet (its pane, the cards on it) is one material, iOS's shell glass, in either system
     * theme. vivo's masks were close to clear (E6E6E6 at 0.1 and 262626 in colour dodge:
     * 0.907 x + 24 on the bench, white 255 -> 253), its night masks on the icons and the pane dark
     * (black at 0.35: 0.6 x + 15), so the home screen and the shade had three tones. vivo's
     * material shader mixes a plain mask linearly (fusionCompute, fusion 0: mix(backdrop, mask,
     * opacity)) for the batch and every glass alike, so one mask gives one tone everywhere (grey
     * 150 at 0.4 gave 0.6 x + 60 on the bench to the level). Its grey and opacity are the user's
     * theme and transparency ([Apple]): the clear theme lifts the dark a little and lowers the
     * light (grey 150 at 0.4 and grey 136 at 0.28 still read as white over the dark trees of the
     * user's wallpaper, builds 497 and 498), the light and dark ones are iOS 26's Clear Light and
     * Clear Dark. The saturation (HSL, before the masks) gives the colour back. The home screen's
     * glass takes the icon tint over the tint of all of it.
     *
     * Home screen glass is told by vivo's own glass theme masks (light or night) or [folderGlass];
     * the cover sheet's pane and cards by [shellPane]. False, and [args] left alone, for any other
     * glass.
     */
    private fun shell(view: View, args: Array<Any?>, style: Style): Boolean {
        if (!GlassShader.active) return false
        // The control center's glass keeps vivo's state fills and plain blurs.
        val shell = if (systemUi()) view in panes && (view !in systemShell || !dense(args, 2, if (args.size >= 13) 3 else 2) && !plain(args))
        else android.app.Application.getProcessName() == LAUNCHER && (folderGlass(view) || themeMasks(args))
        if (!shell) return false
        val home = !systemUi()
        if (home) shellViews += view
        args[2] = style.apple.color(home)
        args[3] = style.apple.opacity(home)
        args[4] = 0
        args[5] = 0
        args[6] = 0f
        args[7] = 0
        if (args.size >= 13) {
            args[8] = 0
            args[9] = 0f
            args[10] = 0
            args[11] = 1f
            args[12] = 0
        } else {
            args[8] = 1f
            args[9] = 0
        }
        if (shelled.add(view.javaClass.simpleName)) HookDiagnostics.event(TAG, "APPLIED", "shell glass on ${view.javaClass.simpleName}")
        if (inWidget(view)) view.post { clearScrim(view) }
        return true
    }

    /**
     * vivo's widgets lay a faint scrim of their own over the glass, under their content: the
     * calendar as its background (1A000000, black at a tenth, at night), the battery
     * (`DevicePowerWidgetLayout`) as a picture the size of the widget (202020 with the picture at a
     * tenth at night, 40FFFFFF by day). Over the shell glass that left them a tenth darker (or
     * lighter) than the folders and icons over the same wallpaper; on iOS a widget's own
     * background gives way to the glass. Under the shell glass a faint grey scrim goes from the
     * glass view and every view that fills it, once it is laid out; a coloured or solid background
     * stays. A widget that lays its scrim again (a new theme, size or blur style) loses it again
     * ([rescrim]).
     */
    private fun clearScrim(glass: View) {
        if (glass.width == 0 || glass.height == 0) {
            glass.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                override fun onLayoutChange(v: View, left: Int, top: Int, right: Int, bottom: Int, oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int) {
                    if (v.width == 0 || v.height == 0) return
                    v.removeOnLayoutChangeListener(this)
                    clearScrim(v)
                }
            })
            return
        }
        fun visit(view: View, depth: Int) {
            if (!covers(view, glass)) return
            unscrim(view, view.background)
            (view as? android.widget.ImageView)?.let { unscrim(view, it.drawable) }
            if (depth < SCRIM_DEPTH && view is android.view.ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
        }
        visit(glass, 0)
    }

    /** [view] is [glass] or fills it: a scrim on it lies over the whole widget. */
    private fun covers(view: View, glass: View) = view === glass ||
        glass.width > 0 && glass.height > 0 && view.width >= glass.width * SCRIM_COVER && view.height >= glass.height * SCRIM_COVER

    /** Clears [drawable], [view]'s background or picture, if it is a faint grey scrim (with the view's own alpha). */
    private fun unscrim(view: View, drawable: android.graphics.drawable.Drawable?) {
        val color = when (drawable) {
            is android.graphics.drawable.ColorDrawable -> drawable.color
            is android.graphics.drawable.GradientDrawable -> drawable.color?.defaultColor ?: return
            else -> return
        }
        val own = if (drawable is android.graphics.drawable.GradientDrawable) drawable.alpha / 255f else 1f
        val alpha = (Color.alpha(color) * own * view.alpha).roundToInt()
        val spread = maxOf(Color.red(color), Color.green(color), Color.blue(color)) - minOf(Color.red(color), Color.green(color), Color.blue(color))
        if (alpha == 0 || alpha > SCRIM_ALPHA || spread > SCRIM_SPREAD) return
        when (val mutated = drawable.mutate()) {
            is android.graphics.drawable.ColorDrawable -> mutated.color = Color.TRANSPARENT
            is android.graphics.drawable.GradientDrawable -> mutated.setColor(Color.TRANSPARENT)
        }
        if (scrims.add(view.javaClass.simpleName)) HookDiagnostics.event(TAG, "APPLIED", "scrim ${Integer.toHexString(color)} at $alpha off ${view.javaClass.simpleName}")
    }

    /**
     * The setters a widget lays its scrim with: one laid again over the shell glass goes again
     * ([clearScrim]). It is checked a frame later, as vivo sets the picture's alpha right after it.
     */
    private fun rescrim() {
        val image = android.widget.ImageView::class.java
        val drawable = android.graphics.drawable.Drawable::class.java
        val int = Int::class.javaPrimitiveType
        listOf(
            image.getMethod("setImageResource", int),
            image.getMethod("setImageDrawable", drawable),
            View::class.java.getMethod("setBackgroundDrawable", drawable),
            View::class.java.getMethod("setBackgroundColor", int),
        ).forEach { setter ->
            runCatching {
                HookBridge.hookMethod(setter, object : DiagnosticHook() {
                    override fun afterSafe(param: MethodHookParam) {
                        if (!GlassShader.active) return
                        val view = param.thisObject as? View ?: return
                        val picture = setter.declaringClass == image
                        val laid = laid(view, picture)
                        if (laid !is android.graphics.drawable.ColorDrawable && laid !is android.graphics.drawable.GradientDrawable) return
                        val glass = widgetGlass(view) ?: return
                        view.post { if (covers(view, glass)) unscrim(view, laid(view, picture)) }
                    }
                })
            }.onFailure { HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", setter.name, it) }
        }
    }

    private fun laid(view: View, picture: Boolean) = if (picture) (view as? android.widget.ImageView)?.drawable else view.background

    /** The widget's shell glass that [view] is, or lies in a few levels down. */
    private fun widgetGlass(view: View): View? {
        var at: View = view
        repeat(SCRIM_DEPTH + 1) {
            if (at in shellViews && inWidget(at)) return at
            at = at.parent as? View ?: return null
        }
        return null
    }

    private val scrims = Collections.synchronizedSet(HashSet<String>())

    /** vivo's glass theme on the home screen: E6E6E6 plain and 262626 in colour dodge, or at night black in darken and BFBFBF. */
    private fun themeMasks(args: Array<Any?>): Boolean {
        val first = (args[2] as? Int ?: return false) and 0xFFFFFF
        val firstOpacity = args[3] as? Float ?: return false
        val firstFusion = args[4] as? Int ?: return false
        val second = (args[5] as? Int ?: return false) and 0xFFFFFF
        val secondFusion = args[7] as? Int ?: return false
        return first == THEME_PLATE && firstFusion == 0 && second == THEME_SHADE && secondFusion == THEME_SHADE_FUSION ||
            first == 0 && firstFusion == NIGHT_FUSION && firstOpacity >= NIGHT_MASK && second == NIGHT_SHEEN
    }

    private val shelled = Collections.synchronizedSet(HashSet<String>())

    /** The launcher's glass given the shell masks by its theme masks rather than by [folderGlass]. */
    private val shellViews = Collections.newSetFromMap(Collections.synchronizedMap(WeakHashMap<View, Boolean>()))

    /** The cover sheet's pane and the cards on it. */
    private val panes = Collections.newSetFromMap(Collections.synchronizedMap(WeakHashMap<View, Boolean>()))

    /**
     * The cover sheet's pane, and a notification card while it is on the sheet ([on]), wear the
     * shell glass under Like Apple, in the dark theme too: on iOS the cards are the same glass as
     * the home screen. Set before the view's glass is set up.
     */
    fun shellPane(view: View, on: Boolean = true) {
        if (on) panes += view else panes -= view
    }

    /** Home screen glass that [GlassShader] draws as vivo draws its folders: no tone or fringes of its own. */
    fun vivoLook(view: View) = launcherGlass() && (folderGlass(view) || view in shellViews)

    /**
     * The control center (tiles, sliders, its player, the header's buttons) and the player at the
     * top of the cover sheet are the cover sheet cards' glass under Like Apple, as on iOS: the
     * cards' own recipe ([cardGlass]) with the shell masks, drawn by [GlassShader]'s own body with
     * its fringes ([toneless]). vivo gives them presets of its materialsdk (413 / 414: F2F2F2 at
     * 0.16 in max and 262626 at 0.16 in colour dodge, blur 0.04, lens 160 / 56, `BlurMaterial`),
     * which the framework resolves inside and which stayed milky and frosted (the user, build 526).
     * Neither the shell masks over the preset (`setMaterialMaskFusion`, drawn as vivo's folders,
     * build 527) nor a customized look at the lock screen's blur 0.4 over it (build 528, eight
     * times the cards' blur) was the cards' glass (the user): a trace of both showed the cards with
     * style 0, not a preset. Kept as vivo has them: the control center's blurred background, plain
     * blurs (no masks), state fills (an active tile, a slider's level) and glass SurfaceFlinger draws.
     */
    private val systemShell = Collections.newSetFromMap(Collections.synchronizedMap(WeakHashMap<View, Boolean>()))

    /** SystemUI glass whose last material call was a preset, by its style. */
    private val presetStyles = Collections.synchronizedMap(WeakHashMap<View, Int>())

    /** SystemUI glass whose last material call laid a state fill (dense masks). */
    private val stateFills = Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    /** The player's glass at the top of the shade's list: shell glass while the cover sheet is on. */
    private val mediaGlass = Collections.newSetFromMap(Collections.synchronizedMap(WeakHashMap<View, Boolean>()))

    /** Glass views of SystemUI that wait to be attached, for [shellLater]. */
    private val unplaced = Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    @Volatile private var sheetOn = false

    /** Our own shell set-up over a preset is running: not vivo's call, the hook neither keeps nor reads it as one. */
    private var shaping = false

    /** The cover sheet is on ([on]) or gone: the player on it wears the shell glass, as the cards. */
    fun sheet(on: Boolean) {
        if (sheetOn == on) return
        sheetOn = on
        if (!GlassShader.active) return
        synchronized(mediaGlass) { mediaGlass.toList() }.forEach { view -> view.post { if (on) enroll(view) else unenroll(view) } }
    }

    /**
     * Whether [view]'s glass is the control center's or the sheet's player, once it is attached:
     * the plugin sets glass up before its views are put in place.
     */
    private fun shellLater(view: View) {
        if (!GlassShader.active || view in systemShell || view.javaClass.name in SHELL_KEPT || contentTypes[view] !in 1..3) return
        if (view.isAttachedToWindow) return place(view)
        if (unplaced.put(view, true) != null) return
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                unplaced.remove(v)
                place(v)
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        })
    }

    private fun place(view: View) {
        var parent = view.parent
        while (parent != null) {
            when (parent.javaClass.name) {
                QS_CENTER -> return enroll(view)
                MEDIA_CONTAINER -> {
                    mediaGlass += view
                    if (sheetOn) enroll(view)
                    return
                }
            }
            parent = parent.parent
        }
    }

    private val enrolled = Collections.synchronizedSet(HashSet<String>())

    private fun enroll(view: View) {
        if (!systemShell.add(view)) return
        panes += view
        if (enrolled.add(view.javaClass.simpleName)) HookDiagnostics.event(TAG, "APPLIED", "shell glass on ${view.javaClass.simpleName} (${if (view in mediaGlass) "sheet player" else "control center"})")
        // Not inside the hook that found it: its own call made again would skip the hook.
        view.post { refresh(view) }
    }

    private fun unenroll(view: View) {
        if (!systemShell.remove(view)) return
        panes -= view
        view.post { refresh(view) }
    }

    /** [view]'s masks and lens again, as its last material call wants them now. */
    private fun refresh(view: View) {
        when {
            stateFills[view] == true -> Unit
            presetStyles.containsKey(view) -> if (view in systemShell) presetLook(view, style(view.context)) else restorePreset(view)
            else -> synchronized(calls) { calls[view]?.entries?.firstOrNull { it.key.name == "setMaterialCustomized" }?.let { it.key to it.value } }
                ?.let { (method, args) -> runCatching { method.invoke(view, *copied(args)) }.onFailure { HookDiagnostics.event(TAG, "RESTYLE_FAILED", method.toString(), it) } }
        }
        tune(view)
        view.invalidate()
    }

    /** A SystemUI preset's look: the tone on top ([overlay]), or for [systemShell] the sheet cards' glass instead of the preset. */
    private fun presetLook(view: View, style: Style) {
        if (view !in systemShell || !presetStyles.containsKey(view) || stateFills[view] == true) return overlay(view, style)
        cardGlass(view, style)
    }

    /**
     * The glass vivo gives a notification card (style 421's geometry, traced on the X300): its
     * own material (style 0), blurred in 4 passes at 0.05, with the lens and edge light of style
     * 421 and vivo's second-generation glass. Through the hook, as a card's: its blur, lens and
     * edge light take the sliders, its masks are the shell's.
     */
    private fun cardGlass(view: View, style: Style) {
        val type = contentTypes[view] ?: return
        shaping = true
        try {
            presetSetter?.invoke(view, 0, type)
            viewMethod("chooseMaterialBlurIteration", Int::class.javaPrimitiveType!!)?.invoke(view, CARD_BLUR_PASSES)
            viewMethod("setMaterialColorGain", Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!)?.invoke(view, 0f, 0f, CARD_COLOR_GAIN)
            customized?.invoke(view, CARD_BLUR, 0f, style.apple.color(false), style.apple.opacity(false).coerceAtLeast(0.01f), 0, 0, 0f, 0, 0, 0f, 0, 1f, 0)
            viewMethod("setGlassEffectCustomized", Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!)?.invoke(view, CARD_LENS, CARD_LENS_RANGE)
            viewMethod("setGlassEffectInnerStrokeLight", Int::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!,
                Float::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!)
                ?.invoke(view, Color.WHITE, CARD_LIGHT, 0f, -1f, -1f, CARD_LIGHT_WIDTH, CARD_LIGHT_SATURATION)
            viewMethod("enableMaterialG2Style", Boolean::class.javaPrimitiveType!!)?.invoke(view, true)
        } catch (e: Throwable) {
            HookDiagnostics.event(TAG, "NOT_APPLIED", "card glass on ${view.javaClass.simpleName}", e)
        } finally { shaping = false }
        tune(view)
    }

    private val viewMethods = ConcurrentHashMap<String, Method>()

    /** A public View method of vivo's framework, or null where it is missing. */
    private fun viewMethod(name: String, vararg types: Class<*>): Method? {
        val key = name + types.joinToString(",", "(", ")") { it.name }
        viewMethods[key]?.let { return it }
        return runCatching { View::class.java.getMethod(name, *types) }
            .onFailure { HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", key, it) }
            .getOrNull()?.also { viewMethods[key] = it }
    }

    /** The player off the sheet: its preset again, as vivo set it (the tone goes on top through the hook). */
    private fun restorePreset(view: View) {
        val preset = presetStyles[view] ?: return
        val type = contentTypes[view] ?: return
        runCatching { presetSetter?.invoke(view, preset, type) }
            .onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "preset $preset again on ${view.javaClass.simpleName}", it) }
    }

    /** setMaterialMaskFusion(saturation, color1, opacity1, fusion1, ..., finalOpacity, finalFusion) given the shell's one mask. */
    private fun shellFusion(args: Array<Any?>, style: Style) {
        args[0] = style.apple.saturation(false) * style.saturation
        args[1] = style.apple.color(false)
        args[2] = style.apple.opacity(false)
        args[3] = 0
        for (at in 4 until args.size - 2 step 3) {
            args[at] = 0
            args[at + 1] = 0f
            args[at + 2] = 0
        }
        args[args.size - 2] = 1f
        args[args.size - 1] = 0
    }

    /** setMaterialCustomized(blur, saturation, 3 x (color, opacity, fusion), finalOpacity, finalFusion). */
    private val customized: Method? by lazy {
        val i = Int::class.javaPrimitiveType
        val f = Float::class.javaPrimitiveType
        runCatching { View::class.java.getMethod("setMaterialCustomized", f, f, i, f, i, i, f, i, i, f, i, f, i) }
            .onFailure { HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "setMaterialCustomized", it) }
            .getOrNull()
    }

    /** setMaterial(preset, contentType). */
    private val presetSetter: Method? by lazy {
        val i = Int::class.javaPrimitiveType
        runCatching { View::class.java.getMethod("setMaterial", i, i) }
            .onFailure { HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "setMaterial(int, int)", it) }
            .getOrNull()
    }

    /** One of [masks] masks from [first] (color, opacity, fusion) is a state fill: dense. */
    private fun dense(args: Array<Any?>, first: Int, masks: Int) =
        (0 until masks).any { (args.getOrNull(first + it * 3 + 1) as? Float ?: 0f) >= STATE_FILL_OPACITY }

    /** A setMaterialCustomized call with no mask at all: a plain blur. */
    private fun plain(args: Array<Any?>) = (0 until if (args.size >= 13) 3 else 2).all { (args.getOrNull(3 + it * 3) as? Float ?: 0f) <= 0f }

    /** The cover sheet's pane (and cards): the tone is the shell masks', [GlassShader] adds none (it keeps the fringes). */
    fun toneless(view: View) = GlassShader.active && view in panes

    /** The launcher draws the shell glass: [GlassIconMaterial]'s frost follows its tone. */
    fun shellTone() = launcherGlass()

    /**
     * The blur radius [wanted] for glass vivo gave [vivo], kept off the grid when the glass is
     * [GlassShader]'s. Vivo blurs a texture shrunk about eight times; under 0.01 its blur no longer
     * hides the shrinking, and thin lines behind the glass break into dots (checked on the X300).
     * Vivo's own small radii (the control center's tiles, over a backdrop already blurred) stay.
     */
    private fun clean(vivo: Float, wanted: Float) =
        if (GlassShader.active && vivo >= MIN_CLEAN_BLUR && wanted < MIN_CLEAN_BLUR) MIN_CLEAN_BLUR else wanted

    private fun luminance(color: Int) = (0.2126f * Color.red(color) + 0.7152f * Color.green(color) + 0.0722f * Color.blue(color)) / 255f

    private val presets = Collections.synchronizedMap(WeakHashMap<View, Boolean>())
    private val maskAdd: Method? by lazy {
        val i = Int::class.javaPrimitiveType
        val f = Float::class.javaPrimitiveType
        runCatching { View::class.java.getMethod("setMaterialMaskAdd", i, f, i, i, f, i, i, f, i) }
            .onFailure { HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "setMaterialMaskAdd", it) }
            .getOrNull()
    }

    /**
     * The tone as an extra mask over a preset: white or black at up to 45%. A mask at zero
     * opacity clears an earlier overlay.
     */
    private fun overlay(view: View, style: Style) {
        val method = maskAdd ?: return
        // No tint here: an added mask of any colour, even a light pastel, turns the tiles and the
        // brightness slider deep navy (checked on the X300). Only the tone goes on top.
        val tint = 0
        val tintOpacity = 0f
        val tone = if (style.tone > 0f) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        // The shell glass takes its tone from Like Apple's settings alone.
        val toneOpacity = if (view in systemShell) 0f else (0.45f * abs(style.tone)).coerceAtMost(1f)
        runCatching { method.invoke(view, tint, tintOpacity, 0, tone, toneOpacity, 0, 0, 0f, 0) }
            .onFailure { HookDiagnostics.event(TAG, "OVERLAY_FAILED", view.javaClass.name, it) }
    }

    private const val LIGHT_MASK = 0.6f
    /** The shell glass ([Apple]): its mask at most this dense, vivo's saturation at most this (x5). */
    private const val MAX_SHELL_OPACITY = 0.95f
    private const val MAX_SHELL_SATURATION = 80f
    /** A tint's default strength, and how much of the backdrop it hides at full strength. */
    private const val SHELL_TINT_STRENGTH = 0.4f
    private const val SHELL_TINT_GAIN = 0.3f
    /** vivo's glass theme by day (and on folders, the dock and search at night): E6E6E6 plain, 262626 in colour dodge (7). */
    private const val THEME_PLATE = 0xE6E6E6
    private const val THEME_SHADE = 0x262626
    private const val THEME_SHADE_FUSION = 7
    /** vivo's glass theme on icons, small folders and widgets at night: black in darken (2) at 0.35, BFBFBF plain. */
    private const val NIGHT_FUSION = 2
    private const val NIGHT_MASK = 0.3f
    private const val NIGHT_SHEEN = 0xBFBFBF
    /** A widget's own scrim over the shell glass ([clearScrim]): at most this alpha, a grey (channels this close). */
    private const val SCRIM_ALPHA = 0x40
    private const val SCRIM_SPREAD = 16
    /** A view that covers this much of a widget's glass each way lies over the whole widget. */
    private const val SCRIM_COVER = 0.9f
    /** How deep under a widget's glass its scrim may lie (the battery's: glass, layout, picture). */
    private const val SCRIM_DEPTH = 3
    private const val MIN_CLEAN_BLUR = 0.01f
    /** App icons (in place and dragged), the dock's plate and the small icons on a folder's plate. */
    private val FOLDER_GLASS = setOf(
        "com.bbk.launcher2.icon.morph.MorphItemIcon",
        "com.bbk.launcher2.ui.dragndrop.j",
        "com.bbk.launcher2.ui.hotseat.NinePatchInsideBlurView",
        "com.bbk.launcher2.folder.OriginFolderClickIcon",
    )
    /** The control center's window view, and the shade list's player ([systemShell]). */
    private const val QS_CENTER = "com.vivo.systemuiplugin.systemui.vivoqscenter.QSCenterWindowView"
    private const val MEDIA_CONTAINER = "com.android.systemui.statusbar.notification.stack.MediaContainerView"
    /** The control center's blurred background (a preset with its masks off): not shell glass. */
    private val SHELL_KEPT = setOf("com.vivo.systemuiplugin.systemui.vivoqscenter.view.VivoQSGradientBlurView")
    /** A notification card's glass ([cardGlass]): vivo's style 421 and the calls traced on a card. */
    private const val CARD_BLUR = 0.05f
    private const val CARD_BLUR_PASSES = 4
    private const val CARD_COLOR_GAIN = 0.1f
    private const val CARD_LENS = 100f
    private const val CARD_LENS_RANGE = 60f
    private const val CARD_LIGHT = 0.56f
    private const val CARD_LIGHT_WIDTH = 4
    private const val CARD_LIGHT_SATURATION = 0.35f
    /** The host of vivo's card widgets; the others sit in an AppWidgetHostView. */
    private const val CARD_HOST = "com.bbk.launcher2.widget.quickcard.LauncherCardHostRootView"
    private const val FLINGER_LENS = 0.48f
    private const val PRESS_IN_MS = 40L
    private const val PRESS_OUT_MS = 400L
    private const val PRESS_CHILDREN = 6
    private const val FLINGER_RANGE = 0.75f
    private const val MAX_STROKE_PX = 24
    private const val SYSTEM_UI = "com.android.systemui"
    private const val LAUNCHER = "com.bbk.launcher2"
    private const val STYLE_TTL_MS = 2_000L
    private const val STATE_FILL_OPACITY = 0.6f
    private const val ROTATION = "setGlassEffectInnerStrokeLightRotation"
    /** This many rotation changes within the window mean vivo is turning the light itself. */
    private const val TURNING_CHANGES = 2
    private const val TURNING_WINDOW_MS = 1_000L
    private val HOOKED = setOf(
        ROTATION,
        "setGlassEffectInnerStrokeLight", "setGlassEffectHighInnerStrokeLight",
        "setGlassEffectTimelineEnable", "setGlassEffectTimelineEnableDelayed",
        "setMaterialCustomized", "setMaterial", "setMaterialMaskFusion",
        "setMaterialBlurRadius", "setGlassEffectCustomized", "setMaterialScale",
        "setGlassEffectLensRefraction", "setGlassEffectDispersion"
    )
}
