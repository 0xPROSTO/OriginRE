package zrx.zeroxware

import android.app.UiModeManager
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.graphics.PathParser
import com.materialkolor.dynamiccolor.ColorSpec
import com.materialkolor.dynamiccolor.MaterialDynamicColors
import com.materialkolor.hct.Hct
import com.materialkolor.scheme.DynamicScheme
import com.materialkolor.scheme.SchemeContent
import com.materialkolor.scheme.SchemeExpressive
import com.materialkolor.scheme.SchemeFruitSalad
import com.materialkolor.scheme.SchemeMonochrome
import com.materialkolor.scheme.SchemeNeutral
import com.materialkolor.scheme.SchemeVibrant
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * OxygenOS 16's Flux icons (the launcher's icon panel: style Flux, colour "Match wallpaper
 * colour", shape and icon size), as OnePlus System Launcher 16.6 draws them (`com.oplus.uxicon`):
 *
 * - Colours: the wallpaper's primary colour seeds a Material 3 scheme (2021 spec) of one of six
 *   variants, in the panel's order Content, Vibrant, Neutral, Expressive, Monochrome, Fruit salad,
 *   light or dark with the system and at its contrast. The plate is `secondaryContainer`, the
 *   glyph `primary` (`Material3ColorManager.getColorGroup`: iconColorBackground, iconColorPrimary).
 * - Apps OnePlus drew itself (its firmware's `uxicons`, [FluxArt]): that art in the glyph colour
 *   on the plate. vivo's own apps take the art of their OnePlus counterparts.
 * - Apps with a monochrome layer: the layer in the glyph colour on the plate; the visible icon
 *   shows the middle 3/4 of the 108dp layer (`InsetDrawable(mono, -extraInset)` on a plate of the
 *   icon's size). vivo's apps without OnePlus art take ZeroXWare's stand-in glyphs.
 * - Apps without one: the icon itself, filled into the shape, turned into the glyph colour by its
 *   lightness (`handleCustomIconTheme`: light parts in dark mode, dark parts in light mode),
 *   over the plate.
 * - Shape (`getMaskByConfig`, 150 x 150): a rounded square with OnePlus's smooth corners (radius
 *   25..75, 75 a circle) or one of its designed shapes. Size: OnePlus's icon size 40..60 (56 its
 *   default), taken here as a share of vivo's plate at 56.
 */
internal object FluxIcons {
    const val SETTING = "zeroxware_flux_icons"
    const val SETTING_COLOR = "zeroxware_flux_color"
    const val SETTING_SHAPE = "zeroxware_flux_shape"
    const val SETTING_RADIUS = "zeroxware_flux_radius"
    const val SETTING_SIZE = "zeroxware_flux_size"

    const val SHAPE_ROUND = "round"
    const val SHAPE_SQUARE = "square"
    const val SHAPE_OCTAGON = "octagon"
    const val SHAPE_LEAF = "leaf"
    const val SHAPE_STICKER = "sticker"
    const val SHAPE_PECULIAR = "peculiar"
    /** OnePlus's default: icon shape 0 with the radius at its default 25, a rounded square. */
    const val SHAPE_DEFAULT = SHAPE_SQUARE
    /** The shapes in the order of OnePlus's panel. */
    val SHAPES = listOf(SHAPE_ROUND, SHAPE_SQUARE, SHAPE_OCTAGON, SHAPE_LEAF, SHAPE_STICKER, SHAPE_PECULIAR)

    const val SIZE_DEFAULT = 56
    /** A foreground whose inks spread this much is drawn in tones ([drawTonal]), a flatter one from its monochrome layer. */
    private const val TONAL_SPREAD = 0.15f
    /** A foreground covering this much of the shape is a picture with its own background, not a logo. */
    private const val FULL_COVER = 0.85f
    val SIZES = 40..60
    /** Bigger, the shape is long past the edges of the icon's bitmap. */
    val SIZES_TYPED = 10..200
    /** OnePlus's corner range (`UXIconConfigUtils`: min 25, default 25, max 75 = circle). */
    const val RADIUS_DEFAULT = 25
    val RADII = 25..75
    /** 75 is a circle already: there is nothing past it. */
    val RADII_TYPED = 0..75

    /** The six colour variants of the panel, in its order (`MonoIconColorHelper.MATERIAL_STYLE`). */
    const val COLOR_COUNT = 6

