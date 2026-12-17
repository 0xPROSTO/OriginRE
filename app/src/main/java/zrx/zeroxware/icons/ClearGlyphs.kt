package zrx.zeroxware.icons

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import zrx.zeroxware.app.row
import zrx.zeroxware.app.t
import zrx.zeroxware.core.HookDiagnostics

/**
 * The glyphs of iOS 26's clear icons, for glass icons with iOS glyphs ([ThemedIcons.renderGlassFlux]):
 * the app's whole icon, its logo where and as large as the icon has it, in tones of white. The
 * logo is what stands apart from the icon's ground by colour (CIELAB distance): the background
 * layer of an adaptive icon, or the plate a vivo icon is drawn on. Its colours become opacities of
 * white by their lightness, the logo's strongest ink [PEAK] and its faintest [FAINTEST], so a
 * many-coloured logo keeps a white for each part (Gmail's M, Chrome's segments) and a one-colour
 * one is one tone; a logo of lightnesses close together stays close to [PEAK] ([FULL_SPREAD]).
 * Of a logo darker than its ground the colours are strongest where darkest, its greys by their
 * own lightness ([darkStrengths]: a camera's black barrel faint, its rim bright). A picture (a
 * game's art, a photo, a shaded object) has no logo apart from its ground: null for those, and
 * the themed glyph takes them. A picture the user put on an app's icon in vivo's launcher
 * ([customPicture]) is taken instead of the app's own icon.
 */
internal object ClearGlyphs {
    /** The side the 72 dp an icon shows are analysed at, at least; the thresholds below are for it. */
    private const val ANALYSIS = 288
    /** Colour distance (ΔE) from the ground under which a pixel is ground, and over which it is logo. */
    private const val CONTRAST_LOW = 6f
    private const val CONTRAST_HIGH = 20f
    /**
     * A logo of little contrast (vivo's white gear on a light grey plate) is all logo from
     * [CONTRAST_SHARE] of the distance 90 % of it keeps from the ground, not under
     * [CONTRAST_FLOOR]; pixels closer than [CONTRAST_SEEN] are ground for that. Distances are
     * counted in [DISTANCE_BINS] steps of half a unit.
     */
    private const val CONTRAST_SHARE = 0.75f
    private const val CONTRAST_FLOOR = 10f
    private const val CONTRAST_SEEN = 3f
    private const val DISTANCE_BINS = 512
    /** The opacity of a logo's strongest tone: not full white, iOS's clear glyphs are greyer. */
    private const val PEAK = 0.88f
    /** The opacity of a logo's faintest tone. */
    private const val FAINTEST = 0.28f
    /** Strengths go to tones by this power: middle ones greyer. */
    private const val MIDDLE = 1.4f
    /** A logo this much colour (by weight) is all colour: its greyish pixels are blends of its colours (Gemini's star). */
    private const val MOSTLY_COLOUR = 0.9f
    /** A logo's spread of lightness (5th to 95th percentile) under which it is one tone: plain white. */
    private const val FLAT_SPREAD = 0.08f
    /** The spread from which a logo's tones go all the way to [FAINTEST]; a narrower one stays nearer [PEAK]. */
    private const val FULL_SPREAD = 0.2f
    /** Colourfulness (CIELAB chroma) under which a pixel is grey, and over which it is colour. */
    private const val GREY_CHROMA = 8f
    private const val COLOUR_CHROMA = 24f
    /** Pixels at least this much logo hold its colours; edges are blends. Unless they are under [MIN_HALF] of it. */
    private const val HALF_LOGO = 0.5f
    private const val MIN_HALF = 0.3f
    /** A logo's greys are told from its inside, this share of the side in from its edge (fur, blends); unless under [MIN_CORE] of them. */
    private const val CORE = 0.03f
    private const val MIN_CORE = 0.25f
    /** A logo's edge, this share of the side, is blended with its ground: a grey there is as strong as the inside next to it. */
    private const val BLEND = 0.007f
    /** A logo darker than its ground by this much, on average, has its tones by [darkStrengths], its darkest colours strongest. */
    private const val DARKER = 0.08f
    /** A logo covering more of the icon than this is a picture with a ground of its own. */
    private const val MAX_COVER = 0.6f
    /** A picture's texture: more of the logo's inside than this with sharp detail ([EDGE]) ... */
    private const val MAX_TEXTURE = 0.2f
    /** ... in at least this many colours (8 levels a channel), each over [COLOUR_SHARE] of the logo. */
    private const val RICH = 15
    private const val COLOUR_SHARE = 0.003f
    /** A colour change a pixel (ΔE) that is sharp detail. */
    private const val EDGE = 12f
    /** The logo's inside: [INSIDE] px (at [ANALYSIS]) from its edge, where it is over [INSIDE_LEVEL] of 255. */
    private const val INSIDE = 4
    private const val INSIDE_LEVEL = 200
    /** Fewer inside pixels than this (at [ANALYSIS]) have no texture to tell. */
    private const val MIN_INSIDE = 100
    /**
     * A vivo plate's two models (a gradient, a flat colour) cover the logo this differently while
     * the chosen one leaves this much of the plate half-way between logo and plate: the logo is a
     * shaded object (vivo's folder, its store's bag), not a logo on a plate.
     */
    private const val COVER_GAP = 0.05f
    private const val UNSURE = 0.15f
    private const val WIDE_GAP = 0.15f
    private const val DOUBTFUL = 0.05f
    /** A logo of less weight than this (pixels at [ANALYSIS]) is nothing. */
    private const val MIN_WEIGHT = 50f
    /** Pixels at least this opaque are a vivo icon's plate. */
    private const val SOLID = 251
    /** The side a vivo icon is first drawn at, to find its plate. */
    private const val PROBE = 256
    private const val LIGHT_BINS = 256
    /** Glyphs kept in memory, in bytes: about a hundred at [ANALYSIS] (ALPHA_8, 81 KiB each). */
    private const val CACHE_BYTES = 8 * 1024 * 1024
    /** The folder of the cache directory glyphs are kept in, deflated (a few KiB each), and at most how many. */
    private const val STORE = "zeroxware-clear-glyphs"
    private const val STORE_FILES = 600
    /** Part of every kept glyph's key: changed when the glyphs are made differently, it drops the kept ones. */
    private const val MADE_BY = 7
    /** Where vivo's launcher keeps the pictures users put on icons ("edit icon"), a folder a user. */
    private const val CUSTOM_ICONS = "/data/bbkcore/icon_custom"
    /** Uids a user, to tell the user from the launcher's uid. */
    private const val PER_USER = 100_000
    /** A glyph made bigger than this is of a 2×2 icon: vivo keeps a bigger picture for those. */
    private const val CUSTOM_LARGE = 360
    /** The side vivo's picture is sampled at for [fingerprint]. */
    private const val FINGERPRINT = 24

