package zrx.zeroxware

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.BlendModeColorFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.util.DisplayMetrics
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.os.Build
import android.provider.Settings
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

object MonetThemedIconFactory {
    data class MoodCubeIconStyle(val themed: Boolean, val tint: Int)

    fun moodCubeIconStyle(context: Context): MoodCubeIconStyle {
        return runCatching {
            val managerClass = Class.forName("com.vivo.framework.themeicon.ThemeIconManager")
            val manager = managerClass.getMethod("getInstance").invoke(null)
            val mode = managerClass.getMethod("getIconColorMode").invoke(manager) as Int
            if (mode == 0) return MoodCubeIconStyle(false, Color.TRANSPARENT)
            val method = if (mode == 2) "getIconMainColor" else "getSystemPrimaryColor"
            val tint = managerClass.getMethod(method).invoke(manager) as Int
            MoodCubeIconStyle(true, opaqueColor(tint))
        }.getOrElse {
            val resolver = context.contentResolver
            val mode = Settings.System.getInt(resolver, "theme_custom_icon_color_mode", 0)
            if (mode == 0) {
                MoodCubeIconStyle(false, Color.TRANSPARENT)
            } else {
                val key = if (mode == 2) "theme_custom_main_color" else "theme_custom_primary_color"
                MoodCubeIconStyle(true, opaqueColor(Settings.System.getInt(resolver, key, Color.GRAY)))
            }
        }
    }

    fun renderAospThemedLive(
        context: Context,
        drawable: Drawable,
        packageName: String?,
        targetSize: Int,
        forceMonet: Boolean,
        scale: Float,
        shape: Bitmap? = null,
        component: ComponentName? = null,
        targetHeight: Int = targetSize
    ): Bitmap? = runCatching {
        // Icons spanning 1x2, 2x1 or 2x2 cells come as a plate of that shape; the glyph keeps the
        // square of the shorter side.
        val width = if (targetSize > 0) targetSize else 192
        val height = if (targetHeight > 0) targetHeight else width
        val size = min(width, height)
        val googleIcon = googleSystemIcon(context, packageName)
        val coreGlyph = if (googleIcon == null) coreSystemGlyph(context, packageName) else null
        // The launcher's bitmap is already flattened onto vivo's plate at icon size; the app's
        // own resource keeps the adaptive layers (and monochrome) at full resolution.
        val source = googleIcon ?: component?.let { rawActivityIcon(context, it) } ?: drawable
        val adaptive = if (source is AdaptiveIconDrawable) {
            source
        } else {
            if (!forceMonet && coreGlyph == null) return null
            // Transparent backdrop: AospMonochromeDrawable reads the icon's own shape from alpha.
            AdaptiveIconDrawable(ColorDrawable(Color.TRANSPARENT), InsetDrawable(source, 0.18f))
        }
        adaptive.setBounds(0, 0, size, size)
        val monochrome: Drawable = coreGlyph
            ?: (if (Build.VERSION.SDK_INT >= 33) adaptive.monochrome else null)
            ?: if (forceMonet) AospMonochromeDrawable(adaptive, size) else return null
        val glass = isGlass(context)
        val foreground = if (glass) GLASS_GLYPH else getMonetForegroundColor(context)
        monochrome.colorFilter = if (Build.VERSION.SDK_INT >= 29) {
            BlendModeColorFilter(foreground, BlendMode.SRC_IN)
        } else {
            PorterDuffColorFilter(foreground, PorterDuff.Mode.SRC_IN)
        }
        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val plate = shape?.takeIf { !it.isRecycled }?.let { plateMask(it, width, height) }
            ?: if (glass && width == height) adaptive.iconMask?.let { pathPlate(it, size) } else null
        if (plate == null && width != height) return null
        if (plate != null) {
            // vivo's silhouette keeps the theme's shape and size, so themed icons line up with
            // the grid, folder previews and launch animations instead of the framework mask.
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            if (glass) {
                drawGlassPlate(canvas, plate, isDarkMode(context))
            } else {
                paint.colorFilter = PorterDuffColorFilter(getMonetBackgroundColor(context), PorterDuff.Mode.SRC_IN)
                canvas.drawBitmap(plate.mask, 0f, 0f, paint)
                paint.colorFilter = null
            }
            val layer = canvas.saveLayer(null, null)
            // The 72dp visible area of a 108dp adaptive layer maps onto the plate.
            val side = if (width == height) maxOf(plate.bounds.width(), plate.bounds.height()) else minOf(plate.bounds.width(), plate.bounds.height())
            val layerSize = side * 1.5f * scale.coerceIn(0.65f, 1.18f)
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
                monochrome.colorFilter = BlendModeColorFilter(GLASS_SHADOW, BlendMode.SRC_IN)
                monochrome.setBounds(left, top + drop, (left + layerSize).roundToInt(), (top + layerSize).roundToInt() + drop)
                monochrome.draw(canvas)
                monochrome.colorFilter = BlendModeColorFilter(foreground, BlendMode.SRC_IN)
            }
            monochrome.setBounds(left, top, (left + layerSize).roundToInt(), (top + layerSize).roundToInt())
            if (glass && isGlassTones(context)) {
                // The app's coloured foreground shares the 108dp layer space with its monochrome
                // layer; vivo's own glyphs come from another resource and only get the fade.
                drawToneGlyph(canvas, monochrome, if (monochrome !== coreGlyph) adaptive.foreground else null, size)
            } else {
                monochrome.draw(canvas)
            }
            canvas.restoreToCount(glyphOrigin)
            paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            canvas.drawBitmap(plate.mask, 0f, 0f, paint)
            canvas.restoreToCount(layer)
            if (glass) GlassIconMaterial.register(result, plate.bounds.left, plate.bounds.top, plate.bounds.right, plate.bounds.bottom)
        } else {
            val checkpoint = canvas.save()
            adaptive.iconMask?.let(canvas::clipPath)
            canvas.drawColor(getMonetBackgroundColor(context))
            val inset = size * AdaptiveIconDrawable.getExtraInsetFraction()
            val layerSize = (size + inset * 2f) * scale.coerceIn(0.65f, 1.18f)
            val left = ((size - layerSize) / 2f).roundToInt()
            val right = (left + layerSize).roundToInt()
            monochrome.setBounds(left, left, right, right)
            monochrome.draw(canvas)
            canvas.restoreToCount(checkpoint)
        }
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
        drawGlassPlate(canvas, plate, isDarkMode(context))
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