    private const val BASE = 150f
    /** Share of the 108dp monochrome layer the icon shows: `InsetDrawable(mono, -1/6)` on the plate. */
    private const val LAYER_SHOWN = 0.75f
    /** A square plate wider than this (dp) is a 2×2 icon and takes OnePlus's `_2x2` art. */
    private const val BIG_PLATE_DP = 100f
    /** The rounded corners of icons over two cells (`MorphIconUtils.SPAN_*_MASK_PATH`: 32 of 108). */
    private const val SPAN_RADIUS = 32f / 108f

    /** Plate and glyph colour for [style] in light or [dark] mode. */
    fun colors(context: Context, style: Int, dark: Boolean): Pair<Int, Int> {
        val seed = seed(context)
        val contrast = contrast(context)
        val key = Triple(seed, style.coerceIn(0, COLOR_COUNT - 1), dark) to contrast
        synchronized(cache) { cache[key]?.let { return it } }
        val hct = Hct.fromInt(seed)
        val spec = ColorSpec.SpecVersion.SPEC_2021
        val phone = DynamicScheme.Platform.PHONE
        val scheme: DynamicScheme = when (key.first.second) {
            0 -> SchemeContent(hct, dark, contrast, spec, phone)
            1 -> SchemeVibrant(hct, dark, contrast, spec, phone)
            2 -> SchemeNeutral(hct, dark, contrast, spec, phone)
            3 -> SchemeExpressive(hct, dark, contrast, spec, phone)
            4 -> SchemeMonochrome(hct, dark, contrast, spec, phone)
            else -> SchemeFruitSalad(hct, dark, contrast, spec, phone)
        }
        val roles = MaterialDynamicColors()
        val result = IconArt.opaque(roles.secondaryContainer().getArgb(scheme)) to IconArt.opaque(roles.primary().getArgb(scheme))
        synchronized(cache) { cache[key] = result }
        return result
    }

    private val cache = HashMap<Pair<Triple<Int, Int, Boolean>, Double>, Pair<Int, Int>>()

    /** The wallpaper's primary colour, kept until the wallpaper's colours change. */
    @Volatile private var seedColor: Int? = null
    private var listening = false

    /** Told when the wallpaper's primary colour changed (the launcher rebuilds its icons). */
    @Volatile var onSeedChanged: ((Context) -> Unit)? = null

    /** Changes with the wallpaper's colours: part of a cached icon's key. */
    fun seed(context: Context): Int {
        seedColor?.let { return it }
        val app = context.applicationContext ?: context
        val manager = WallpaperManager.getInstance(app)
        if (!listening) {
            listening = true
            runCatching {
                manager.addOnColorsChangedListener({ colors, which ->
                    if (which and WallpaperManager.FLAG_SYSTEM == 0) return@addOnColorsChangedListener
                    val before = seedColor
                    seedColor = null
                    val now = colors?.primaryColor?.toArgb()
                    if (before != null && now != null && now != before) onSeedChanged?.invoke(app)
                }, Handler(Looper.getMainLooper()))
            }
        }
        val color = runCatching { manager.getWallpaperColors(WallpaperManager.FLAG_SYSTEM)?.primaryColor?.toArgb() }.getOrNull()
            ?: runCatching { app.getColor(android.R.color.system_accent1_500) }.getOrDefault(FALLBACK_SEED)
        seedColor = color
        return color
    }

    private const val FALLBACK_SEED = 0xFF4285F4.toInt()

    private fun contrast(context: Context): Double = if (Build.VERSION.SDK_INT >= 34) {
        runCatching { context.getSystemService(UiModeManager::class.java).contrast.toDouble() }.getOrDefault(0.0)
    } else 0.0

    /** The shape in OnePlus's 150 x 150 space. */
    fun shape(kind: String, radius: Int): Path = when (kind) {
        SHAPE_OCTAGON -> PathParser.createPathFromPathData(OCTAGON)
        SHAPE_LEAF -> PathParser.createPathFromPathData(LEAF)
        SHAPE_STICKER -> PathParser.createPathFromPathData(STICKER)
        SHAPE_PECULIAR -> PathParser.createPathFromPathData(PECULIAR)
        SHAPE_SQUARE -> if (radius >= 75) PathParser.createPathFromPathData(CIRCLE) else smoothRect(BASE, BASE, radius.coerceIn(RADII_TYPED).toFloat())
        else -> PathParser.createPathFromPathData(CIRCLE)
    }