    /**
     * The clear glyph of [component] on a white [width] x [height] picture, the 72 dp its icon
     * shows (a vivo icon's plate) over [box]: from a picture the user put on the icon in vivo's
     * launcher ([customPicture]), else from the app's own icon by day ([dayIcon]), else,
     * when that is a picture (vivo's store), from the installed Google counterpart's
     * ([SystemGlyphs.twinOf], [glyphKey]; the package manager's is vivo's themed one); for an app
     * without an icon of its own, from vivo's [original] over its [plate]. Null for vivo's live
     * icons ([FluxIcons.LIVE_ICONS]: vivo draws their hands and date) and for pictures.
     */
    fun render(context: Context, component: ComponentName, glyphKey: String?, width: Int, height: Int, box: RectF, original: Bitmap, plate: Rect): Bitmap? {
        if (component.packageName in FluxIcons.LIVE_ICONS) return null
        val size = analysedSize(box)
        val custom = runCatching { customPicture(component, size) }.getOrNull()
        val activity = runCatching { context.packageManager.getActivityInfo(component, PackageManager.MATCH_DISABLED_COMPONENTS) }.getOrNull()
        // A tall or wide icon's glyph goes into a square of its shorter side ([box]): vivo's picture
        // is read over that square at the plate's centre, not shrunk until all the plate fits into it
        // (a 1×2 shortcut's picture came out at some 40 % of the glyph's size).
        val side = min(plate.width(), plate.height())
        val square = Rect(plate.centerX() - side / 2, plate.centerY() - side / 2, plate.centerX() - side / 2 + side, plate.centerY() - side / 2 + side)
        // Without an icon of its own (a pinned shortcut to a component that is not there, or has no
        // icon, as Vector's in the shell), the glyph is made from vivo's picture: it is kept by that
        // picture too. Kept by the component alone, a shortcut's big glyph stayed as vivo's picture first drew it.
        val picture = custom?.let { "${it.name}@${it.lastModified()}" }
            ?: if ((activity?.iconResource ?: 0) == 0) runCatching { "vivo's ${fingerprint(original, square)}" }
                .onFailure { HookDiagnostics.event("ClearGlyphs", "CALLBACK_ERROR", "vivo's picture of ${component.flattenToShortString()}", it) }.getOrNull() else null
        val glyph = cached(context, component, size, picture) {
            val notes = StringBuilder()
            val started = SystemClock.uptimeMillis()
            if (custom != null) {
                val made = runCatching { customTones(custom, size, notes) }.getOrNull()
                HookDiagnostics.event("ClearGlyphs", if (made != null) "GLYPH" else "THEMED",
                    "${component.flattenToShortString()} $size px ${notes}${SystemClock.uptimeMillis() - started} ms")
                if (made != null) return@cached made
            }
            val own = activity?.let { runCatching { dayIcon(context, it.applicationInfo, it.iconResource) }.getOrNull() }
            val made = (if (own != null) analyse(own, size, notes) else plated(drawn(original, square, size), size, notes.append("vivo's picture: ")))
                ?: SystemGlyphs.twinOf(glyphKey)?.let { twin ->
                    runCatching { context.packageManager.getApplicationInfo(twin, PackageManager.MATCH_DISABLED_COMPONENTS) }.getOrNull()
                        ?.let { dayIcon(context, it, it.icon) }
                }?.let { analyse(it, size, notes.append("| twin: ")) }
            HookDiagnostics.event("ClearGlyphs", if (made != null) "GLYPH" else "THEMED",
                "${component.flattenToShortString()} $size px ${notes}${SystemClock.uptimeMillis() - started} ms")
            made
        } ?: return null
        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        plainCanvas(result).drawBitmap(glyph, null, box, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { color = Color.WHITE })
        return result
    }

    /**
     * The picture the user put on [component]'s icon in vivo's launcher, while it is on. vivo keeps
     * it square, a size for each span, as `<class or package>_<span>_1.png` in the user's folder of
     * [CUSTOM_ICONS], and renames it `_0` when the user turns it off
     * (`IconRedrawManager.getCustomIconBitmap`). The 2×2 one for a glyph over [CUSTOM_LARGE].
     */
    private fun customPicture(component: ComponentName, size: Int): File? {
        val folder = File(CUSTOM_ICONS, (android.os.Process.myUid() / PER_USER).toString())
        val span = if (size > CUSTOM_LARGE) "2x2" else "1x1"
        return listOf(component.className, component.packageName).map { File(folder, "${it}_${span}_1.png") }.firstOrNull { it.isFile }
    }

