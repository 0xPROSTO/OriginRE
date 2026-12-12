package zrx.zeroxware.icons

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import zrx.zeroxware.app.FeatureCatalog
import zrx.zeroxware.app.dark
import zrx.zeroxware.app.inset
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.glass.GlassIconMaterial

/**
 * Themed launcher icons: a monochrome glyph on a coloured plate (Material You style) or on a
 * clear glass plate. Colours come from [ThemedIconColors], stand-in glyphs for vivo's own apps
 * from [SystemGlyphs], made-up monochrome layers from [GlyphMask].
 */
object ThemedIcons {
    /** Legacy icons are wrapped as the foreground of an adaptive icon with this inset. */
    private const val LEGACY_INSET = 0.18f
    /** The glyph's size, percent; past the second only its middle is left on the plate. */
    val SCALES = 65..118
    val SCALES_TYPED = 10..300

    private fun asAdaptive(icon: Drawable, backdrop: Int): AdaptiveIconDrawable =
        icon as? AdaptiveIconDrawable ?: AdaptiveIconDrawable(ColorDrawable(backdrop), InsetDrawable(icon, LEGACY_INSET))

    private fun solidFilter(color: Int) = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN)

    /** Monochrome layer for [icon]: [preferred] when given, else the icon's own (API 33+), else made up when [makeUp]. */
    private fun glyphOf(icon: AdaptiveIconDrawable, size: Int, preferred: Drawable?, makeUp: Boolean): Drawable? =
        preferred ?: (if (Build.VERSION.SDK_INT >= 33) icon.monochrome else null) ?: if (makeUp) GlyphMask.of(icon, size) else null

    /**
     * The glyph laid on a plate in the framework's icon shape, the layout of a plain themed icon:
     * the glyph spans the whole 108dp layer of a [size] icon, times [scale].
     */
    private fun drawOnShape(canvas: Canvas, shape: AdaptiveIconDrawable, glyph: Drawable, size: Int, plateColor: Int, scale: Float) {
        val saved = canvas.save()
        shape.iconMask?.let(canvas::clipPath)
        canvas.drawColor(plateColor)
        drawGlyph(canvas, glyph, size, scale)
        canvas.restoreToCount(saved)
    }

    private fun drawGlyph(canvas: Canvas, glyph: Drawable, size: Int, scale: Float) {
        val span = size * (1f + 2f * AdaptiveIconDrawable.getExtraInsetFraction()) * scale.coerceIn(SCALES_TYPED.first / 100f, SCALES_TYPED.last / 100f)
        val start = ((size - span) / 2f).roundToInt()
        glyph.setBounds(start, start, start + span.roundToInt(), start + span.roundToInt())
        glyph.draw(canvas)
    }

    /**
     * Themed icon for the launcher at [targetSize] x [targetHeight]. [drawable] is what the
     * launcher shows; the app's own resource ([component]) is preferred since it still has its
     * adaptive layers. With [shape] (vivo's bitmap) the plate takes vivo's silhouette, so the icon
     * lines up with the grid, folder previews and launch animations. Null when the icon cannot be
     * themed and [forceMonet] is off. [forceGlass] lays it on glass whatever the themed glass
     * setting says (notifications have a glass switch of their own).
     */
    fun renderAospThemedLive(
        context: Context,
        drawable: Drawable,
        packageName: String?,
        targetSize: Int,
        forceMonet: Boolean,
        scale: Float,
        shape: Bitmap? = null,
        component: ComponentName? = null,
        targetHeight: Int = targetSize,
        forceGlass: Boolean = false
    ): Bitmap? = runCatching {
        // Icons over 1x2, 2x1 or 2x2 cells get a plate of that shape; the glyph keeps a square
        // of the shorter side.
        val width = targetSize.takeIf { it > 0 } ?: 192
        val height = targetHeight.takeIf { it > 0 } ?: width
        val size = min(width, height)
        val twin = SystemGlyphs.googleTwin(context, packageName)
        val standIn = if (twin == null) SystemGlyphs.glyph(context, packageName) else null
        // vivo's bitmap is flattened onto its plate already; the app's resource is not.
        val source = twin ?: component?.let { rawActivityIcon(context, it) } ?: drawable
        if (source !is AdaptiveIconDrawable && !forceMonet && standIn == null) return null
        // A transparent backdrop lets GlyphMask read the legacy icon's own outline.
        val adaptive = asAdaptive(source, Color.TRANSPARENT).apply { setBounds(0, 0, size, size) }
        val monochrome = glyphOf(adaptive, size, standIn, forceMonet) ?: return null
        val glass = forceGlass || isGlass(context)
        val foreground = if (glass) GLASS_GLYPH else ThemedIconColors.glyph(context)
        monochrome.colorFilter = solidFilter(foreground)
        val plate = shape?.takeIf { !it.isRecycled }?.let { plateMask(it, width, height) }
            ?: if (glass && width == height) adaptive.iconMask?.let { pathPlate(it, size) } else null
        if (plate == null && width != height) return null
        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        if (plate == null) {
            drawOnShape(canvas, adaptive, monochrome, size, ThemedIconColors.plate(context), scale)
            return result
        }
        // vivo's silhouette keeps the theme's shape and size, so themed icons line up with
        // the grid, folder previews and launch animations instead of the framework mask.
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        if (glass) {
            drawGlassPlate(canvas, plate, ThemedIconColors.isDark(context))
        } else {
            paint.colorFilter = PorterDuffColorFilter(ThemedIconColors.plate(context), PorterDuff.Mode.SRC_IN)
            canvas.drawBitmap(plate.mask, 0f, 0f, paint)
            paint.colorFilter = null
        }
        val layer = canvas.saveLayer(null, null)
        // The 72dp visible area of a 108dp adaptive layer maps onto the plate.
        val side = if (width == height) maxOf(plate.bounds.width(), plate.bounds.height()) else minOf(plate.bounds.width(), plate.bounds.height())
        val layerSize = side * 1.5f * scale.coerceIn(SCALES_TYPED.first / 100f, SCALES_TYPED.last / 100f)
        // The glyph is drawn in a square of [size] centred on the plate.
        val glyphOrigin = canvas.save()
        canvas.translate(
            (plate.bounds.exactCenterX() - size / 2f).roundToInt().toFloat(),
            (plate.bounds.exactCenterY() - size / 2f).roundToInt().toFloat()
        )
        val left = ((size - layerSize) / 2f).roundToInt()
        val top = left
        if (glass) {
            // A soft drop under the frosted glyph gives it depth on bright wallpapers.
            val drop = (size * 0.012f).roundToInt().coerceAtLeast(1)
            monochrome.colorFilter = solidFilter(GLASS_SHADOW)
            monochrome.setBounds(left, top + drop, (left + layerSize).roundToInt(), (top + layerSize).roundToInt() + drop)
            monochrome.draw(canvas)
            monochrome.colorFilter = solidFilter(foreground)
        }
        monochrome.setBounds(left, top, (left + layerSize).roundToInt(), (top + layerSize).roundToInt())
        if (glass && isGlassTones(context)) {
            // The app's coloured foreground shares the 108dp layer space with its monochrome
            // layer; vivo's own glyphs come from another resource and only get the fade.
            drawToneGlyph(canvas, monochrome, if (monochrome !== standIn) adaptive.foreground else null, size)
        } else {
            monochrome.draw(canvas)
        }
        canvas.restoreToCount(glyphOrigin)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        canvas.drawBitmap(plate.mask, 0f, 0f, paint)
        canvas.restoreToCount(layer)
        if (glass) GlassIconMaterial.register(result, plate.bounds.left, plate.bounds.top, plate.bounds.right, plate.bounds.bottom)
        result
    }.getOrNull()

    /**
     * "Keep icons": glass without themed recolouring. The app's own coloured foreground (its
     * adaptive icon's foreground layer) stands on the glass plate in place of its background, the
     * way OriginOS lays glass under untouched icons. Icons without adaptive layers keep vivo's
     * bitmap, laid over the plate with part of its opacity so the glass shows through it.
     */
    fun renderGlassKeep(context: Context, original: Bitmap, component: ComponentName? = null, appIcon: Drawable? = null): Bitmap? = runCatching {
        val plate = plateMask(original, original.width, original.height) ?: return null
        val result = Bitmap.createBitmap(original.width, original.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        drawGlassPlate(canvas, plate, ThemedIconColors.isDark(context))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val foreground = ((component?.let { rawActivityIcon(context, it) } ?: appIcon) as? AdaptiveIconDrawable)?.foreground
        if (foreground != null) {
            val layer = canvas.saveLayer(null, null)
            // The 72dp visible area of a 108dp adaptive layer maps onto the plate.
            val side = maxOf(plate.bounds.width(), plate.bounds.height()) * 1.5f
            val left = (plate.bounds.exactCenterX() - side / 2f).roundToInt()
            val top = (plate.bounds.exactCenterY() - side / 2f).roundToInt()
            foreground.setBounds(left, top, (left + side).roundToInt(), (top + side).roundToInt())
            foreground.draw(canvas)
            paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            canvas.drawBitmap(plate.mask, 0f, 0f, paint)
            canvas.restoreToCount(layer)
        } else {
            canvas.drawBitmap(original, 0f, 0f, paint.apply { alpha = KEEP_ICON_ALPHA })
        }
        GlassIconMaterial.register(result, plate.bounds.left, plate.bounds.top, plate.bounds.right, plate.bounds.bottom)
        result
    }.getOrNull()

    /**
     * Glass with a glyph in [style]'s white over the themed glyph's square, the plate's side times
     * [scale]. Flux ([FluxIcons.glassGlyph]): OnePlus's art where it has some, else the app's own
     * logo in tones, filled shapes rather than the monochrome layer's outlines, every glyph the
     * same size. iOS ([ClearGlyphs]): the app's whole icon over the square, as the plate shows it,
     * in tones of white, as iOS 26's clear icons wear their logos (Gmail's M filled and shaded,
     * not drawn in lines). Null when vivo's [original] has no plate or the app no such glyph: the
     * themed glyph takes those.
     */
    internal fun renderGlassFlux(context: Context, original: Bitmap, component: ComponentName, glyphKey: String?, scale: Float, style: FluxIcons.GlassStyle): Bitmap? = runCatching {
        val width = original.width
        val height = original.height
        val plate = plateMask(original, width, height) ?: return null
        val grow = scale.coerceIn(SCALES_TYPED.first / 100f, SCALES_TYPED.last / 100f)
        val bounds = plate.bounds
        // The themed glyph's square: a square icon's plate side, a wider one's shorter side.
        val side = (if (width == height) maxOf(bounds.width(), bounds.height()) else minOf(bounds.width(), bounds.height())) * grow
        val centerX = bounds.exactCenterX()
        val centerY = bounds.exactCenterY()
        val glyph = when (style) {
            FluxIcons.GlassStyle.FLUX -> FluxIcons.glassGlyph(context, component, glyphKey, width, height, centerX, centerY, side, Color.WHITE, original, bounds)
            FluxIcons.GlassStyle.IOS -> ClearGlyphs.render(context, component, glyphKey, width, height,
                RectF(centerX - side / 2f, centerY - side / 2f, centerX + side / 2f, centerY + side / 2f), original, bounds)
        } ?: return null
        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        drawGlassPlate(canvas, plate, ThemedIconColors.isDark(context))
        try {
            val layer = canvas.saveLayer(null, null)
            // The same soft drop as under the themed glyph, then the glyph in the glass white.
            val drop = (minOf(width, height) * 0.012f).roundToInt().coerceAtLeast(1)
            canvas.drawBitmap(glyph, 0f, drop.toFloat(), Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = solidFilter(GLASS_SHADOW) })
            canvas.drawBitmap(glyph, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = if (style == FluxIcons.GlassStyle.IOS) 255 else Color.alpha(GLASS_GLYPH) })
            canvas.drawBitmap(plate.mask, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) })
            canvas.restoreToCount(layer)
        } finally {
            glyph.recycle()
        }
        GlassIconMaterial.register(result, bounds.left, bounds.top, bounds.right, bounds.bottom)
        result
    }.onFailure { HookDiagnostics.event("ThemedIcons", "CALLBACK_ERROR", "glass Flux ${component.flattenToShortString()}", it) }.getOrNull()

    /** The app badge of a shortcut picture, themed like the app's own icon. */
    fun renderBadge(context: Context, badge: Drawable, component: ComponentName, size: Int): Bitmap? {
        return renderAospThemedLive(context, badge, SystemGlyphs.keyOf(component.packageName, component.className), size, true, 1f, null, component, size)
    }

    private const val KEEP_ICON_ALPHA = 196

    private class Plate(val mask: Bitmap, val bounds: Rect)

    const val SETTING_THEMED_GLASS = "zeroxware_themed_icon_glass"
    /** Live glass also under the icons of folder previews. */
    const val SETTING_THEMED_GLASS_FOLDERS = "zeroxware_themed_icon_glass_folders"
    /** Glass glyphs in shades of white like iOS clear icons instead of one flat white. */
    const val SETTING_THEMED_GLASS_TONES = "zeroxware_themed_icon_glass_tones"
    /** The glyphs of glass icons: 0 the themed one ([renderAospThemedLive]), 1 that of a Flux icon, 2 the app's whole icon in shades of white as on iOS 26's clear icons ([ClearGlyphs]). */
    const val SETTING_GLASS_GLYPH = "zeroxware_glass_glyph"
    private val GLASS_GLYPH = Color.argb(240, 255, 255, 255)
    private val GLASS_SHADOW = Color.argb(46, 0, 0, 0)

    /** Alpha of the plate tint; [GlassIconMaterial] reads plate coverage against it. */
    internal fun glassTintAlpha(dark: Boolean): Int = if (dark) 46 else 30

    /**
     * Colour of the plate tint. It only marks the plate for [GlassIconMaterial]: black made glass
     * icons darker than vivo's glass widgets and folders, so it is close to the glass at rest.
     */
    private fun glassTintColor(dark: Boolean): Int = when {
        dockDim.get() == true -> Color.BLACK
        dark -> Color.rgb(58, 58, 58)
        else -> Color.rgb(214, 214, 214)
    }

    /**
     * Set while a dock icon renders with [FeatureCatalog]'s dock dimming on: its plate keeps the
     * black tint glass icons had at first, which reads darker on the dock's own glass.
     */
    internal val dockDim = ThreadLocal<Boolean>()

    /**
     * Set while an icon renders for a view that wears vivo's folder glass under its picture
     * ([GlassIconMaterial.folderGlassUnder]): its plate is only marked, see [drawPlateMark].
     */
    internal val markOnly = ThreadLocal<Boolean>()

    /**
     * Graphite for vivo's coloured extras on glass icons (notification dots, shortcut badges):
     * white (digits, glyphs) stays white, everything coloured turns a translucent graphite.
     */
    fun graphite(source: Bitmap): Bitmap {
        val width = source.width
        val height = source.height
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)
        for (i in pixels.indices) {
            val c = pixels[i]
            val a = c ushr 24
            if (a == 0) continue
            // Premultiplied-free channels: getPixels returns unpremultiplied colours.
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val light = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            val white = ((light - 0.6f) / 0.3f).coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }
            val v = (GRAPHITE + (255 - GRAPHITE) * white).roundToInt()
            val alpha = (a * (white + (1 - white) * 0.8f)).roundToInt()
            pixels[i] = Color.argb(alpha, v, v, v)
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888).also { it.density = source.density }
    }

    private const val GRAPHITE = 62

    private fun isGlass(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, SETTING_THEMED_GLASS, 0) == 1

    private fun isGlassTones(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, SETTING_THEMED_GLASS_TONES, 0) == 1

    /**
     * iOS-style clear glyph: white whose opacity follows the brightness of the app's own coloured
     * [artwork] under it, so the parts of a multi-coloured logo become shades, plus a soft fade
     * from top to bottom. Only the fade is left for a one-colour logo, no artwork, artwork drawn
     * apart from the glyph (less than [GLYPH_MIN_COVER] of its inside covered) and glyph holes the
     * artwork disagrees with (see [holesDisagree]). An opaque backdrop the artwork brings along
     * (the white square of Play) is not a colour of the logo. See [shades].
     */
    private fun drawToneGlyph(canvas: Canvas, glyph: Drawable, artwork: Drawable?, size: Int) {
        val bounds = glyph.copyBounds()
        val shape = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        glyph.draw(Canvas(shape))
        val colors = artwork?.let {
            val saved = it.copyBounds()
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            it.bounds = bounds
            it.draw(Canvas(bitmap))
            it.bounds = saved
            IntArray(size * size).also { pixels -> bitmap.getPixels(pixels, 0, size, 0, 0, size, size) }
        }
        val pixels = IntArray(size * size)
        shape.getPixels(pixels, 0, size, 0, 0, size, size)
        val art = BooleanArray(pixels.size)
        val light = FloatArray(pixels.size)
        if (colors != null) {
            val backdrop = backdrop(colors, size)
            for (i in pixels.indices) {
                art[i] = isArtwork(colors[i], backdrop)
                light[i] = IconArt.luma(colors[i])
            }
        }
        var low = 1f
        var high = 0f
        var top = size
        var bottom = -1
        var solid = 0
        var covered = 0
        var deep = 0
        var deepCovered = 0
        val inset = (size * GLYPH_INSET).toInt().coerceAtLeast(1)
        for (i in pixels.indices) {
            if (pixels[i] ushr 24 < 128) continue
            solid++
            val y = i / size
            if (y < top) top = y
            if (y > bottom) bottom = y
            if (colors == null) continue
            // The layers may differ in scale by a few pixels; only the inside tells whether they match.
            val x = i % size
            val inside = x >= inset && x < size - inset && y >= inset && y < size - inset &&
                pixels[i - inset] ushr 24 >= 128 && pixels[i + inset] ushr 24 >= 128 &&
                pixels[i - inset * size] ushr 24 >= 128 && pixels[i + inset * size] ushr 24 >= 128
            if (inside) deep++
            if (!art[i]) continue
            covered++
            if (inside) deepCovered++
            if (light[i] < low) low = light[i]
            if (light[i] > high) high = light[i]
        }
        val aligned = if (deep > 0) deepCovered >= deep * GLYPH_MIN_COVER else covered >= solid * GLYPH_MIN_COVER
        val toned = colors != null && aligned && high - low > GLYPH_MIN_CONTRAST && !holesDisagree(pixels, art, light, size, solid)
        val shade = if (toned) shades(pixels, art, light, size, low, high) else null
        val span = (bottom - top).coerceAtLeast(1)
        for (i in pixels.indices) {
            val pixel = pixels[i]
            val alpha = pixel ushr 24
            if (alpha == 0) continue
            var factor = 1f - GLYPH_FADE * (i / size - top).coerceIn(0, span) / span
            val value = shade?.get(i) ?: -1f
            if (value >= 0f) factor *= GLYPH_DARKEST + (1f - GLYPH_DARKEST) * value
            pixels[i] = ((alpha * factor).toInt().coerceIn(0, 255) shl 24) or (pixel and 0xFFFFFF)
        }
        shape.setPixels(pixels, 0, size, 0, 0, size, size)
        canvas.drawBitmap(shape, 0f, 0f, null)
    }

    /** The artwork's opaque backdrop: one colour in all four corners, or null. */
    private fun backdrop(colors: IntArray, size: Int): Int? {
        val far = size - 1 - BACKDROP_INSET
        val corners = intArrayOf(
            colors[BACKDROP_INSET * size + BACKDROP_INSET], colors[BACKDROP_INSET * size + far],
            colors[far * size + BACKDROP_INSET], colors[far * size + far]
        )
        if (corners.any { it ushr 24 < ARTWORK_MIN_ALPHA }) return null
        for (shift in intArrayOf(16, 8, 0)) {
            val channel = corners.map { (it shr shift) and 0xff }
            if (channel.max() - channel.min() > BACKDROP_TOLERANCE) return null
        }
        return corners[0]
    }

    private fun isArtwork(color: Int, backdrop: Int?): Boolean {
        if (color ushr 24 < ARTWORK_MIN_ALPHA) return false
        if (backdrop == null) return true
        return intArrayOf(16, 8, 0).any { abs(((color shr it) and 0xff) - ((backdrop shr it) and 0xff)) > BACKDROP_TOLERANCE }
    }

    private inline fun forEachNeighbour(i: Int, size: Int, count: Int, action: (Int) -> Unit) {
        val x = i % size
        if (x > 0) action(i - 1)
        if (x < size - 1) action(i + 1)
        if (i >= size) action(i - size)
        if (i + size < count) action(i + size)
    }

    /**
     * Brightness (0..1) of the artwork under each glyph pixel, -1 where none. A part of one shade
     * mostly bordered by one other shade ([GLYPH_DOMINANT]) is a detail when it is smaller than
     * [GLYPH_MIN_PART] of the glyph or a stroke no thicker than [GLYPH_THIN]: an anti-aliased seam
     * or a detail the monochrome layer draws a little apart. It takes the shade around it. A band
     * of a gradient lies between two shades and keeps its own, so gradients stay smooth. The
     * glyph's rim ([GLYPH_EDGE]) may reach past the artwork or onto its backdrop and takes the
     * shade from further in; its soft edge copies the shade next to it.
     */
    private fun shades(pixels: IntArray, art: BooleanArray, light: FloatArray, size: Int, low: Float, high: Float): FloatArray {
        val count = pixels.size
        val shade = FloatArray(count) { -1f }
        // Quantised shade per solid glyph pixel; SHADE_LEVELS marks a pixel without artwork.
        val level = IntArray(count) { -1 }
        var area = 0
        for (i in 0 until count) {
            if (pixels[i] ushr 24 < 128) continue
            area++
            if (!art[i]) {
                level[i] = SHADE_LEVELS
                continue
            }
            val value = ((light[i] - low) / (high - low)).coerceIn(0f, 1f)
            shade[i] = value
            level[i] = (value * (SHADE_LEVELS - 1) + 0.5f).toInt()
        }
        val minPart = (area * GLYPH_MIN_PART).toInt()
        val thin = size * GLYPH_THIN
        val depth = chamfer(level, size)
        val seen = BooleanArray(count)
        val stack = IntArray(count)
        val part = IntArray(count)
        val votes = IntArray(SHADE_LEVELS + 1)
        for (start in 0 until count) {
            if (level[start] < 0 || seen[start]) continue
            val own = level[start]
            votes.fill(0)
            var partSize = 0
            var deepest = 0f
            var top = 0
            stack[top++] = start
            seen[start] = true
            while (top > 0) {
                val i = stack[--top]
                part[partSize++] = i
                if (depth[i] > deepest) deepest = depth[i]
                forEachNeighbour(i, size, count) { j ->
                    if (level[j] < 0) return@forEachNeighbour
                    if (level[j] != own) votes[level[j]]++
                    else if (!seen[j]) {
                        seen[j] = true
                        stack[top++] = j
                    }
                }
            }
            val total = votes.sum()
            if (total == 0) continue
            var into = 0
            for (l in votes.indices) if (votes[l] > votes[into]) into = l
            if (votes[into] < total * GLYPH_DOMINANT) continue
            if (partSize >= minPart && deepest > thin) continue
            for (k in 0 until partSize) {
                level[part[k]] = into
                shade[part[k]] = if (into == SHADE_LEVELS) -1f else into / (SHADE_LEVELS - 1f)
            }
        }
        val body = IntArray(count) { if (pixels[it] ushr 24 >= 128) 0 else -1 }
        val edge = chamfer(body, size)
        val band = size * GLYPH_EDGE
        val rim = (0 until count).filter { body[it] == 0 && edge[it] < band }.sortedByDescending { edge[it] }
        for (i in rim) {
            var from = -1
            var deepest = edge[i]
            forEachNeighbour(i, size, count) { j ->
                if (level[j] >= 0 && edge[j] > deepest) {
                    from = j
                    deepest = edge[j]
                }
            }
            if (from >= 0) {
                shade[i] = shade[from]
                level[i] = level[from]
            }
        }
        repeat(2) {
            for (i in 0 until count) {
                if (level[i] >= 0 || pixels[i] ushr 24 == 0) continue
                val x = i % size
                val from = when {
                    x > 0 && level[i - 1] >= 0 -> i - 1
                    x < size - 1 && level[i + 1] >= 0 -> i + 1
                    i >= size && level[i - size] >= 0 -> i - size
                    i + size < count && level[i + size] >= 0 -> i + size
                    else -> continue
                }
                shade[i] = shade[from]
                level[i] = level[from]
            }
        }
        return shade
    }

    /** Chamfer distance from each pixel with a region id (>= 0) to the nearest pixel of another id or the border. */
    private fun chamfer(region: IntArray, size: Int): FloatArray {
        val distance = FloatArray(region.size)
        for (y in 0 until size) for (x in 0 until size) {
            val i = y * size + x
            if (region[i] < 0) continue
            var best = Float.MAX_VALUE
            for (k in 0 until 4) {
                val xx = x + FORWARD_DX[k]
                val yy = y + FORWARD_DY[k]
                if (xx < 0 || yy < 0 || xx >= size) {
                    best = min(best, 1f)
                    continue
                }
                val j = yy * size + xx
                val step = if (region[j] != region[i]) CHAMFER_STEP[k] else distance[j] + CHAMFER_STEP[k]
                if (step < best) best = step
            }
            distance[i] = best
        }
        for (y in size - 1 downTo 0) for (x in size - 1 downTo 0) {
            val i = y * size + x
            if (region[i] < 0) continue
            var best = distance[i]
            for (k in 0 until 4) {
                val xx = x - FORWARD_DX[k]
                val yy = y - FORWARD_DY[k]
                if (xx >= size || yy >= size || xx < 0) {
                    best = min(best, 1f)
                    continue
                }
                val j = yy * size + xx
                val step = if (region[j] != region[i]) CHAMFER_STEP[k] else distance[j] + CHAMFER_STEP[k]
                if (step < best) best = step
            }
            distance[i] = best
        }
        return distance
    }

    /**
     * Whether the glyph's holes disagree with the artwork, so its shades would draw the artwork's
     * shapes rather than the glyph's. An outline glyph of a solid logo (Drive, Gmail) has holes
     * the artwork fills with the colour of the glyph around them ([GLYPH_MAX_OUTLINE]); a glyph
     * drawn a little apart from its logo (the G of Google News) has holes whose own colour also
     * lies under the glyph next to them ([GLYPH_MAX_LEAK]).
     */
    private fun holesDisagree(pixels: IntArray, art: BooleanArray, light: FloatArray, size: Int, area: Int): Boolean {
        val count = pixels.size
        val solid = BooleanArray(count) { pixels[it] ushr 24 >= 128 }
        val queue = IntArray(count)
        // Holes: background the outside of the glyph does not reach.
        val outside = BooleanArray(count)
        var tail = 0
        for (i in 0 until count) {
            val x = i % size
            val y = i / size
            if (!solid[i] && (x == 0 || y == 0 || x == size - 1 || y == size - 1)) {
                outside[i] = true
                queue[tail++] = i
            }
        }
        var head = 0
        while (head < tail) {
            forEachNeighbour(queue[head++], size, count) { j ->
                if (!solid[j] && !outside[j]) {
                    outside[j] = true
                    queue[tail++] = j
                }
            }
        }
        val hole = BooleanArray(count) { !solid[it] && !outside[it] }
        if (hole.none { it }) return false
        // Outline: hole pixels in the colour of the nearest glyph pixel.
        val near = IntArray(count) { -1 }
        tail = 0
        for (i in 0 until count) if (solid[i]) {
            near[i] = i
            queue[tail++] = i
        }
        head = 0
        while (head < tail) {
            val i = queue[head++]
            forEachNeighbour(i, size, count) { j ->
                if (hole[j] && near[j] < 0) {
                    near[j] = near[i]
                    queue[tail++] = j
                }
            }
        }
        var continued = 0
        for (i in 0 until count) {
            val from = near[i]
            if (hole[i] && art[i] && from >= 0 && art[from] && abs(light[i] - light[from]) < OUTLINE_SAME) continued++
        }
        if (continued >= area * GLYPH_MAX_OUTLINE) return true
        // Leak: each hole's own colour, counted in the glyph within GLYPH_RING of that hole.
        val members = IntArray(count)
        val firstOf = ArrayList<Int>()
        val id = IntArray(count) { -1 }
        var listed = 0
        for (start in 0 until count) {
            if (!hole[start] || id[start] >= 0) continue
            val k = firstOf.size
            firstOf.add(listed)
            id[start] = k
            members[listed++] = start
            var walk = listed - 1
            while (walk < listed) {
                forEachNeighbour(members[walk++], size, count) { j ->
                    if (hole[j] && id[j] < 0) {
                        id[j] = k
                        members[listed++] = j
                    }
                }
            }
        }
        firstOf.add(listed)
        val holes = firstOf.size - 1
        val ring = (size * GLYPH_RING).toInt()
        val inner = Array(holes) { IntArray(LIGHT_BINS) }
        val outer = Array(holes) { IntArray(LIGHT_BINS) }
        for (i in 0 until count) if (hole[i] && art[i]) inner[id[i]][bin(light[i])]++
        // Rings may overlap, so each hole walks its own.
        val mark = IntArray(count) { -1 }
        val distance = IntArray(count)
        for (k in 0 until holes) {
            tail = 0
            for (m in firstOf[k] until firstOf[k + 1]) {
                val i = members[m]
                mark[i] = k
                distance[i] = 0
                queue[tail++] = i
            }
            head = 0
            while (head < tail) {
                val i = queue[head++]
                if (solid[i] && art[i]) outer[k][bin(light[i])]++
                if (distance[i] >= ring) continue
                forEachNeighbour(i, size, count) { j ->
                    if (mark[j] != k) {
                        mark[j] = k
                        distance[j] = distance[i] + 1
                        queue[tail++] = j
                    }
                }
            }
        }
        var leaked = 0
        var inside = 0
        for (k in 0 until holes) {
            val own = median(inner[k])
            val around = median(outer[k])
            if (own < 0 || around < 0 || abs(own - around) < LEAK_CONTRAST) continue
            inside += inner[k].sum()
            for (b in (own - LEAK_SAME).coerceAtLeast(0)..(own + LEAK_SAME).coerceAtMost(LIGHT_BINS - 1)) leaked += outer[k][b]
        }
        return inside > 0 && leaked >= inside * GLYPH_MAX_LEAK
    }

    private fun bin(light: Float) = (light * (LIGHT_BINS - 1) + 0.5f).toInt()

    /** Median bin of a brightness histogram; -1 for fewer than [LEAK_MIN_PIXELS] pixels. */
    private fun median(histogram: IntArray): Int {
        val total = histogram.sum()
        if (total < LEAK_MIN_PIXELS) return -1
        var run = 0
        for (b in histogram.indices) {
            run += histogram[b]
            if (run * 2 >= total) return b
        }
        return -1
    }


    /** Artwork pixels below this are anti-aliasing, not a colour of the logo. */
    private const val ARTWORK_MIN_ALPHA = 160
    /** Brightness spread under which a logo counts as one colour. */
    private const val GLYPH_MIN_CONTRAST = 0.12f
    /** Opacity of the darkest part of a multi-coloured glyph, relative to its brightest. */
    private const val GLYPH_DARKEST = 0.42f
    /** Shade steps used to find the parts of a logo. */
    private const val SHADE_LEVELS = 6
    /** Share of the glyph under which a part of one shade counts as a detail, not a colour of the logo. */
    private const val GLYPH_MIN_PART = 0.025f
    /** Half thickness, as a share of the icon, up to which a part of one shade is a stroke. */
    private const val GLYPH_THIN = 0.02f
    /** Share of a part's border one other shade must hold for the part to be a detail inside it. */
    private const val GLYPH_DOMINANT = 0.6f
    /** Depth, as a share of the icon, of the glyph's rim that takes its shade from further in. */
    private const val GLYPH_EDGE = 0.015f
    /** Share of the glyph's inside the artwork must cover; less means the two layers are drawn differently. */
    private const val GLYPH_MIN_COVER = 0.8f
    /** Depth, as a share of the icon, from which a glyph pixel counts as inside. */
    private const val GLYPH_INSET = 0.025f
    /** Opacity lost from the top of the glyph to its bottom. */
    private const val GLYPH_FADE = 0.16f
    /** Hole pixels continuing the colour around them, as a share of the glyph, from which it is an outline. */
    private const val GLYPH_MAX_OUTLINE = 0.2f
    /** Brightness difference under which a hole pixel continues the colour of the glyph. */
    private const val OUTLINE_SAME = 0.06f
    /** Glyph pixels in a hole's own colour, as a share of the holes, from which the layers are apart. */
    private const val GLYPH_MAX_LEAK = 0.3f
    /** Reach, as a share of the icon, of the glyph around a hole that is compared with it. */
    private const val GLYPH_RING = 0.05f
    /** Brightness difference, in bins of [LIGHT_BINS], from which a hole shows a colour of its own. */
    private const val LEAK_CONTRAST = 15
    /** Bins either side of a hole's brightness that count as its colour (under 0.08). */
    private const val LEAK_SAME = 7
    private const val LEAK_MIN_PIXELS = 20
    private const val LIGHT_BINS = 101
    /** The artwork's corners are read this far in, past any anti-aliasing. */
    private const val BACKDROP_INSET = 2
    /** Channel difference within which a colour is the artwork's backdrop. */
    private const val BACKDROP_TOLERANCE = 24
    private val FORWARD_DX = intArrayOf(-1, 0, -1, 1)
    private val FORWARD_DY = intArrayOf(0, -1, -1, -1)
    private val CHAMFER_STEP = floatArrayOf(1f, 1f, 1.4f, 1.4f)

    /** The framework icon mask as a plate, for icons whose launcher bitmap has no usable outline. */
    private fun pathPlate(mask: android.graphics.Path, size: Int): Plate {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val scale = size / 100f
        val path = android.graphics.Path(mask).apply { transform(android.graphics.Matrix().apply { setScale(scale, scale) }) }
        Canvas(bitmap).drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK })
        return Plate(bitmap, Rect(0, 0, size, size))
    }

    /**
     * Clear plate: only a smoky tint of the silhouette, no rim. At rest vivo's live glass material
     * ([GlassIconMaterial]) sits under it and draws the frost and the edge light; the tint is what
     * stays glass-like where the material cannot follow (folder previews). The launch / close morph
     * gets a frosted plate from [GlassIconMaterial] instead.
     */
    private fun drawGlassPlate(canvas: Canvas, plate: Plate, dark: Boolean) {
        if (markOnly.get() == true) {
            drawPlateMark(canvas, plate)
            return
        }
        // A plain colour filter on the mask: a gradient shader composited with SRC_IN came out
        // black in the launcher process (white in a bare app_process).
        val tint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            val color = glassTintColor(dark)
            colorFilter = PorterDuffColorFilter(Color.argb(glassTintAlpha(dark), Color.red(color), Color.green(color), Color.blue(color)), PorterDuff.Mode.SRC_IN)
        }
        canvas.drawBitmap(plate.mask, 0f, 0f, tint)
    }

    /**
     * The plate of an icon that wears vivo's folder glass: the tint over that glass made icons
     * darker than the folders beside them (at night grey 58 at 18 %: -29 over a light sky). The
     * plate is only marked for [GlassIconMaterial]: barely inside (3 levels at most), a little
     * more along a 2 px edge, which the drag snapshot's search needs above the snapshot's faint
     * drop shadow. Pictures shown without that glass (folder previews without their own glass,
     * shortcut badges) keep the tint.
     */
    private fun drawPlateMark(canvas: Canvas, plate: Plate) {
        fun grey(alpha: Int, level: Int) = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = PorterDuffColorFilter(Color.argb(alpha, level, level, level), PorterDuff.Mode.SRC_IN)
        }
        canvas.drawBitmap(plate.mask, 0f, 0f, grey(MARK_ALPHA, MARK_GREY))
        val box = plate.bounds
        if (box.width() <= 4 * MARK_EDGE || box.height() <= 4 * MARK_EDGE) return
        val layer = canvas.saveLayer(null, null)
        canvas.drawBitmap(plate.mask, 0f, 0f, grey(MARK_EDGE_ALPHA, MARK_EDGE_GREY))
        // The plate's own silhouette, scaled in by the edge's width, cuts out the inside.
        canvas.scale((box.width() - 2 * MARK_EDGE) / box.width(), (box.height() - 2 * MARK_EDGE) / box.height(), box.exactCenterX(), box.exactCenterY())
        canvas.drawBitmap(plate.mask, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) })
        canvas.restoreToCount(layer)
    }

    /** Alpha of [drawPlateMark] inside the plate, and its grey, near the glass's own. */
    internal const val MARK_ALPHA = 8
    private const val MARK_GREY = 170
    /** Alpha of the edge over the inside, which brings it to about 28, and its grey, near vivo's edge light. */
    private const val MARK_EDGE_ALPHA = 21
    private const val MARK_EDGE_GREY = 200
    private const val MARK_EDGE = 2f

    /**
     * Hard-edged silhouette of the launcher's own icon at [width] x [height], without its soft shadow. Null when
     * the icon is a bare logo rather than a plate: its outline is not a usable icon shape.
     */
    private fun plateMask(shape: Bitmap, width: Int, height: Int): Plate? {
        val mask = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
                0f, 0f, 0f, 0f, 0f,
                0f, 0f, 0f, 0f, 0f,
                0f, 0f, 0f, 0f, 0f,
                // Hard edge at half coverage: vivo's soft shadow around the plate (alpha up to
                // ~120) used to pass and drew the glass rim as a frame around the whole bitmap.
                0f, 0f, 0f, 8f, -960f
            )))
        }
        Canvas(mask).drawBitmap(shape, Rect(0, 0, shape.width, shape.height), Rect(0, 0, width, height), paint)
        val solid = IconArt.box(IconArt.pixelsOf(mask), width, 128) ?: return null
        val rect = solid.rect
        // A bare logo is no plate: too small, or too far from filling its own box.
        if (rect.width() - 1 < width * 0.5f || rect.height() - 1 < height * 0.5f) return null
        if (solid.count < rect.width() * rect.height() * 0.72f) return null
        return Plate(mask, rect)
    }

    /** Where vivo's plate stands in its icon bitmap; null for a bare logo. */
    internal fun plateBounds(icon: Bitmap): Rect? = plateMask(icon, icon.width, icon.height)?.let { plate ->
        plate.mask.recycle()
        plate.bounds
    }

    /** The activity's icon straight from the app's resources, before vivo themes it in the launcher. */
    internal fun rawActivityIcon(context: Context, component: ComponentName): Drawable? = runCatching {
        val pm = context.packageManager
        val activity = pm.getActivityInfo(component, PackageManager.MATCH_DISABLED_COMPONENTS)
        fullDensity(context, activity.applicationInfo, activity.iconResource)
    }.getOrNull()

    /**
     * The application's icon straight from its resources, for packages without a launcher
     * activity (watch plugins and the like) whose layers vivo's flattened bitmap would lose.
     */
    internal fun rawApplicationIcon(context: Context, packageName: String): Drawable? = runCatching {
        val app = context.packageManager.getApplicationInfo(packageName, PackageManager.MATCH_DISABLED_COMPONENTS)
        fullDensity(context, app, app.icon)
    }.getOrNull()

    private fun fullDensity(context: Context, app: android.content.pm.ApplicationInfo, id: Int): Drawable? {
        if (id == 0) return null
        return context.packageManager.getResourcesForApplication(app).getDrawableForDensity(id, DisplayMetrics.DENSITY_XXXHIGH, null)
    }


    /** The glyph of [icon] ([glyph] when given) by itself, for the app's samples of a look. */
    fun drawFlat(canvas: Canvas, icon: Drawable, size: Int, color: Int, scale: Float, glyph: Drawable?) {
        val adaptive = asAdaptive(icon, Color.TRANSPARENT).apply { setBounds(0, 0, size, size) }
        val monochrome = glyphOf(adaptive, size, glyph, true) ?: return
        monochrome.colorFilter = solidFilter(color)
        drawGlyph(canvas, monochrome, size, scale)
    }

    /**
     * An icon for the offline AOSP converter: [glyph] (or the icon's own or a made-up monochrome
     * layer) in [ThemedIconColors.converterColors] on the framework's icon shape.
     */
    fun renderConverted(context: Context, icon: Drawable, size: Int, tint: Int?, inverted: Boolean, scale: Float, glyph: Drawable?): Bitmap {
        val adaptive = asAdaptive(icon, Color.BLACK).apply { setBounds(0, 0, size, size) }
        val (plateColor, glyphColor) = ThemedIconColors.converterColors(context, tint, inverted)
        val monochrome = glyphOf(adaptive, size, glyph, true)!!
        monochrome.colorFilter = solidFilter(glyphColor)
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
            drawOnShape(Canvas(it), adaptive, monochrome, size, plateColor, scale)
        }
    }
}