    /**
     * OnePlus's rounded rectangle with continuous corners (`UxRoundRectUtil`, used where the
     * framework's `OplusPath.addSmoothRoundRect` is missing), [radius] in the 150 space.
     */
    fun smoothRect(width: Float, height: Float, radius: Float): Path {
        val r = max(0f, radius)
        val halfW = width / 2f
        val halfH = height / 2f
        val ratio = r / min(halfW, halfH)
        val tighten = if (ratio > 0.5f) 1f - min(1f, (ratio - 0.5f) / 0.4f) * 0.13877845f else 1f
        val loosen = if (ratio > 0.6f) 1f + min(1f, (ratio - 0.6f) / 0.3f) * 0.042454004f else 1f
        val k = r / 100f
        val reach = k * 128.19f * tighten
        val handle = k * 83.62f * loosen
        val a = k * 67.45f; val b = k * 4.64f; val c = k * 51.16f; val d = k * 13.36f; val e = k * 34.86f; val f = k * 22.07f
        return Path().apply {
            moveTo(halfW, 0f)
            // top right
            lineTo(max(halfW, width - reach), 0f)
            cubicTo(width - handle, 0f, width - a, b, width - c, d)
            cubicTo(width - e, f, width - f, e, width - d, c)
            cubicTo(width - b, a, width, handle, width, min(halfH, reach))
            // bottom right
            lineTo(width, max(halfH, height - reach))
            cubicTo(width, height - handle, width - b, height - a, width - d, height - c)
            cubicTo(width - f, height - e, width - e, height - f, width - c, height - d)
            cubicTo(width - a, height - b, width - handle, height, max(halfW, width - reach), height)
            // bottom left
            lineTo(min(halfW, reach), height)
            cubicTo(handle, height, a, height - b, c, height - d)
            cubicTo(e, height - f, f, height - e, d, height - c)
            cubicTo(b, height - a, 0f, height - handle, 0f, max(halfH, height - reach))
            // top left
            lineTo(0f, min(halfH, reach))
            cubicTo(0f, handle, b, a, d, c)
            cubicTo(f, e, e, f, c, d)
            cubicTo(a, b, handle, 0f, min(halfW, reach), 0f)
            close()
        }
    }

    /** The options a Flux icon depends on, read from [options] (`OriginOs7IconHook.IconOptions`). */
    class Look(val style: Int, val shape: String, val radius: Int, val size: Int) {
        companion object {
            fun of(options: Map<String, String?>) = Look(
                options[SETTING_COLOR]?.toIntOrNull()?.coerceIn(0, COLOR_COUNT - 1) ?: 0,
                options[SETTING_SHAPE]?.takeIf { it.isNotEmpty() } ?: SHAPE_DEFAULT,
                options[SETTING_RADIUS]?.toFloatOrNull()?.toInt()?.coerceIn(RADII_TYPED) ?: RADIUS_DEFAULT,
                options[SETTING_SIZE]?.toFloatOrNull()?.toInt()?.coerceIn(SIZES_TYPED) ?: SIZE_DEFAULT,
            )
        }
    }