    /** The tones of a picture the user put on an icon ([customPicture]): a plate filling the square. */
    private fun customTones(file: File, size: Int, notes: StringBuilder): ByteArray? {
        notes.append("vivo's custom picture ").append(file.name).append(' ')
        val picture = BitmapFactory.decodeFile(file.path) ?: return null.also { notes.append("unreadable ") }
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        plainCanvas(bitmap).drawBitmap(picture, null, Rect(0, 0, size, size), Paint(Paint.FILTER_BITMAP_FLAG))
        picture.recycle()
        return plated(IconArt.pixelsOf(bitmap).also { bitmap.recycle() }, size, notes)
    }

    /**
     * An app's icon [id] straight from its resources, before vivo themes it, and its day one: an
     * app may keep another icon for the night, and iOS makes the clear look from the light icon.
     */
    private fun dayIcon(context: Context, app: ApplicationInfo, id: Int): Drawable? {
        if (id == 0) return null
        val day = Configuration(context.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
        }
        return context.packageManager.getResourcesForApplication(app, day).getDrawableForDensity(id, DisplayMetrics.DENSITY_XXXHIGH, null)
    }

    private val glyphs = object : LruCache<String, Any>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Any): Int = (value as? Bitmap)?.allocationByteCount ?: 1
    }

    /** A kept "no glyph": the themed glyph takes the app. */
    private val NONE = Any()

    /**
     * The glyph of [component] at [size], made by [make] (its tones, a byte a pixel) once for the
     * installed version of the app and the user's [picture] on it, if any: kept in memory, and on disk ([STORE]), so the launcher's
     * restarts read them instead of making them again, about 20 ms an app on its main thread.
     */
    private fun cached(context: Context, component: ComponentName, size: Int, picture: String?, make: () -> ByteArray?): Bitmap? {
        val app = runCatching { context.packageManager.getPackageInfo(component.packageName, 0) }.getOrNull()
        // An update changes the version, or at least the time the app was installed at; a picture of the user's, its name and time.
        val key = "$MADE_BY|${component.flattenToShortString()}|$size|${app?.longVersionCode}|${app?.lastUpdateTime}|$picture"
        glyphs.get(key)?.let { return it as? Bitmap }
        val file = File(File(context.cacheDir, STORE), name(key))
        val tones = when (val kept = read(file, size)) {
            null -> make().also { write(file, it) }
            NONE -> null
            else -> kept as ByteArray
        }
        val glyph = tones?.let { mask(it, size) }
        glyphs.put(key, glyph ?: NONE)
        return glyph
    }

    /** A glyph [write] kept in [file]: its tones, [NONE], or null when there is none. */
    private fun read(file: File, size: Int): Any? = runCatching {
        if (!file.isFile) return null
        val packed = file.readBytes()
        if (packed.isEmpty()) return NONE
        val tones = ByteArray(size * size)
        val inflater = Inflater()
        try {
            inflater.setInput(packed)
            var at = 0
            while (at < tones.size && !inflater.finished()) {
                val read = inflater.inflate(tones, at, tones.size - at)
                if (read == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                at += read
            }
            if (at != tones.size) return null
        } finally {
            inflater.end()
        }
        tones
    }.getOrNull()

    /** Keeps [tones] (null: no glyph, an empty file) in [file], deflated; the store keeps under [STORE_FILES] files, the oldest going first. */
    private fun write(file: File, tones: ByteArray?) {
        runCatching {
            val dir = file.parentFile ?: return
            dir.mkdirs()
            dir.listFiles()?.takeIf { it.size >= STORE_FILES }?.sortedBy { it.lastModified() }?.take(STORE_FILES / 2)?.forEach { it.delete() }
            val packed = if (tones == null) ByteArray(0) else deflate(tones)
            val temp = File(dir, "${file.name}.${android.os.Process.myTid()}.tmp")
            temp.writeBytes(packed)
            if (!temp.renameTo(file)) temp.delete()
        }
    }

    private fun deflate(bytes: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            deflater.setInput(bytes)
            deflater.finish()
            val out = ByteArrayOutputStream(bytes.size / 8)
            val chunk = ByteArray(8192)
            while (!deflater.finished()) out.write(chunk, 0, deflater.deflate(chunk))
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun name(key: String): String =
        MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { String.format(Locale.ROOT, "%02x", it) }

    /** The side a glyph over [box] is made at: [ANALYSIS], or the box's when bigger (2×2 icons), in steps of 4. */
    private fun analysedSize(box: RectF): Int = (max(ANALYSIS, ceil(max(box.width(), box.height())).toInt()) + 3) / 4 * 4

    /** [icon]'s tones: from its layers when it has them, else from the plate it is drawn on. Its classes go to [notes]. */
    private fun analyse(icon: Drawable, size: Int, notes: StringBuilder): ByteArray? {
        notes.append(icon.javaClass.simpleName).append(' ')
        if (icon !is AdaptiveIconDrawable) return plated(onPlate(icon, size), size, notes)
        notes.append("fg ").append(icon.foreground?.javaClass?.simpleName).append(" bg ").append(icon.background?.javaClass?.simpleName).append(' ')
        return layered(icon, size, notes)
    }

    /**
     * An adaptive icon: its foreground where it stands apart from the background layer under it.
     * A foreground without a background carries a plate of its own (SBPay's).
     */
    private fun layered(icon: AdaptiveIconDrawable, size: Int, notes: StringBuilder): ByteArray? {
        val front = layer(icon.foreground ?: return null, size)
        val back = icon.background?.let { layer(it, size) } ?: return plated(front, size, notes.append("foreground: "))
        val glyph = lab(front)
        val ground = lab(back)
        val n = size * size
        val distance = distances(glyph, ground)
        val contrast = contrastOf(front, distance)
        val visible = FloatArray(n)
        val under = FloatArray(n)
        var sum = 0f
        for (i in 0 until n) {
            under[i] = ground.l[i] / 100f
            val a = (front[i] ushr 24) / 255f
            if (a <= 0f) continue
            visible[i] = a * standsApart(distance[i], contrast)
            sum += visible[i]
        }
        notes.append("layers ")
        return toned(front, glyph, visible, under, size, sum / n, notes)
    }

    /** One 108 dp [layer] of an adaptive icon, its middle 72 dp over [size], as the icon shows it. */
    private fun layer(layer: Drawable, size: Int): IntArray {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val extra = size / 4
        layer.setBounds(-extra, -extra, size + extra, size + extra)
        layer.draw(plainCanvas(bitmap))
        return IconArt.pixelsOf(bitmap).also { bitmap.recycle() }
    }

    /** An icon drawn on a plate of its own (vivo's apps), its plate over [size]; null for a bare logo. */
    private fun onPlate(icon: Drawable, size: Int): IntArray? {
        val probe = Bitmap.createBitmap(PROBE, PROBE, Bitmap.Config.ARGB_8888)
        icon.setBounds(0, 0, PROBE, PROBE)
        icon.draw(plainCanvas(probe))
        val solid = IconArt.box(IconArt.pixelsOf(probe), PROBE, SOLID)?.rect
        probe.recycle()
        if (solid == null || solid.width() < PROBE / 2 || solid.height() < PROBE / 2) return null
        val k = size / max(solid.width(), solid.height()).toFloat()
        val left = (size / 2f - solid.exactCenterX() * k).roundToInt()
        val top = (size / 2f - solid.exactCenterY() * k).roundToInt()
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        icon.setBounds(left, top, left + (PROBE * k).roundToInt(), top + (PROBE * k).roundToInt())
        icon.draw(plainCanvas(bitmap))
        return IconArt.pixelsOf(bitmap).also { bitmap.recycle() }
    }

    /** What vivo's [original] shows over its [plate], coarsely: the same picture gives the same text again. */
    private fun fingerprint(original: Bitmap, plate: Rect): String {
        val bitmap = Bitmap.createBitmap(FINGERPRINT, FINGERPRINT, Bitmap.Config.ARGB_8888)
        plainCanvas(bitmap).drawBitmap(original, plate, Rect(0, 0, FINGERPRINT, FINGERPRINT), Paint(Paint.FILTER_BITMAP_FLAG))
        val pixels = IconArt.pixelsOf(bitmap).also { bitmap.recycle() }
        val bytes = ByteBuffer.allocate(pixels.size * 4)
        // Six bits a channel: a resampling's last bits do not make another picture.
        pixels.forEach { bytes.putInt(it and 0xFCFCFCFC.toInt()) }
        return MessageDigest.getInstance("SHA-1").digest(bytes.array()).take(10).joinToString("") { String.format(Locale.ROOT, "%02x", it) }
    }

    /** vivo's [original] icon, its [plate] over [size]. */
    private fun drawn(original: Bitmap, plate: Rect, size: Int): IntArray {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val k = size / max(plate.width(), plate.height()).toFloat()
        val halfW = plate.width() * k / 2f
        val halfH = plate.height() * k / 2f
        plainCanvas(bitmap).drawBitmap(original, plate, RectF(size / 2f - halfW, size / 2f - halfH, size / 2f + halfW, size / 2f + halfH), Paint(Paint.FILTER_BITMAP_FLAG))
        return IconArt.pixelsOf(bitmap).also { bitmap.recycle() }
    }

    /**
     * A canvas on [bitmap] that vivo's dark mode leaves alone. In the dark launcher vivo recolours
     * what any canvas draws, an offscreen one's too: a light picture or paint comes out dark, and
     * a vector's light paths are rewritten dark in the state its copies share
     * (`VectorDrawable.convertPathInNightMode`), so white logos turn black. vivo's own
     * `Bitmap.createBitmap` keeps a copy's colours by `setNightMode(0)` on its canvas; so does this.
     */
    private fun plainCanvas(bitmap: Bitmap): Canvas =
        Canvas(bitmap).also { canvas -> canvasNightMode?.let { runCatching { it.invoke(canvas, 0) } } }

    private val canvasNightMode: Method? by lazy {
        runCatching { Canvas::class.java.getMethod("setNightMode", Int::class.javaPrimitiveType) }
            .also { HookDiagnostics.event("ClearGlyphs", "NIGHT_MODE", "Canvas.setNightMode ${if (it.isSuccess) "found" else "missing"}") }
            .getOrNull()
    }

    /** The plate's box (inclusive), and whether ([x], [y]) is in its rim [width] wide. */
    private class Rim(val top: Int, val bottom: Int, val left: Int, val right: Int) {
        fun holds(x: Int, y: Int, width: Int) = y !in top + width..bottom - width || x !in left + width..right - width
    }

    /**
     * An icon on a plate of its own (vivo's apps), the plate over the square: the logo is what
     * stands apart from the plate, taken as a gradient fitted to its rim or as its rim's commonest
     * colour, whichever leaves fewer pixels half-way between the two (a logo's edges are sharp, a
     * gradient taken for a flat plate is not) and less logo. Null when the two disagree while the
     * chosen one is unsure ([UNSURE]): shaded objects, like vivo's folder and its store's bag.
     */
    private fun plated(pixels: IntArray?, size: Int, notes: StringBuilder): ByteArray? {
        if (pixels == null) return null.also { notes.append("no plate ") }
        var top = size
        var bottom = -1
        var left = size
        var right = -1
        var area = 0
        for (y in 0 until size) for (x in 0 until size) {
            val alpha = pixels[y * size + x] ushr 24
            if (alpha >= 128) area++
            if (alpha < SOLID) continue
            if (y < top) top = y
            if (y > bottom) bottom = y
            if (x < left) left = x
            if (x > right) right = x
        }
        if (bottom < 0) return null.also { notes.append("no plate ") }
        val rim = Rim(top, bottom, left, right)
        val glyph = lab(pixels)
        val flat = rimColour(pixels, size, rim) ?: return null
        val fitted = rimGradient(pixels, size, rim) ?: return null
        val byColour = split(pixels, glyph, lab(intArrayOf(flat)), area)
        val byGradient = split(pixels, glyph, lab(fitted), area)
        val chosen = if (byGradient.half + 0.1f * byGradient.cover <= byColour.half + 0.1f * byColour.cover) byGradient else byColour
        val gap = abs(byGradient.cover - byColour.cover)
        notes.append("plate ").append(if (chosen === byGradient) "gradient" else "colour")
            .append(" half ").append(fmt(chosen.half)).append(" gap ").append(fmt(gap)).append(' ')
        if (chosen.half > UNSURE && gap > COVER_GAP || gap > WIDE_GAP && chosen.half > DOUBTFUL) return null.also { notes.append("unsure ") }
        return toned(pixels, glyph, chosen.visible, chosen.under, size, chosen.cover, notes)
    }

    private inline fun forRim(pixels: IntArray, size: Int, rim: Rim, width: Int, action: (Int, Int, Int) -> Unit) {
        for (y in rim.top..rim.bottom) for (x in rim.left..rim.right) {
            if (!rim.holds(x, y, width)) continue
            val c = pixels[y * size + x]
            if (c ushr 24 >= SOLID) action(x, y, c)
        }
    }

    /** The commonest colour, in steps of 8, of the plate's solid rim, 3/20 of its side wide. */
    private fun rimColour(pixels: IntArray, size: Int, rim: Rim): Int? {
        val width = 3 * max(2, (rim.bottom - rim.top) / 20)
        val counts = IntArray(1 shl 15)
        forRim(pixels, size, rim, width) { _, _, c -> counts[step8(c)]++ }
        var best = -1
        var most = 0
        for (k in counts.indices) if (counts[k] > most) {
            most = counts[k]
            best = k
        }
        if (best < 0) return null
        var r = 0L
        var g = 0L
        var b = 0L
        forRim(pixels, size, rim, width) { _, _, c ->
            if (step8(c) == best) {
                r += c shr 16 and 0xFF
                g += c shr 8 and 0xFF
                b += c and 0xFF
            }
        }
        return Color.rgb(((r + most / 2) / most).toInt(), ((g + most / 2) / most).toInt(), ((b + most / 2) / most).toInt())
    }

    private fun step8(c: Int) = (c shr 19 and 0x1F shl 10) or (c shr 11 and 0x1F shl 5) or (c shr 3 and 0x1F)

    /**
     * The plate's colour at every pixel: a plane fitted by least squares to its solid rim, 1/16 of
     * its side wide, then twice more to the 60 % of the rim it fits best (not the logo where it
     * reaches the rim).
     */
    private fun rimGradient(pixels: IntArray, size: Int, rim: Rim): IntArray? {
        val width = max(2, (rim.bottom - rim.top) / 16)
        var count = 0
        forRim(pixels, size, rim, width) { _, _, _ -> count++ }
        if (count < 3) return null
        val xs = FloatArray(count)
        val ys = FloatArray(count)
        val colours = IntArray(count)
        var j = 0
        forRim(pixels, size, rim, width) { x, y, c ->
            xs[j] = x / size.toFloat()
            ys[j] = y / size.toFloat()
            colours[j] = c
            j++
        }
        val keep = BooleanArray(count) { true }
        val misfit = FloatArray(count)
        var plane = fit(xs, ys, colours, keep) ?: return null
        for (round in 0 until 3) {
            if (round > 0) plane = fit(xs, ys, colours, keep) ?: return null
            for (i in 0 until count) {
                var d = 0.0
                for (ch in 0..2) {
                    val e = plane[ch][0] + plane[ch][1] * xs[i] + plane[ch][2] * ys[i] - (colours[i] shr (16 - 8 * ch) and 0xFF)
                    d += e * e
                }
                misfit[i] = sqrt(d).toFloat()
            }
            if (keep.count { it } > 30) {
                val limit = quantile(misfit, 0.6f)
                for (i in 0 until count) keep[i] = misfit[i] <= limit
            }
        }
        val (red, green, blue) = plane
        return IntArray(size * size) { i ->
            val x = (i % size) / size.toFloat()
            val y = (i / size) / size.toFloat()
            Color.rgb(planeAt(red, x, y), planeAt(green, x, y), planeAt(blue, x, y))
        }
    }

    private fun planeAt(c: DoubleArray, x: Float, y: Float) = (c[0] + c[1] * x + c[2] * y).roundToInt().coerceIn(0, 255)

    /** The least-squares plane c0 + c1 x + c2 y of each channel over the [keep]-ed points; null when they lie on a line. */
    private fun fit(xs: FloatArray, ys: FloatArray, colours: IntArray, keep: BooleanArray): Array<DoubleArray>? {
        val m = DoubleArray(9)
        val v = Array(3) { DoubleArray(3) }
        for (i in xs.indices) {
            if (!keep[i]) continue
            val x = xs[i].toDouble()
            val y = ys[i].toDouble()
            m[0] += 1.0; m[1] += x; m[2] += y; m[4] += x * x; m[5] += x * y; m[8] += y * y
            for (ch in 0..2) {
                val c = (colours[i] shr (16 - 8 * ch) and 0xFF).toDouble()
                v[ch][0] += c; v[ch][1] += c * x; v[ch][2] += c * y
            }
        }
        m[3] = m[1]; m[6] = m[2]; m[7] = m[5]
        val det = det3(m)
        if (abs(det) < 1e-9) return null
        // Cramer's rule: each unknown's column swapped for the channel's sums.
        return Array(3) { ch ->
            DoubleArray(3) { k -> det3(DoubleArray(9) { e -> if (e % 3 == k) v[ch][e / 3] else m[e] }) / det }
        }
    }

    private fun det3(m: DoubleArray) =
        m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])

    /** The [share] quantile of [values], linearly between neighbours as numpy has it. */
    private fun quantile(values: FloatArray, share: Float): Float {
        val sorted = values.copyOf().apply { sort() }
        val at = share * (sorted.size - 1)
        val below = floor(at).toInt()
        val above = min(below + 1, sorted.size - 1)
        return sorted[below] + (sorted[above] - sorted[below]) * (at - below)
    }

    /** A logo against a ground: each pixel's share of logo, the ground's lightness under it, the logo's cover of the plate and how much of it is half-way. */
    private class Split(val visible: FloatArray, val under: FloatArray, val cover: Float, val half: Float)

    /** [pixels] against a [ground] of one colour, or one a pixel, over a plate of [area] pixels. */
    private fun split(pixels: IntArray, glyph: Lab, ground: Lab, area: Int): Split {
        val n = pixels.size
        val each = ground.l.size == n
        val distance = distances(glyph, ground)
        val contrast = contrastOf(pixels, distance)
        val visible = FloatArray(n)
        val under = FloatArray(n)
        var sum = 0f
        var half = 0
        for (i in 0 until n) {
            val g = if (each) i else 0
            under[i] = ground.l[g] / 100f
            val a = (pixels[i] ushr 24) / 255f
            if (a <= 0f) continue
            val v = a * standsApart(distance[i], contrast)
            visible[i] = v
            sum += v
            if (v > 0.1f && v < 0.9f) half++
        }
        return Split(visible, under, sum / area, half / area.toFloat())
    }

    /**
     * The logo ([visible]: each pixel's share of logo) in tones of white by its lightness, a byte
     * of opacity a pixel: the strongest ink (the lightest, or as [darkStrengths] has it for a logo
     * darker than its ground) [PEAK], the faintest [FAINTEST] (nearer [PEAK] for lightnesses close
     * together), one flat tone [PEAK]. Null for a picture: one covering over [MAX_COVER] of the
     * icon, or textured in many colours.
     */
    private fun toned(pixels: IntArray, glyph: Lab, visible: FloatArray, under: FloatArray, size: Int, cover: Float, notes: StringBuilder): ByteArray? {
        notes.append("cover ").append(fmt(cover)).append(' ')
        if (cover > MAX_COVER) return null.also { notes.append("picture ") }
        val n = size * size
        val scale = n / (ANALYSIS * ANALYSIS).toFloat()
        val histogram = DoubleArray(LIGHT_BINS)
        var total = 0.0
        var light = 0.0
        var ground = 0.0
        for (i in 0 until n) {
            val v = visible[i]
            if (v <= 0f) continue
            val l = glyph.l[i] / 100f
            histogram[bin(l)] += v.toDouble()
            total += v
            light += l * v
            ground += under[i] * v
        }
        if (total < MIN_WEIGHT * scale) return null.also { notes.append("empty ") }
        val low = percentile(histogram, total, 0.05)
        val high = percentile(histogram, total, 0.95)
        val spread = high - low
        val darker = light / total < ground / total - DARKER
        notes.append(if (darker) "darker" else "lighter").append(" spread ").append(fmt(spread)).append(' ')
        // The tones' range: none for one tone (all PEAK), all of PEAK - FAINTEST from FULL_SPREAD on.
        val range = (PEAK - FAINTEST) * ((spread - FLAT_SPREAD) / (FULL_SPREAD - FLAT_SPREAD)).coerceIn(0f, 1f)
        val strengths = if (darker && range > 0f) darkStrengths(glyph, visible, size, notes) else null
        val alpha = FloatArray(n)
        for (i in 0 until n) {
            val v = visible[i]
            if (v <= 0f) continue
            val strength = when {
                range <= 0f -> 1f
                strengths != null -> strengths[i]
                else -> ((glyph.l[i] / 100f - low) / spread).coerceIn(0f, 1f)
            }
            alpha[i] = min(1f, v * (PEAK - range * (1f - strength.pow(MIDDLE))))
        }
        val colours = colours(pixels, alpha)
        notes.append("colours ").append(colours).append(' ')
        if (colours >= RICH) {
            val texture = texture(glyph, visible, size)
            notes.append("texture ").append(fmt(texture)).append(' ')
            if (texture > MAX_TEXTURE) return null.also { notes.append("picture ") }
        }
        return ByteArray(n) { (alpha[it] * 255f + 0.5f).toInt().toByte() }
    }

    /**
     * How strong each pixel of a logo darker than its ground is, 0 faintest .. 1 strongest. Its
     * colours by darkness among them: the darkest colour strongest (Gmail's M, Chrome's segments).
     * Its greys by their own lightness when they are greys of several levels: a camera's black
     * barrel faint and its light rim strong, as iOS draws its camera. A part of one grey is as
     * strong as the logo is grey: a black logo full, a black stroke in a red one (Chrome's label
     * strip, an umbrella's handle) faint. Edges are blends: the colours are told by the pixels at
     * least [HALF_LOGO] logo, the greys by the logo's inside ([CORE]), and a grey at the logo's
     * edge ([BLEND]) is as strong as the inside next to it, not by the lighter blend (a black ring
     * on a white plate would get a white outline).
     */
    private fun darkStrengths(glyph: Lab, visible: FloatArray, size: Int, notes: StringBuilder): FloatArray {
        val n = size * size
        val colour = FloatArray(n)
        var all = 0.0
        var halfOrMore = 0.0
        for (i in 0 until n) {
            val v = visible[i]
            if (v <= 0f) continue
            val t = ((sqrt(glyph.a[i] * glyph.a[i] + glyph.b[i] * glyph.b[i]) - GREY_CHROMA) / (COLOUR_CHROMA - GREY_CHROMA)).coerceIn(0f, 1f)
            colour[i] = t * t * (3f - 2f * t)
            all += v
            if (v >= HALF_LOGO) halfOrMore += v
        }
        val edgesAside = halfOrMore >= MIN_HALF * all
        var solid = 0.0
        var solidColour = 0.0
        for (i in 0 until n) {
            val v = visible[i]
            if (v <= 0f || edgesAside && v < HALF_LOGO) continue
            solid += v
            solidColour += v * colour[i]
        }
        if (solid > 0.0 && solidColour >= MOSTLY_COLOUR * solid) colour.fill(1f)
        val core = erode(IntArray(n) { (visible[it] * 255f).toInt() }, size, max(1, (CORE * size).roundToInt()))
        val colours = DoubleArray(LIGHT_BINS)
        val greys = DoubleArray(LIGHT_BINS)
        val insideGreys = DoubleArray(LIGHT_BINS)
        var weight = 0.0
        var colourWeight = 0.0
        var greyWeight = 0.0
        var insideWeight = 0.0
        for (i in 0 until n) {
            val v = visible[i]
            if (v <= 0f || edgesAside && v < HALF_LOGO) continue
            val k = bin(glyph.l[i] / 100f)
            val c = (v * colour[i]).toDouble()
            val g = v - c
            weight += v
            colours[k] += c
            colourWeight += c
            greys[k] += g
            greyWeight += g
            if (core[i] >= 128) {
                insideGreys[k] += g
                insideWeight += g
            }
        }
        val share = if (weight > 0.0) (colourWeight / weight).toFloat() else 0f
        val darkest = if (colourWeight > 0.0) percentile(colours, colourWeight, 0.05) else 0f
        val lightest = if (colourWeight > 0.0) percentile(colours, colourWeight, 0.95) else 0f
        val inside = insideWeight >= MIN_CORE * greyWeight
        val greyLow = if (greyWeight > 0.0) percentile(if (inside) insideGreys else greys, if (inside) insideWeight else greyWeight, 0.05) else 0f
        val greyHigh = if (greyWeight > 0.0) percentile(if (inside) insideGreys else greys, if (inside) insideWeight else greyWeight, 0.95) else 0f
        val colourSpread = lightest - darkest
        val greySpread = greyHigh - greyLow
        notes.append("colour ").append(fmt(share)).append(" greys ").append(fmt(greySpread)).append(' ')
        val byGrey = FloatArray(n) { i -> if (greySpread < FLAT_SPREAD) 1f - share else ((glyph.l[i] / 100f - greyLow) / greySpread).coerceIn(0f, 1f) }
        if (greySpread >= FLAT_SPREAD) {
            val blend = max(1, (BLEND * size).roundToInt())
            val inner = erode(IntArray(n) { (visible[it] * 255f).toInt() }, size, blend)
            val nextInside = erode(IntArray(n) { if (inner[it] >= 128 && colour[it] < 0.5f) (byGrey[it] * 255f).toInt() else 255 }, size, blend + 1)
            for (i in 0 until n) if (visible[i] > 0f && inner[i] < 128) byGrey[i] = min(byGrey[i], nextInside[i] / 255f)
        }
        return FloatArray(n) { i ->
            if (visible[i] <= 0f) return@FloatArray 0f
            val byColour = if (colourSpread < FLAT_SPREAD) 1f else ((lightest - glyph.l[i] / 100f) / colourSpread).coerceIn(0f, 1f)
            colour[i] * byColour + (1f - colour[i]) * byGrey[i]
        }
    }

    private fun bin(light: Float) = (light * (LIGHT_BINS - 1) + 0.5f).toInt().coerceIn(0, LIGHT_BINS - 1)

    /** The lightness under which [share] of the histogram's weight lies. */
    private fun percentile(histogram: DoubleArray, total: Double, share: Double): Float {
        var sum = 0.0
        for (k in histogram.indices) {
            sum += histogram[k]
            if (sum >= share * total) return k / (LIGHT_BINS - 1f)
        }
        return 1f
    }

    /** How many colours (8 levels a channel) hold over [COLOUR_SHARE] of the logo's weight each. */
    private fun colours(pixels: IntArray, alpha: FloatArray): Int {
        val sums = DoubleArray(512)
        var total = 0.0
        for (i in pixels.indices) {
            val w = alpha[i]
            if (w <= 0f) continue
            val c = pixels[i]
            sums[(c shr 21 and 7 shl 6) or (c shr 13 and 7 shl 3) or (c shr 5 and 7)] += w.toDouble()
            total += w
        }
        return sums.count { it > COLOUR_SHARE * total }
    }

    /**
     * The share of the logo's inside ([INSIDE] px in from its edge at [ANALYSIS]) with sharp
     * detail: a colour change over [EDGE] a pixel, across a pixel either side (one side at the
     * edge of the square; more pixels on a bigger square, the same span). A picture's is high, a
     * logo's (flat, or a gradient) low.
     */
    private fun texture(glyph: Lab, visible: FloatArray, size: Int): Float {
        val n = size * size
        val ratio = size / ANALYSIS.toFloat()
        val inside = erode(IntArray(n) { (visible[it] * 255f).toInt() }, size, max(1, (INSIDE * ratio).roundToInt()))
        val step = max(1, ratio.roundToInt())
        var count = 0
        var sharp = 0
        for (y in 0 until size) for (x in 0 until size) {
            if (inside[y * size + x] <= INSIDE_LEVEL) continue
            count++
            val x0 = max(0, x - step)
            val x1 = min(size - 1, x + step)
            val y0 = max(0, y - step)
            val y1 = min(size - 1, y + step)
            val change = slope(glyph.l, size, x, y, x0, x1, y0, y1, step) + slope(glyph.a, size, x, y, x0, x1, y0, y1, step) +
                slope(glyph.b, size, x, y, x0, x1, y0, y1, step)
            if (change > EDGE * EDGE) sharp++
        }
        return if (count > MIN_INSIDE * ratio * ratio) sharp / count.toFloat() else 0f
    }

    /** The squared change of channel [c] at ([x], [y]), as numpy's gradient has it on the analysed square. */
    private fun slope(c: FloatArray, size: Int, x: Int, y: Int, x0: Int, x1: Int, y0: Int, y1: Int, step: Int): Float {
        val dx = (c[y * size + x1] - c[y * size + x0]) * step / (x1 - x0)
        val dy = (c[y1 * size + x] - c[y0 * size + x]) * step / (y1 - y0)
        return dx * dx + dy * dy
    }

    /** The least of [level] in the square [radius] around each pixel, edge pixels repeated past the edge (PIL's MinFilter). */
    private fun erode(level: IntArray, size: Int, radius: Int): IntArray {
        val rows = IntArray(level.size)
        for (y in 0 until size) {
            val row = y * size
            for (x in 0 until size) {
                var least = 255
                for (dx in -radius..radius) least = min(least, level[row + (x + dx).coerceIn(0, size - 1)])
                rows[row + x] = least
            }
        }
        val out = IntArray(level.size)
        for (y in 0 until size) for (x in 0 until size) {
            var least = 255
            for (dy in -radius..radius) least = min(least, rows[(y + dy).coerceIn(0, size - 1) * size + x])
            out[y * size + x] = least
        }
        return out
    }

    /** [tones] (a byte of opacity a pixel) as an ALPHA_8 bitmap, drawn in its paint's colour. */
    private fun mask(tones: ByteArray, size: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ALPHA_8)
        val stride = bitmap.rowBytes
        val rows = if (stride == size) tones else ByteArray(stride * size).also { for (y in 0 until size) System.arraycopy(tones, y * size, it, y * stride, size) }
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(rows))
        return bitmap
    }

    /** CIELAB (D65) of a picture's pixels, their alpha aside. */
    private class Lab(val l: FloatArray, val a: FloatArray, val b: FloatArray)

    private fun lab(pixels: IntArray): Lab {
        val n = pixels.size
        val l = FloatArray(n)
        val a = FloatArray(n)
        val b = FloatArray(n)
        for (i in 0 until n) {
            val c = pixels[i]
            val red = LINEAR[c shr 16 and 0xFF]
            val green = LINEAR[c shr 8 and 0xFF]
            val blue = LINEAR[c and 0xFF]
            val fx = labRoot((red * 0.4124f + green * 0.3576f + blue * 0.1805f) / 0.95047f)
            val fy = labRoot(red * 0.2126f + green * 0.7152f + blue * 0.0722f)
            val fz = labRoot((red * 0.0193f + green * 0.1192f + blue * 0.9505f) / 1.08883f)
            l[i] = 116f * fy - 16f
            a[i] = 500f * (fx - fy)
            b[i] = 200f * (fy - fz)
        }
        return Lab(l, a, b)
    }

    /** Each pixel's colour distance (ΔE) from [ground], one colour or one a pixel. */
    private fun distances(glyph: Lab, ground: Lab): FloatArray {
        val each = ground.l.size == glyph.l.size
        return FloatArray(glyph.l.size) { i ->
            val g = if (each) i else 0
            val dl = glyph.l[i] - ground.l[g]
            val da = glyph.a[i] - ground.a[g]
            val db = glyph.b[i] - ground.b[g]
            sqrt(dl * dl + da * da + db * db)
        }
    }

    /**
     * The distance over which a pixel of [pixels] is all logo: [CONTRAST_HIGH], or less for a
     * logo of little contrast ([CONTRAST_SHARE] of the distance 90 % of its opaque pixels past
     * [CONTRAST_SEEN] keep), not under [CONTRAST_FLOOR].
     */
    private fun contrastOf(pixels: IntArray, distance: FloatArray): Float {
        val counts = IntArray(DISTANCE_BINS)
        var count = 0
        for (i in pixels.indices) {
            if (pixels[i] ushr 24 < 128 || distance[i] <= CONTRAST_SEEN) continue
            counts[min(DISTANCE_BINS - 1, (distance[i] * 2f).toInt())]++
            count++
        }
        if (count < MIN_WEIGHT * pixels.size / (ANALYSIS * ANALYSIS).toFloat()) return CONTRAST_HIGH
        var sum = 0
        for (k in counts.indices) {
            sum += counts[k]
            if (sum >= 0.9f * count) return (CONTRAST_SHARE * (k + 0.5f) / 2f).coerceIn(CONTRAST_FLOOR, CONTRAST_HIGH)
        }
        return CONTRAST_HIGH
    }

    /** How far a pixel [distance] from the ground stands apart from it, for a logo of [contrast]: 0 ground .. 1 logo. */
    private fun standsApart(distance: Float, contrast: Float): Float {
        val low = contrast * (CONTRAST_LOW / CONTRAST_HIGH)
        val t = ((distance - low) / (contrast - low)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** sRGB to linear light, by channel value. */
    private val LINEAR = FloatArray(256) {
        val c = it / 255f
        if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
    }

    private const val ROOT_STEPS = 4096
    /** CIELAB's f(t), the cube root with its linear foot, over 0..1 in [ROOT_STEPS]. */
    private val ROOT = FloatArray(ROOT_STEPS + 2) {
        val t = it / ROOT_STEPS.toDouble()
        (if (t > 0.008856) Math.cbrt(t) else 7.787 * t + 16.0 / 116.0).toFloat()
    }

    private fun labRoot(t: Float): Float {
        val at = t.coerceIn(0f, 1f) * ROOT_STEPS
        val i = at.toInt()
        return ROOT[i] + (ROOT[i + 1] - ROOT[i]) * (at - i)
    }

    private fun fmt(value: Float) = String.format(Locale.ROOT, "%.3f", value)
}