    /** The app badge of a shortcut picture, themed like the app's own icon. */
    fun renderBadge(context: Context, badge: Drawable, component: ComponentName, size: Int): Bitmap? {
        val glyphKey = if (component.className == VIVO_DIALER_CLASS) component.className else component.packageName
        return renderAospThemedLive(context, badge, glyphKey, size, true, 1f, null, component, size)
    }

    private const val KEEP_ICON_ALPHA = 196

    private class Plate(val mask: Bitmap, val bounds: Rect)

    const val SETTING_THEMED_GLASS = "zeroxware_themed_icon_glass"
    /** Live glass also under the icons of folder previews. */
    const val SETTING_THEMED_GLASS_FOLDERS = "zeroxware_themed_icon_glass_folders"
    /** Glass glyphs in shades of white like iOS clear icons instead of one flat white. */
    const val SETTING_THEMED_GLASS_TONES = "zeroxware_themed_icon_glass_tones"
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
                light[i] = luminance(colors[i])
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

    private fun luminance(color: Int): Float =
        (0.2126f * Color.red(color) + 0.7152f * Color.green(color) + 0.0722f * Color.blue(color)) / 255f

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
        // A plain colour filter on the mask: a gradient shader composited with SRC_IN came out
        // black in the launcher process (white in a bare app_process).
        val tint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            val color = glassTintColor(dark)
            colorFilter = PorterDuffColorFilter(Color.argb(glassTintAlpha(dark), Color.red(color), Color.green(color), Color.blue(color)), PorterDuff.Mode.SRC_IN)
        }
        canvas.drawBitmap(plate.mask, 0f, 0f, tint)
    }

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
        val pixels = IntArray(width * height)
        mask.getPixels(pixels, 0, width, 0, 0, width, height)
        var left = width
        var top = height
        var right = -1
        var bottom = -1
        var count = 0
        pixels.forEachIndexed { index, pixel ->
            if (Color.alpha(pixel) < 128) return@forEachIndexed
            count++
            val x = index % width
            val y = index / width
            left = minOf(left, x)
            top = minOf(top, y)
            right = maxOf(right, x)
            bottom = maxOf(bottom, y)
        }
        if (right < left || bottom < top) return null
        val box = (right - left + 1) * (bottom - top + 1)
        if (right - left < width * 0.5f || bottom - top < height * 0.5f || count < box * 0.72f) return null
        return Plate(mask, Rect(left, top, right + 1, bottom + 1))
    }

    /** Undecorated icon from the app's resources: vivo themes icons later, in the launcher. */
    internal fun rawActivityIcon(context: Context, component: ComponentName): Drawable? = runCatching {
        val pm = context.packageManager
        val info = pm.getActivityInfo(component, PackageManager.MATCH_DISABLED_COMPONENTS)
        val icon = info.iconResource.takeIf { it != 0 } ?: return null
        pm.getResourcesForApplication(info.applicationInfo).getDrawableForDensity(icon, DisplayMetrics.DENSITY_XXXHIGH, null)
    }.getOrNull()

    /**
     * The application's own icon at full resolution, for packages without a launcher activity
     * (watch plugins and the like), whose adaptive layers and monochrome are otherwise lost in
     * vivo's flattened bitmap.
     */
    internal fun rawApplicationIcon(context: Context, packageName: String): Drawable? = runCatching {
        val pm = context.packageManager
        val info = pm.getApplicationInfo(packageName, PackageManager.MATCH_DISABLED_COMPONENTS)
        val icon = info.icon.takeIf { it != 0 } ?: return null
        pm.getResourcesForApplication(info).getDrawableForDensity(icon, DisplayMetrics.DENSITY_XXXHIGH, null)
    }.getOrNull()

    fun recolorVivoThemeIcon(context: Context, original: Bitmap): Bitmap? = runCatching {
        if (original.isRecycled || original.width <= 0 || original.height <= 0) return null
        val width = original.width
        val height = original.height
        val pixels = IntArray(width * height)
        original.getPixels(pixels, 0, width, 0, 0, width, height)
        val histogram = IntArray(4096)
        var opaquePixels = 0
        pixels.forEach { pixel ->
            if (Color.alpha(pixel) >= 224) {
                opaquePixels++
                histogram[colorBucket(pixel)]++
            }
        }
        if (opaquePixels == 0) return null
        var backgroundBucket = 0
        for (index in 1 until histogram.size) {
            if (histogram[index] > histogram[backgroundBucket]) backgroundBucket = index
        }
        if (histogram[backgroundBucket].toDouble() / opaquePixels < 0.35) return null
        var redSum = 0L
        var greenSum = 0L
        var blueSum = 0L
        var samples = 0
        pixels.forEach { pixel ->
            if (Color.alpha(pixel) >= 224 && colorBucket(pixel) == backgroundBucket) {
                redSum += Color.red(pixel)
                greenSum += Color.green(pixel)
                blueSum += Color.blue(pixel)
                samples++
            }
        }
        if (samples == 0) return null
        val sourceRed = (redSum / samples).toInt()
        val sourceGreen = (greenSum / samples).toInt()
        val sourceBlue = (blueSum / samples).toInt()
        val background = getMonetBackgroundColor(context)
        val foreground = getMonetForegroundColor(context)
        pixels.indices.forEach { index ->
            val source = pixels[index]
            val alpha = Color.alpha(source)
            if (alpha == 0) return@forEach
            val redDelta = Color.red(source) - sourceRed
            val greenDelta = Color.green(source) - sourceGreen
            val blueDelta = Color.blue(source) - sourceBlue
            val distance = kotlin.math.sqrt((redDelta * redDelta + greenDelta * greenDelta + blueDelta * blueDelta).toDouble())
            val amount = ((distance - 10.0) / 42.0).coerceIn(0.0, 1.0)
            pixels[index] = Color.argb(
                alpha,
                mixChannel(Color.red(background), Color.red(foreground), amount),
                mixChannel(Color.green(background), Color.green(foreground), amount),
                mixChannel(Color.blue(background), Color.blue(foreground), amount)
            )
        }
        Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888).also {
            it.density = original.density
        }
    }.getOrNull()

    fun applyMoodTint(original: Bitmap, tint: Int, amount: Float = 0.18f): Bitmap? = runCatching {
        if (original.isRecycled || original.width <= 0 || original.height <= 0) return null
        val result = Bitmap.createBitmap(original.width, original.height, Bitmap.Config.ARGB_8888)
        result.density = original.density
        val canvas = Canvas(result)
        canvas.drawBitmap(original, 0f, 0f, null)
        val overlay = Color.argb(
            (255f * amount.coerceIn(0f, 1f)).roundToInt(),
            Color.red(tint),
            Color.green(tint),
            Color.blue(tint)
        )
        if (Build.VERSION.SDK_INT >= 29) {
            canvas.drawColor(overlay, BlendMode.SRC_ATOP)
        } else {
            canvas.drawColor(overlay, PorterDuff.Mode.SRC_ATOP)
        }
        result
    }.getOrNull()

    /** vivo's own icon color mode only tints our themed icons when no custom color was picked. */
    fun applyMoodTintIfNeeded(context: Context, icon: Bitmap, style: MoodCubeIconStyle): Bitmap {
        if (!style.themed || customThemedColor(context) != null || isGlass(context)) return icon
        return applyMoodTint(icon, style.tint) ?: icon
    }

    /** Background of live AOSP themed icons: Material You or the custom color, swapped when inverted. */
    fun getMonetBackgroundColor(context: Context): Int =
        if (isThemedInverted(context)) baseForegroundColor(context) else baseBackgroundColor(context)

    fun getMonetForegroundColor(context: Context): Int =
        if (isThemedInverted(context)) baseBackgroundColor(context) else baseForegroundColor(context)

    private fun baseBackgroundColor(context: Context): Int {
        val dark = isDarkMode(context)
        customThemedColor(context)?.let { return if (dark) blend(Color.parseColor("#1C1B1F"), it, 0.30f) else blend(Color.WHITE, it, 0.24f) }
        return runCatching {
            context.getColor(if (dark) 0x1060028 else 0x106003a)
        }.getOrElse {
            Color.parseColor(if (dark) "#1C1B1F" else "#E1E2EC")
        }
    }

    private fun baseForegroundColor(context: Context): Int {
        val dark = isDarkMode(context)
        customThemedColor(context)?.let { return if (dark) blend(Color.WHITE, it, 0.38f) else blend(it, Color.BLACK, 0.50f) }
        return runCatching {
            context.getColor(if (dark) 0x106003a else 0x1060034)
        }.getOrElse {
            Color.parseColor(if (dark) "#E1E2EC" else "#1C1B1F")
        }
    }

    private fun customThemedColor(context: Context): Int? =
        Settings.Global.getInt(context.contentResolver, SETTING_THEMED_COLOR, 0).takeIf { it != 0 }?.let(::opaqueColor)

    private fun isThemedInverted(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, SETTING_THEMED_INVERT, 0) == 1

    /** vivo's dialer lives in com.android.contacts, so glyph lookups use its activity class as the key. */
    const val VIVO_DIALER_CLASS = "com.android.dialer.TwelveKeyDialer"
    const val SETTING_THEMED_COLOR = "zeroxware_themed_icon_color"
    const val SETTING_THEMED_INVERT = "zeroxware_themed_icon_invert"

    fun renderAospThemed(
        context: Context,
        sourceDrawable: Drawable,
        size: Int,
        tint: Int?,
        inverted: Boolean,
        scale: Float,
        sourceLayer: Drawable? = null
    ): Bitmap {
        val adaptive = if (sourceDrawable is AdaptiveIconDrawable) {
            sourceDrawable
        } else {
            AdaptiveIconDrawable(ColorDrawable(Color.BLACK), InsetDrawable(sourceDrawable, 0.18f))
        }
        adaptive.setBounds(0, 0, size, size)
        val systemBackground = context.resources.getColor(0x106003a, context.theme)
        val systemForeground = context.resources.getColor(0x1060033, context.theme)
        val baseBackground = if (inverted) systemForeground else systemBackground
        val baseForeground = if (inverted) systemBackground else systemForeground
        val backgroundColor = tint?.let { blend(baseBackground, it, if (inverted) 0.22f else 0.16f) } ?: baseBackground
        val foregroundColor = tint?.let { blend(baseForeground, it, if (inverted) 0.34f else 0.26f) } ?: baseForeground
        val monochrome = getAospGlyphDrawable(context, sourceDrawable, null, size, sourceLayer)
        monochrome.colorFilter = BlendModeColorFilter(foregroundColor, BlendMode.SRC_IN)
        val result = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val checkpoint = canvas.save()
        canvas.clipPath(adaptive.iconMask)
        canvas.drawColor(backgroundColor)
        val inset = size * AdaptiveIconDrawable.getExtraInsetFraction()
        val layerSize = (size + inset * 2f) * scale.coerceIn(0.65f, 1.18f)
        val left = ((size - layerSize) / 2f).roundToInt()
        val right = (left + layerSize).roundToInt()
        monochrome.setBounds(left, left, right, right)
        monochrome.draw(canvas)
        canvas.restoreToCount(checkpoint)
        return result
    }

    fun getAospGlyphDrawable(
        context: Context,
        sourceDrawable: Drawable,
        packageName: String?,
        size: Int,
        sourceLayer: Drawable? = null
    ): Drawable {
        val googleIcon = googleSystemIcon(context, packageName)
        val source = googleIcon ?: removeEmbeddedBackground(context, sourceDrawable)
        val coreGlyph = sourceLayer ?: (if (googleIcon == null) coreSystemGlyph(context, packageName) else null)
        val adaptive = if (source is AdaptiveIconDrawable) {
            source
        } else {
            AdaptiveIconDrawable(ColorDrawable(Color.BLACK), InsetDrawable(source, 0.18f))
        }
        adaptive.setBounds(0, 0, size, size)
        val layer = coreGlyph ?: (if (Build.VERSION.SDK_INT >= 33) adaptive.monochrome else null)
        return layer ?: AospMonochromeDrawable(adaptive, size)
    }

    internal fun removeEmbeddedBackground(context: Context, drawable: Drawable): Drawable {
        if (drawable is AdaptiveIconDrawable) return drawable
        val size = 256
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(Canvas(bitmap))
        val pixels = IntArray(size * size)
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
        val bounds = opaqueBounds(pixels, size) ?: return BitmapDrawable(context.resources, bitmap)
        val samples = edgeSamples(pixels, size, bounds)
        if (samples.size < 80) return BitmapDrawable(context.resources, bitmap)
        val grouped = linkedMapOf<Int, Int>()
        samples.forEach { pixel ->
            val key = (Color.red(pixel) / 16 shl 8) or (Color.green(pixel) / 16 shl 4) or (Color.blue(pixel) / 16)
            grouped[key] = (grouped[key] ?: 0) + 1
        }
        val dominant = grouped.maxByOrNull { it.value } ?: return BitmapDrawable(context.resources, bitmap)
        val matchingSamples = samples.filter { pixel ->
            val key = (Color.red(pixel) / 16 shl 8) or (Color.green(pixel) / 16 shl 4) or (Color.blue(pixel) / 16)
            key == dominant.key
        }
        val background = Color.rgb(
            matchingSamples.sumOf { Color.red(it) } / matchingSamples.size,
            matchingSamples.sumOf { Color.green(it) } / matchingSamples.size,
            matchingSamples.sumOf { Color.blue(it) } / matchingSamples.size
        )
        val lightBackground = Color.red(background) * 0.2126f + Color.green(background) * 0.7152f + Color.blue(background) * 0.0722f > 185f
        if (dominant.value.toFloat() / samples.size < if (lightBackground) 0.28f else 0.46f) return BitmapDrawable(context.resources, bitmap)
        val tolerance = if (lightBackground) 104 else 58
        val original = pixels.copyOf()
        val visited = BooleanArray(pixels.size)
        val queue = ArrayDeque<Int>()
        edgeIndices(size, bounds).forEach { index ->
            if (!visited[index] && resemblesBackground(pixels[index], background, tolerance)) {
                visited[index] = true
                queue += index
            }
        }
        var removed = 0
        while (queue.isNotEmpty()) {
            val index = queue.removeFirst()
            removed++
            pixels[index] = Color.argb(0, Color.red(pixels[index]), Color.green(pixels[index]), Color.blue(pixels[index]))
            val x = index % size
            val y = index / size
            if (x > bounds[0]) queueBackground(index - 1, pixels, visited, background, tolerance, queue)
            if (x < bounds[2]) queueBackground(index + 1, pixels, visited, background, tolerance, queue)
            if (y > bounds[1]) queueBackground(index - size, pixels, visited, background, tolerance, queue)
            if (y < bounds[3]) queueBackground(index + size, pixels, visited, background, tolerance, queue)
        }
        val opaque = original.count { Color.alpha(it) > 48 }
        if (removed < opaque * 0.28f || removed > opaque * 0.94f) {
            return BitmapDrawable(context.resources, Bitmap.createBitmap(original, size, size, Bitmap.Config.ARGB_8888))
        }
        bitmap.setPixels(pixels, 0, size, 0, 0, size, size)
        return BitmapDrawable(context.resources, bitmap)
    }

    private fun opaqueBounds(pixels: IntArray, size: Int): IntArray? {
        var left = size
        var top = size
        var right = -1
        var bottom = -1
        pixels.forEachIndexed { index, pixel ->
            if (Color.alpha(pixel) <= 48) return@forEachIndexed
            val x = index % size
            val y = index / size
            left = minOf(left, x)
            top = minOf(top, y)
            right = maxOf(right, x)
            bottom = maxOf(bottom, y)
        }
        return if (right < left || bottom < top) null else intArrayOf(left, top, right, bottom)
    }

    private fun edgeSamples(pixels: IntArray, size: Int, bounds: IntArray): List<Int> {
        val result = arrayListOf<Int>()
        for (x in bounds[0]..bounds[2]) {
            listOf(bounds[1] * size + x, bounds[3] * size + x).forEach { index ->
                if (Color.alpha(pixels[index]) > 48) result += pixels[index]
            }
        }
        for (y in bounds[1]..bounds[3]) {
            listOf(y * size + bounds[0], y * size + bounds[2]).forEach { index ->
                if (Color.alpha(pixels[index]) > 48) result += pixels[index]
            }
        }
        return result
    }

    private fun edgeIndices(size: Int, bounds: IntArray): Set<Int> {
        val result = linkedSetOf<Int>()
        for (x in bounds[0]..bounds[2]) {
            result += bounds[1] * size + x
            result += bounds[3] * size + x
        }
        for (y in bounds[1]..bounds[3]) {
            result += y * size + bounds[0]
            result += y * size + bounds[2]
        }
        return result
    }

    private fun queueBackground(
        index: Int,
        pixels: IntArray,
        visited: BooleanArray,
        background: Int,
        tolerance: Int,
        queue: ArrayDeque<Int>
    ) {
        if (!visited[index] && resemblesBackground(pixels[index], background, tolerance)) {
            visited[index] = true
            queue += index
        }
    }

    private fun resemblesBackground(pixel: Int, background: Int, tolerance: Int): Boolean {
        if (Color.alpha(pixel) <= 48) return false
        val red = Color.red(pixel) - Color.red(background)
        val green = Color.green(pixel) - Color.green(background)
        val blue = Color.blue(pixel) - Color.blue(background)
        return red * red + green * green + blue * blue <= tolerance * tolerance
    }

    private fun opaqueColor(color: Int): Int {
        return if (Color.alpha(color) == 0) color or -0x1000000 else color
    }

    private fun colorBucket(color: Int): Int {
        return (Color.red(color) / 16 shl 8) or (Color.green(color) / 16 shl 4) or (Color.blue(color) / 16)
    }

    private fun mixChannel(background: Int, foreground: Int, amount: Double): Int {
        return (background + (foreground - background) * amount).roundToInt().coerceIn(0, 255)
    }

    internal fun googleSystemIcon(context: Context, packageName: String?): Drawable? {
        val googlePackage = when (packageName) {
            "com.android.camera" -> "com.google.android.GoogleCamera"
            "com.vivo.gallery" -> "com.google.android.apps.photos"
            "com.android.contacts" -> "com.google.android.contacts"
            VIVO_DIALER_CLASS -> "com.google.android.dialer"
            "com.android.mms" -> "com.google.android.apps.messaging"
            "com.android.BBKClock" -> "com.google.android.deskclock"
            "com.bbk.calendar" -> "com.google.android.calendar"
            "com.android.bbkcalculator" -> "com.google.android.calculator"
            "com.android.bbksoundrecorder" -> "com.google.android.apps.recorder"
            "com.vivo.email" -> "com.google.android.gm"
            "com.vivo.health" -> "com.fitbit.FitbitMobile"
            "com.bbk.appstore" -> "com.android.vending"
            else -> return null
        }
        return runCatching { context.packageManager.getApplicationIcon(googlePackage) }.getOrNull()
    }

    internal fun coreSystemGlyph(context: Context, packageName: String?): Drawable? {
        val resource = when (packageName) {
            "com.android.camera" -> R.drawable.ic_pixel_camera
            "com.vivo.gallery" -> R.drawable.ic_pixel_gallery
            "com.android.contacts" -> R.drawable.ic_pixel_contacts
            VIVO_DIALER_CLASS -> R.drawable.ic_pixel_phone
            "com.android.mms" -> R.drawable.ic_pixel_messages
            "com.android.BBKClock" -> R.drawable.ic_pixel_clock
            "com.bbk.calendar" -> R.drawable.ic_pixel_calendar
            "com.android.bbkcalculator" -> R.drawable.ic_pixel_calculator
            "com.android.bbksoundrecorder" -> R.drawable.ic_pixel_recorder
            "com.android.settings" -> R.drawable.ic_pixel_settings
            "com.vivo.weather" -> R.drawable.ic_pixel_weather
            "com.vivo.compass" -> R.drawable.ic_pixel_compass
            "com.vivo.email" -> R.drawable.ic_pixel_mail
            "com.vivo.safecenter" -> R.drawable.ic_pixel_shield
            "com.vivo.health" -> R.drawable.ic_pixel_heart
            "com.vivo.Tips" -> R.drawable.ic_pixel_lightbulb
            else -> return null
        }
        return moduleContext(context).getDrawable(resource)?.let { InsetDrawable(it, 0.29f) }
    }

    /** Inside hooked apps R.drawable ids point into the module APK, not the host's resources. */
    private fun moduleContext(context: Context): Context {
        if (context.packageName == BuildConfig.APPLICATION_ID) return context
        moduleContext?.let { return it }
        return context.createPackageContext(BuildConfig.APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY)
            .also { moduleContext = it }
    }

    @Volatile
    private var moduleContext: Context? = null

    private fun isDarkMode(context: Context): Boolean {
        return context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }

    private fun blend(first: Int, second: Int, amount: Float): Int {
        val ratio = amount.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(first) * (1f - ratio) + Color.red(second) * ratio).roundToInt(),
            (Color.green(first) * (1f - ratio) + Color.green(second) * ratio).roundToInt(),
            (Color.blue(first) * (1f - ratio) + Color.blue(second) * ratio).roundToInt()
        )
    }
}