    /**
     * The Flux icon over vivo's [original] bitmap, at its size: the shape stands where vivo's
     * plate stands, [look]'s size to vivo's as OnePlus's size to its default. [glyphKey] names
     * vivo's own apps for their stand-in glyphs ([SystemGlyphs]).
     */
    fun render(context: Context, original: Bitmap, component: ComponentName, glyphKey: String?, look: Look): Bitmap? = runCatching {
        val width = original.width
        val height = original.height
        if (width <= 0 || height <= 0) return null
        val plate = ThemedIcons.plateBounds(original) ?: Rect(0, 0, width, height).apply { inset((width * 0.08f).toInt(), (height * 0.08f).toInt()) }
        val dark = ThemedIconColors.isDark(context)
        val (plateColor, glyphColor) = colors(context, look.style, dark)
        // A square plate (a 1×1 icon, or a 2×2 one whose bitmap also holds room beside it) takes
        // the shape; a wide one keeps a rounded rect.
        val square = abs(plate.width() - plate.height()) * 25 <= max(plate.width(), plate.height())
        val grow = look.size / SIZE_DEFAULT.toFloat()
        // The shape's box: square icons a square of vivo's plate side, wider ones vivo's plate.
        val boxW = (if (square) max(plate.width(), plate.height()) else plate.width()) * grow
        val boxH = (if (square) max(plate.width(), plate.height()) else plate.height()) * grow
        val box = RectF(plate.exactCenterX() - boxW / 2f, plate.exactCenterY() - boxH / 2f, plate.exactCenterX() + boxW / 2f, plate.exactCenterY() + boxH / 2f)
        val outline = if (square) {
            shape(look.shape, if (look.shape == SHAPE_ROUND) 75 else look.radius).apply {
                transform(Matrix().apply { setScale(boxW / BASE, boxH / BASE); postTranslate(box.left, box.top) })
            }
        } else {
            Path().apply { val r = min(boxW, boxH) * SPAN_RADIUS; addRoundRect(box, r, r, Path.Direction.CW) }
        }
        val mask = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(mask).drawPath(outline, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK })

        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val layer = canvas.saveLayer(null, null)
        canvas.drawColor(plateColor)
        drawGlyph(context, canvas, component, glyphKey, span(context, plate), box, glyphColor, original, plate, true)
        canvas.drawBitmap(mask, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) })
        canvas.restoreToCount(layer)
        mask.recycle()
        result
    }.onFailure { HookDiagnostics.event("FluxIcons", "CALLBACK_ERROR", "render ${component.flattenToShortString()}", it) }.getOrNull()

    /** How a glass icon's Flux glyph is drawn, and how far across its longer side it reaches of the themed glyph's square. */
    enum class GlassStyle(val share: Float) {
        /** In flat tones of white. */
        FLUX(0.56f),
        /**
         * As iOS 26's clear icons wear their logos ([iosFinish]): larger (Gmail's M is 0.68 of
         * the icon, Spotify's disc 0.79), lighter tones, white at the top fading to the foot.
         */
        IOS(0.7f);

        companion object {
            /** The style of [ThemedIcons.SETTING_GLASS_GLYPH]'s [value]; null for the themed glyph. */
            fun of(value: Int): GlassStyle? = when (value) {
                1 -> FLUX
                2 -> IOS
                else -> null
            }
        }
    }
    /** A glyph's pixels this opaque count to its size; fainter ones are a tone at its edge. */
    private const val GLYPH_ALPHA = 48
    /**
     * The opacity at the foot of an iOS glyph, white at its top. Apple's own fade to about 0.3
     * (Messages, FaceTime), YouTube's, Gemini's and Spotify's to 0.7, Messenger's and Gmail's not.
     */
    private const val IOS_FOOT = 0.6f
    /** The light rim inside an iOS glyph's edge: its width, of the glyph's square, and opacity. */
    private const val IOS_RIM = 0.012f
    private const val IOS_RIM_ALPHA = 0.5f
    /** vivo draws the hands of its clock and the date of its calendar over their icons: OnePlus's art has its own. */
    private val LIVE_ICONS = setOf("com.android.BBKClock", "com.bbk.calendar")

    /**
     * The Flux glyph ([drawGlyph]) of a glass icon, in [glyphColor] on a [width] x [height]
     * picture: OnePlus's 1×1 art whatever the plate (its 2×2 and wide art fill their plates as
     * pictures), and every glyph the same size, which the art, monochrome layers and logos in tones
     * are not, each with margins of its own: drawn once in the themed glyph's square of [side]
     * about [centerX], [centerY], measured, and drawn again with its visible part [style]'s share
     * of [side] across and centred. Null for vivo's live icons ([LIVE_ICONS]) and for an app with
     * no glyph but a picture (a block of white once recoloured): the themed glyph makes better
     * ones up.
     */
    fun glassGlyph(
        context: Context, component: ComponentName, glyphKey: String?, width: Int, height: Int,
        centerX: Float, centerY: Float, side: Float, glyphColor: Int, original: Bitmap, plate: Rect, style: GlassStyle
    ): Bitmap? {
        if (component.packageName in LIVE_ICONS) return null
        val picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val box = RectF(centerX - side / 2f, centerY - side / 2f, centerX + side / 2f, centerY + side / 2f)
        if (!drawGlyph(context, Canvas(picture), component, glyphKey, FluxArt.Span.ONE, box, glyphColor, original, plate, false)) {
            picture.recycle()
            return null
        }
        val seen = IconArt.box(IconArt.pixelsOf(picture), width, GLYPH_ALPHA)?.rect ?: return picture
        // Everything a glyph draws grows with its box: the art, the layers, the picture in tones.
        val k = side * style.share / max(seen.width(), seen.height())
        val left = centerX - k * (seen.exactCenterX() - box.left)
        val top = centerY - k * (seen.exactCenterY() - box.top)
        picture.eraseColor(Color.TRANSPARENT)
        drawGlyph(context, Canvas(picture), component, glyphKey, FluxArt.Span.ONE, RectF(left, top, left + k * side, top + k * side), glyphColor, original, plate, false)
        if (style == GlassStyle.IOS) iosFinish(picture, side, glyphColor)
        return picture
    }

    /**
     * A glyph in tones of [glyphColor] on [picture] made iOS's clear one, as measured on iOS 26
     * screenshots: its tones lifted (square root: the faintest of Gmail's colours, 0.4, comes out
     * 0.64, as iOS keeps a logo's folds light), full at the glyph's top fading to [IOS_FOOT] at its
     * foot, and a light rim [IOS_RIM] of [side] wide inside its edge and round its holes, where the
     * glass glyph catches the light; it shows where the glyph has faded.
     */
    private fun iosFinish(picture: Bitmap, side: Float, glyphColor: Int) {
        val w = picture.width
        val h = picture.height
        val pixels = IntArray(w * h)
        picture.getPixels(pixels, 0, w, 0, 0, w, h)
        var top = -1
        var foot = -1
        for (y in 0 until h) {
            for (x in 0 until w) if (pixels[y * w + x] ushr 24 >= GLYPH_ALPHA) {
                if (top < 0) top = y
                foot = y
                break
            }
        }
        if (top < 0) return
        // The glyph's shape, its faint tones whole too, and that shape worn down by the rim.
        val shape = FloatArray(w * h) { min(1f, (pixels[it] ushr 24) / 255f * 4f) }
        val inner = erode(shape, w, h, max(1, (side * IOS_RIM).roundToInt()))
        val colour = glyphColor and 0xFFFFFF
        val height = max(1, foot - top).toFloat()
        for (i in pixels.indices) {
            if (shape[i] <= 0f) continue
            val fade = 1f - (1f - IOS_FOOT) * ((i / w - top) / height).coerceIn(0f, 1f)
            val fill = sqrt((pixels[i] ushr 24) / 255f) * fade
            val rim = (shape[i] - inner[i]).coerceAtLeast(0f) * IOS_RIM_ALPHA
            val alpha = fill + rim * (1f - fill)
            pixels[i] = ((alpha * 255f).roundToInt().coerceIn(0, 255) shl 24) or colour
        }
        picture.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    /** [shape] (0..1 a pixel, [w] x [h]) worn down by [r] pixels: the least of each square around a pixel. */
    private fun erode(shape: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val rows = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            if (shape[y * w + x] <= 0f) continue
            var least = 1f
            for (dx in -r..r) least = min(least, if (x + dx in 0 until w) shape[y * w + x + dx] else 0f)
            rows[y * w + x] = least
        }
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            if (rows[y * w + x] <= 0f) continue
            var least = 1f
            for (dy in -r..r) least = min(least, if (y + dy in 0 until h) rows[(y + dy) * w + x] else 0f)
            out[y * w + x] = least
        }
        return out
    }

    /** Which of OnePlus's art suits vivo's [plate]: a wide or a tall one, a 2×2 one, or a 1×1 one. */
    fun span(context: Context, plate: Rect): FluxArt.Span {
        val square = abs(plate.width() - plate.height()) * 25 <= max(plate.width(), plate.height())
        return when {
            !square -> if (plate.width() > plate.height()) FluxArt.Span.WIDE else FluxArt.Span.TALL
            plate.width() / context.resources.displayMetrics.density > BIG_PLATE_DP -> FluxArt.Span.BIG
            else -> FluxArt.Span.ONE
        }
    }

    /**
     * The glyph of a Flux icon, in [glyphColor] over [box] (the shape's box, the 72 dp an icon
     * shows of its 108 dp layers), for this look and for glass icons with Flux glyphs. OnePlus's
     * own art from its firmware first ([FluxArt], [span]): its apps and the third-party ones it
     * drew (Chrome, Play, Maps), many-coloured logos in a few tones of the glyph colour. Without
     * it: a foreground of several colours or a gradient in tones of its ink, the monochrome layer,
     * a one-colour foreground's silhouette, or else the picture recoloured (its adaptive layers,
     * else [plate] of vivo's [original]). Without [pictures] neither that nor OnePlus's art that is
     * a picture over the whole icon ([FluxArt.edgeToEdge]): false then, when nothing is left to
     * draw. [glyphKey] names vivo's own apps ([SystemGlyphs]).
     */
    fun drawGlyph(
        context: Context, canvas: Canvas, component: ComponentName, glyphKey: String?, span: FluxArt.Span,
        box: RectF, glyphColor: Int, original: Bitmap, plate: Rect, pictures: Boolean
    ): Boolean {
        val art = FluxArt.of(context, glyphKey, component.packageName, span)?.takeIf { pictures || !FluxArt.edgeToEdge(it) }
        val twin = if (art == null) SystemGlyphs.googleTwin(context, glyphKey) else null
        val standIn = if (art == null && twin == null) SystemGlyphs.glyph(context, glyphKey) else null
        val raw = if (art == null) twin ?: ThemedIcons.rawActivityIcon(context, component) else null
        val monochrome: Drawable? = standIn ?: if (Build.VERSION.SDK_INT >= 33) (raw as? AdaptiveIconDrawable)?.monochrome else null
        val foreground = if (standIn == null) (raw as? AdaptiveIconDrawable)?.foreground else null
        val ink = foreground?.let(::inks)
        val side = min(box.width(), box.height())
        fun flat(drawable: Drawable) {
            val glyph = drawable.mutate()
            glyph.colorFilter = PorterDuffColorFilter(glyphColor, PorterDuff.Mode.SRC_IN)
            val layer = side / LAYER_SHOWN
            glyph.setBounds(
                (box.centerX() - layer / 2f).roundToInt(), (box.centerY() - layer / 2f).roundToInt(),
                (box.centerX() + layer / 2f).roundToInt(), (box.centerY() + layer / 2f).roundToInt()
            )
            glyph.draw(canvas)
        }
        when {
            art != null -> drawArt(canvas, art, box, glyphColor)
            foreground != null && ink != null && ink.high - ink.low >= TONAL_SPREAD -> drawTonal(canvas, foreground, box, glyphColor, ink.high)
            monochrome != null -> flat(monochrome)
            // One colour on its own (a white logo on the app's colour): its silhouette, as a monochrome layer.
            foreground != null && ink != null && ink.cover < FULL_COVER -> flat(foreground)
            !pictures -> return false
            else -> drawRecoloured(canvas, original, plate, raw as? AdaptiveIconDrawable, box, glyphColor)
        }
        return true
    }

    /**
     * OnePlus's firmware [art] in the glyph colour, its opacities kept as tones, as
     * `UxMorphAdaptiveIconDrawable.computeForegroundLayerScaleCenterInside` lays a monochrome
     * picture: over the whole [box], or, square art on a tall or wide icon, across its short side.
     */
    private fun drawArt(canvas: Canvas, art: Bitmap, box: RectF, glyphColor: Int) {
        val squareArt = abs(art.width.toFloat() / art.height - 1f) < 0.1f
        val scale = when {
            !squareArt || abs(box.width() - box.height()) * 25 <= max(box.width(), box.height()) ->
                max(box.width() / art.width, box.height() / art.height)
            box.width() < box.height() -> box.width() / art.width
            else -> box.height() / art.height
        }
        val w = art.width * scale / 2f
        val h = art.height * scale / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = PorterDuffColorFilter(glyphColor, PorterDuff.Mode.SRC_IN)
        }
        canvas.drawBitmap(art, null, RectF(box.centerX() - w, box.centerY() - h, box.centerX() + w, box.centerY() + h), paint)
    }

    /** A foreground's ink (its darkness, 1 - lightness): its 5th and 95th percentile over its solid pixels, and how much of the shape they cover. */
    private class Ink(val low: Float, val high: Float, val cover: Float)

    /** The [Ink] of the [foreground]'s visible part, or null when it has hardly any solid pixels. */
    private fun inks(foreground: Drawable): Ink? {
        val side = 108
        val probe = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        try {
            foreground.setBounds(0, 0, side, side)
            foreground.draw(Canvas(probe))
            val pixels = IntArray(side * side)
            probe.getPixels(pixels, 0, side, 0, 0, side, side)
            val values = ArrayList<Float>()
            // Only the 72 of 108 the shape shows.
            for (y in 18 until 90) for (x in 18 until 90) {
                val pixel = pixels[y * side + x]
                if (Color.alpha(pixel) < 160) continue
                values += 1f - (0.299f * Color.red(pixel) + 0.587f * Color.green(pixel) + 0.114f * Color.blue(pixel)) / 255f
            }
            if (values.size < 24) return null
            val cover = values.size / (72f * 72f)
            values.sort()
            return Ink(values[(values.size * 0.05f).toInt()], values[((values.size - 1) * 0.95f).toInt()], cover)
        } finally {
            probe.recycle()
        }
    }

    /**
     * A many-coloured [foreground] in tones of the glyph colour, as OnePlus's art draws such logos:
     * full bleed as a monochrome layer, every pixel the glyph colour with its ink as opacity,
     * stretched so that the strongest ([high]) is full; white is paper, the plate shows through.
     * Kept to the foreground's own coverage.
     */
    private fun drawTonal(canvas: Canvas, foreground: Drawable, box: RectF, glyphColor: Int, high: Float) {
        val picture = Bitmap.createBitmap(canvas.width, canvas.height, Bitmap.Config.ARGB_8888)
        val extraX = box.width() / 4f
        val extraY = box.height() / 4f
        foreground.setBounds((box.left - extraX).roundToInt(), (box.top - extraY).roundToInt(), (box.right + extraX).roundToInt(), (box.bottom + extraY).roundToInt())
        foreground.draw(Canvas(picture))
        // opacity = (1 - lum) / high, lum = (.299 R + .587 G + .114 B) / 255.
        val k = 1f / max(high, 0.05f)
        val recolour = ColorMatrix(floatArrayOf(
            0f, 0f, 0f, 0f, Color.red(glyphColor).toFloat(),
            0f, 0f, 0f, 0f, Color.green(glyphColor).toFloat(),
            0f, 0f, 0f, 0f, Color.blue(glyphColor).toFloat(),
            -k * 0.299f, -k * 0.587f, -k * 0.114f, 0f, 255f * k,
        ))
        val tinted = canvas.saveLayer(null, null)
        canvas.drawBitmap(picture, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(recolour) })
        canvas.drawBitmap(picture, 0f, 0f, Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) })
        canvas.restoreToCount(tinted)
        picture.recycle()
    }

    /**
     * An icon with neither a monochrome layer nor a foreground of its own (`handleCustomIconTheme`):
     * the app's picture filling the shape (its adaptive layers full bleed, else vivo's plate),
     * every pixel in the glyph colour with its darkness as opacity, kept to the picture's own
     * coverage. OnePlus takes the lightness in dark mode, and a white icon then came out a plate
     * of the glyph colour among the dark ones: the darkness in both modes, as its art draws them.
     */
    private fun drawRecoloured(canvas: Canvas, original: Bitmap, plate: Rect, adaptive: AdaptiveIconDrawable?, box: RectF, glyphColor: Int) {
        val picture = Bitmap.createBitmap(canvas.width, canvas.height, Bitmap.Config.ARGB_8888)
        val art = Canvas(picture)
        if (adaptive != null && (adaptive.background != null || adaptive.foreground != null)) {
            // The 72dp visible part of the 108dp layers fills the shape.
            val extraX = box.width() / 4f
            val extraY = box.height() / 4f
            val bounds = Rect((box.left - extraX).roundToInt(), (box.top - extraY).roundToInt(), (box.right + extraX).roundToInt(), (box.bottom + extraY).roundToInt())
            adaptive.background?.let { it.bounds = bounds; it.draw(art) }
            adaptive.foreground?.let { it.bounds = bounds; it.draw(art) }
        } else {
            art.drawBitmap(original, plate, box, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        }
        val r = Color.red(glyphColor).toFloat()
        val g = Color.green(glyphColor).toFloat()
        val b = Color.blue(glyphColor).toFloat()
        val lightness = floatArrayOf(-0.299f, -0.587f, -0.114f, 0f, 255f)
        val recolour = ColorMatrix(floatArrayOf(
            0f, 0f, 0f, 0f, r,
            0f, 0f, 0f, 0f, g,
            0f, 0f, 0f, 0f, b,
        ) + lightness)
        val tinted = canvas.saveLayer(null, null)
        canvas.drawBitmap(picture, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(recolour) })
        // `clipDrawableWithMask`: only where the picture itself is.
        canvas.drawBitmap(picture, 0f, 0f, Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) })
        canvas.restoreToCount(tinted)
        picture.recycle()
    }

    // OnePlus System Launcher 16.6 strings ux_icon_mask_*, 150 x 150.
    private const val CIRCLE = "M75,0 C116.421356,-7.6089797e-15 150,33.5786438 150,75 C150,116.421356 116.421356,150 75,150 C33.5786438,150 5.07265313e-15,116.421356 0,75 C-5.07265313e-15,33.5786438 33.5786438,7.6089797e-15 75,0 Z"
    private const val OCTAGON = "M46.3603897,0 L103.63961,0 C111.596105,0 119.226722,3.16070521 124.852814,8.78679656 L141.213203,25.1471863 C146.839295,30.7732776 150,38.403895 150,46.3603897 L150,103.63961 C150,111.596105 146.839295,119.226722 141.213203,124.852814 L124.852814,141.213203 C119.226722,146.839295 111.596105,150 103.63961,150 L46.3603897,150 C38.403895,150 30.7732776,146.839295 25.1471863,141.213203 L8.78679656,124.852814 C3.16070521,119.226722 0,111.596105 0,103.63961 L0,46.3603897 C0,38.403895 3.16070521,30.7732776 8.78679656,25.1471863 L25.1471863,8.78679656 C30.7732776,3.16070521 38.403895,0 46.3603897,0 Z"
    private const val LEAF = "M17.9471964,-7.25088215e-16 L87.2699042,2.33848066e-15 C107.917432,-1.4544086e-15 116.272994,2.32064028 124.421143,6.67831759 C132.569291,11.0359949 138.964005,17.4307093 143.321682,25.5788574 C147.67936,33.7270056 150,42.0825683 150,62.7300958 L150,132.052804 C150,138.293435 149.350221,140.556438 148.130071,142.83792 C146.909921,145.119401 145.119401,146.909921 142.83792,148.130071 C140.556438,149.350221 138.293435,150 132.052804,150 L62.7300958,150 C42.0825683,150 33.7270056,147.67936 25.5788574,143.321682 C17.4307093,138.964005 11.0359949,132.569291 6.67831759,124.421143 C2.32064028,116.272994 9.69605733e-16,107.917432 -1.5589871e-15,87.2699042 L4.83392144e-16,17.9471964 C-2.80864756e-16,11.7065652 0.649779278,9.44356156 1.86992893,7.16208008 C3.09007857,4.88059859 4.88059859,3.09007857 7.16208008,1.86992893 C9.44356156,0.649779278 11.7065652,4.21297134e-16 17.9471964,-7.25088215e-16 Z"
    private const val PECULIAR = "M150,75 C150,125 125,150 75,150 C25,150 0,125 0,75 C0,25 25,0 75,0 C125,0 150,25 150,75 Z"
    private const val STICKER = "M0.018876876,75.0431218 L0.0381324632,66.963451 L0.275321394,56.430058 L0.672137474,48.8189936 L1.2285807,42.6786009 L1.94815387,37.4724527 L2.83185778,32.9353375 L3.88369561,28.9141334 L5.10767056,25.3122635 L6.5087866,22.063675 L8.09354893,19.1228317 L9.86946352,16.4557066 L11.8465383,14.0367792 L14.036783,11.846534 L16.4557097,9.86945869 L19.1228342,8.09354365 L22.0636767,6.50878091 L25.3122643,5.10766451 L28.9141334,3.88368925 L32.9353364,2.83185115 L37.4724504,1.94814702 L42.6785973,1.22857366 L48.8189884,0.672130291 L56.4300509,0.275314109 C60.7770993,0.154151336 64.2882294,0.0750883393 66.9634412,0.0381251177 C69.638653,0.00116189603 72.3142453,-0.00525663468 74.990218,0.0188695255 L83.0742742,0.0381251177 L93.6076644,0.275314109 L101.218727,0.672130291 L107.359118,1.22857366 L112.564765,1.94814702 L117.102379,2.83185115 L121.123582,3.88368925 L124.725451,5.10766451 L127.974039,6.50878091 L130.914881,8.09354365 L133.582006,9.86945869 L136.000932,11.846534 L138.191177,14.0367792 L140.168252,16.4557066 L141.944166,19.1228317 L143.528929,22.063675 L144.930045,25.3122635 L146.15402,28.9141334 L147.205858,32.9353375 L148.089561,37.4724527 L148.809135,42.6786009 L149.365578,48.8189936 L149.762394,56.430058 L149.999583,66.963451 L150.018877,75.0028116 L149.999583,83.0742881 L149.762394,93.607681 L149.365578,101.218745 L148.809135,107.359138 L148.089561,112.565286 L147.205858,117.102402 L146.15402,121.123606 L144.930045,124.725476 L143.528929,127.974064 L141.944166,130.914907 L140.168252,133.582032 L138.191177,136.00096 L136.000932,138.191205 L133.582006,140.16828 L130.914881,141.944195 L127.974039,143.528958 L124.725451,144.930075 L121.123582,146.15405 L117.102379,147.205888 L112.565265,148.089592 L107.359118,148.809165 L101.218727,149.365609 L93.6076644,149.762425 L83.0742742,149.999614 L75.0372602,150.01887 L66.9634412,149.999614 L56.4300509,149.762425 L48.8189884,149.365609 L42.6785973,148.809165 L37.4724504,148.089592 L32.9353364,147.205888 L28.9141334,146.15405 L25.3122643,144.930075 L22.0636767,143.528958 L19.1228342,141.944195 L16.4557097,140.16828 L14.036783,138.191205 L11.8465383,136.00096 L9.86946352,133.582032 L8.09354893,130.914907 L6.5087866,127.974064 L5.10767056,124.725476 L3.88369561,121.123606 L2.83185778,117.102402 L1.94815387,112.565286 L1.2285807,107.359138 L0.672137474,101.218745 L0.275321394,93.607681 L0.0381324632,83.0742881 L0.018876876,75.0431218 Z"
}
