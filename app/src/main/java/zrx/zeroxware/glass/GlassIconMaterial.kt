package zrx.zeroxware.glass

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.provider.Settings
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.SurfaceControl
import android.view.View
import android.view.ViewTreeObserver
import android.widget.TextView
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import zrx.zeroxware.app.blurBehind
import zrx.zeroxware.app.dark
import zrx.zeroxware.app.int
import zrx.zeroxware.app.text
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.icons.ThemedIcons
import zrx.zeroxware.launcher.LauncherNames

/**
 * Real glass under "glass" themed icons: the live material vivo puts on folder icons (blur of the
 * wallpaper, its own sheen and edge light), applied to the icon view itself and limited to the
 * plate, so the label stays outside it. The bitmap only carries the glyph and a faint rim.
 *
 * FolderIcon (an ItemIcon like app icons) does the same in Ub(): MaterialEffectManager
 * `c9.c.n().C(view, radius, plateRect)` followed by `dm.l.j(view, true)` (G2 style), with the
 * corner radius from `x3.b.b0().R(width, height, spanX, spanY)` so it matches vivo's icon shape.
 *
 * The material belongs to a view, so it does not travel with the icon picture. Dragging draws a
 * snapshot in a drag view, which gets the glass too. Launch / close animations on the X300 morph
 * a copy of the picture in SurfaceFlinger (the floating icon views are not used): that copy gets
 * the icon's live glass as the window showed it when the icon was touched, or, without such a copy
 * (an app opened from elsewhere), a frosted plate in the colour of the live glass and a background
 * blur on its layer. The icon in the grid fades its glass out while vivo hides its picture and back
 * in with it, on the thread vivo shows the picture from: the material stays on the view, so it is
 * back in the same frame and keeps the backdrop colour it adapted to. Icons in folder previews get
 * the glass too when
 * [ThemedIcons.SETTING_THEMED_GLASS_FOLDERS] is on.
 */
internal object GlassIconMaterial {
    private const val TAG = "GlassIconMaterial"

    /** Plate as fractions of a bitmap's width and height. */
    private class Plate(val left: Float, val top: Float, val right: Float, val bottom: Float)

    /** Glass bitmaps we rendered, with their plate. */
    private val plates = Collections.synchronizedMap(WeakHashMap<Bitmap, Plate>())
    /** Plates measured in the bitmaps vivo actually draws (see [drawnPlate]). */
    private val drawn = Collections.synchronizedMap(WeakHashMap<Bitmap, Plate>())
    /** Glass icon views; also read from the thread that prepares launch animations. */
    private val bound = Collections.synchronizedMap(WeakHashMap<View, Plate>())
    /** Read from vivo's animation thread too, see [fade]. */
    private val regions = Collections.synchronizedMap(WeakHashMap<View, RectF>())
    private val listening = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    /** Grid icons whose picture vivo hid for an animation or a drag. */
    private val hidden = Collections.newSetFromMap(Collections.synchronizedMap(WeakHashMap<View, Boolean>()))
    /** Morph pictures we frosted; their layer blurs behind them. */
    private val frostedPictures = Collections.newSetFromMap(Collections.synchronizedMap(WeakHashMap<Bitmap, Boolean>()))
    /** Drag views already carrying glass. */
    private val moving = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    /** Copies of the live glass at rest, taken from the window as an icon is touched. */
    private val snapshots = Collections.synchronizedMap(WeakHashMap<View, Snapshot>())
    /** Hidden icons waiting for their picture to come back, see [watchShown]. */
    private val watching = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    /** [key] is what the copy depends on, see [snapshotKey]. */
    private class Snapshot(val bitmap: Bitmap, val key: String)

    private val copier by lazy { Executors.newSingleThreadExecutor { Thread(it, "ZeroXWare-glass-copy").apply { isDaemon = true } } }

    private var api: Api? = null
    private var apiFailed = false

    private class Api(
        val instance: Any, val apply: Method, val style: Method, val clear: Method,
        val shapes: Any?, val radius: Method?
    )

    /** Records the plate of a freshly rendered glass icon, in the bitmap's pixels. */
    fun register(bitmap: Bitmap, left: Int, top: Int, right: Int, bottom: Int) {
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        plates[bitmap] = Plate(left / w, top / h, right / w, bottom / h)
    }

    /** [bitmap] is vivo's copy of the glass icon [source] (same plate). */
    fun alias(bitmap: Bitmap, source: Bitmap) {
        plates[source]?.let { plates[bitmap] = it }
    }

    /** Called after an icon view bound [bitmap]: glass for our glass icons, cleared otherwise. */
    fun bind(view: View, bitmap: Bitmap?) {
        val plate = bitmap?.let { plates[it] }
        if (plate == null && bitmap != null && span(view).let { it.first > 1 || it.second > 1 }) {
            HookDiagnostics.event(TAG, "SPAN_ICON", "${view.javaClass.simpleName} bound ${bitmap.width}x${bitmap.height} without glass")
        }
        if (plate == null || view !is TextView || view.javaClass.name.contains("FolderIcon") ||
            isFolderPreview(view) && !folderGlass(view)
        ) {
            unbind(view)
            return
        }
        attach(view, plate)
    }

    /**
     * Icons in a folder preview: OriginFolderClickIcon resamples the bitmap it gets ([source], one
     * of ours for glass icons) to the preview cell, so the plate is measured in the drawn copy.
     */
    fun bindFolderPreview(view: View, source: Bitmap?) {
        val plate = source?.let { plates[it] }
        if (plate == null || view !is TextView || !folderGlass(view)) {
            unbind(view)
            return
        }
        attach(view, plate)
    }

    private fun isFolderPreview(view: View) = view.javaClass.name.endsWith("OriginFolderClickIcon")

    /**
     * Whether [view] will wear vivo's folder glass under its picture ([bind], [bindFolderPreview],
     * GlassStyleHook.folderGlass): ThemedIcons then only marks the plate.
     */
    fun folderGlassUnder(view: View) = view is TextView && !view.javaClass.name.contains("FolderIcon") &&
        (!isFolderPreview(view) || folderGlass(view)) && GlassStyleHook.folderGlass(view)

    private fun folderGlass(view: View) =
        Settings.Global.getInt(view.context.contentResolver, ThemedIcons.SETTING_THEMED_GLASS_FOLDERS, 0) == 1

    private fun unbind(view: View) {
        if (!isMain()) {
            view.post { unbind(view) }
            return
        }
        if (bound.remove(view) != null) {
            regions.remove(view)
            clear(view)
        }
    }

    private fun attach(view: View, plate: Plate) {
        bound[view] = plate
        if (listening.add(view)) {
            view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> update(v) }
        }
        update(view)
        view.post { update(view) }
    }

    /** Hooks for the views that show an icon away from its grid view. */
    fun install(loader: ClassLoader) {
        hook(loader, "com.bbk.launcher2.icon.ItemIcon", LauncherNames.iconAlpha(loader), Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!) { param ->
            // setItemIconDrawableAlpha: 0 while the launch animation or a drag shows the picture elsewhere.
            val view = param.thisObject as? View ?: return@hook
            if (bound[view] == null) return@hook
            val alpha = param.args[0] as Int
            // The close animation ends on vivo's AnimBoostThread, which shows the picture through
            // its RenderNode at once; the glass follows on the same thread, like vivo's own call,
            // since a post to the busy main thread left the glyph bare for a few frames.
            // vivo may also step the alpha up; the glass fades along.
            if (alpha != 0 && view in hidden && fade(view, alpha / 255f)) {
                if (alpha >= 255) onMain(view) { show(view) }
                return@hook
            }
            onMain(view) {
                if (alpha == 0) hide(view) else show(view)
            }
        }
        hook(loader, "com.bbk.launcher2.icon.ItemIcon", "setIsDrawableVisible", Boolean::class.javaPrimitiveType!!, null) { param ->
            val view = param.thisObject as? View ?: return@hook
            if (param.args[0] != true) return@hook
            if (view in hidden) fade(view, 1f)
            onMain(view) { show(view) }
        }
        hook(loader, "com.bbk.launcher2.icon.ItemIcon", "dispatchTouchEvent", MotionEvent::class.java, null, before = true) { param ->
            // A launch starts with a touch; until vivo reacts to it the window still shows the
            // icon's glass at rest, which the morph then carries (see [snapshotted]).
            val view = param.thisObject as? View ?: return@hook
            if ((param.args[0] as? MotionEvent)?.actionMasked == MotionEvent.ACTION_DOWN) capture(view)
        }
        hook(loader, "com.bbk.launcher2.ui.dragndrop.j", "onDraw", Canvas::class.java, null, before = true) { param ->
            // The drag view draws a snapshot of the grid icon (label hidden) at its own origin. The
            // snapshot is laid out differently for dock and workspace icons, so the plate is
            // measured in it rather than carried over from the grid view.
            val view = param.thisObject as View
            if (view in moving) return@hook
            val origin = runCatching { view.javaClass.getMethod("getOriginView").invoke(view) as? View }.getOrNull() ?: return@hook
            if (bound[origin] == null) return@hook
            val snapshot = field(view, "mBitmap") as? Bitmap ?: return@hook
            val plate = drawnPlate(snapshot, SNAPSHOT_MIN_ALPHA) ?: return@hook
            val w = snapshot.width.toFloat()
            val h = snapshot.height.toFloat()
            val region = RectF(plate.left * w, plate.top * h, plate.right * w, plate.bottom * h)
            val api = api(view) ?: return@hook
            if (apply(api, view, radius(api, origin, region), region)) moving += view
        }
        hook(loader, LauncherNames.pick(loader, "c1.d", "d1.d", "c1.d"), "G", View::class.java, null, before = true) { param ->
            // isNeedIconFill: vivo takes an icon whose edge is under alpha 150 for a small logo,
            // crops the morph picture to its opaque part (for glass icons the glyph) and closes onto
            // that smaller rect, so the plate was cut away. The glass plate is the icon itself.
            val view = param.args[0] as? View ?: return@hook
            if (bound[view] != null) param.result = false
        }
        hook(loader, LauncherNames.pick(loader, "d1.b", "e1.b", "d1.b"), "f", View::class.java, null) { param ->
            // BaseNormalIconInfoHelper.getIcon: the picture the launch / close morph flies (IconInfo
            // content), for grid and folder icons alike. It carries only the faint tint, so without
            // a plate the glyph flew bare.
            val view = param.args[0] as? View ?: return@hook
            if (bound[view] == null) return@hook
            val picture = param.result as? Bitmap ?: return@hook
            snapshotted(picture, view)?.let {
                param.result = it
                return@hook
            }
            frosted(picture, view.context)?.let {
                frostedPictures += it
                param.result = it
            }
        }
        hook(loader, LauncherNames.iconWindow(loader), LauncherNames.iconWindowUpload(loader), Bitmap::class.java, SurfaceControl::class.java) { param ->
            // IconWindow.updateBuffer uploads the morph picture into the icon layer that
            // SurfaceFlinger flies. For our frosted pictures that layer also blurs what is behind
            // it, so the tile is frosted glass over the app and the home screen rather than a
            // see-through picture; any other icon, a copy of the live glass included (it is
            // opaque), resets the blur on the shared layer.
            if (param.args[3] != true) return@hook
            val layer = param.args[1] as? SurfaceControl ?: return@hook
            val glass = (param.args[0] as? Bitmap)?.let { it in frostedPictures } == true
            blurBehind(layer, if (glass) MORPH_BLUR_RADIUS else 0)
        }
    }

    private val blurRadiusSetter: Method? by lazy {
        runCatching {
            SurfaceControl.Transaction::class.java.getMethod("setBackgroundBlurRadius", SurfaceControl::class.java, Int::class.javaPrimitiveType)
        }.onFailure { HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "Transaction.setBackgroundBlurRadius", it) }.getOrNull()
    }

    /**
     * Takes the blur off vivo's flying icon layer. The app genie flies the icon itself and leaves
     * that layer to the launcher, which keeps it clear at the top left corner: its blur alone
     * would show there as a frosted square.
     */
    fun clearMorphBlur(layer: SurfaceControl) = blurBehind(layer, 0)

    private fun blurBehind(layer: SurfaceControl, radius: Int) {
        val setter = blurRadiusSetter ?: return
        if (!layer.isValid) return
        runCatching {
            SurfaceControl.Transaction().use { transaction ->
                setter.invoke(transaction, layer, radius)
                transaction.apply()
            }
        }.onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", "blur behind the morph", it) }
    }

    /**
     * Copies the icon's plate from the window. vivo draws the material into the launcher's own
     * buffer (SurfaceFlinger has no blur region for it), so the copy is the glass the grid shows,
     * glyph and edge light included. The morph layer instead blurs whatever is behind it, mostly
     * the closing app, so a frosted plate cannot match the glass it lands on.
     */
    private fun capture(view: View) {
        if (bound[view] == null || view in hidden || !view.isAttachedToWindow) return
        // Icons are inflated with a context that is not the launcher activity, so the window is
        // found from the view (API 34).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val region = regions[view] ?: return HookDiagnostics.event(TAG, "SNAPSHOT", "no plate on ${view.javaClass.simpleName}")
        val key = snapshotKey(view) ?: return
        val root = view.rootView
        val area = RectF(region)
        Matrix().also { view.transformMatrixToGlobal(it) }.mapRect(area)
        val origin = IntArray(2).also { root.getLocationOnScreen(it) }
        val rect = Rect(
            (area.left - origin[0]).roundToInt(), (area.top - origin[1]).roundToInt(),
            (area.right - origin[0]).roundToInt(), (area.bottom - origin[1]).roundToInt()
        )
        if (rect.isEmpty || rect.left < 0 || rect.top < 0 || rect.right > root.width || rect.bottom > root.height) {
            HookDiagnostics.event(TAG, "SNAPSHOT", "plate $rect outside the window ${root.width}x${root.height}")
            return
        }
        val bitmap = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)
        val picture = ((view as? TextView)?.compoundDrawables?.getOrNull(1) as? BitmapDrawable)?.bitmap
        runCatching {
            val request = PixelCopy.Request.Builder.ofWindow(view).setSourceRect(rect).setDestinationBitmap(bitmap).build()
            PixelCopy.request(request, copier) { result ->
                runCatching {
                    if (result.status == PixelCopy.SUCCESS) keep(view, bitmap, key, picture)
                    else HookDiagnostics.event(TAG, "SNAPSHOT", "copy failed: ${result.status}")
                }.onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", "keep the live glass copy", it) }
            }
        }.onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", "copy the live glass", it) }
    }

    /**
     * Keeps an opaque copy; a see-through one would mean the material is not in the window's buffer.
     * A touch can also come while the home screen is still blurred by an app closing (fast taps
     * from app to app): such a copy is blurred, glyph included, and the morph would fly and land a
     * blurred icon. It is told by its glyph edges, much softer than those of the picture the icon
     * draws ([picture]), and the last copy taken at rest is kept instead.
     */
    private fun keep(view: View, bitmap: Bitmap, key: String, picture: Bitmap?) {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        // The middle half: glass, clear of the plate's rounded corners.
        var alpha = 0L
        var red = 0L
        var green = 0L
        var blue = 0L
        var count = 0
        for (y in h / 4 until h - h / 4) for (x in w / 4 until w - w / 4) {
            val p = pixels[y * w + x]
            alpha += p ushr 24
            red += (p shr 16) and 0xff
            green += (p shr 8) and 0xff
            blue += p and 0xff
            count++
        }
        if (count == 0) return
        val opaque = alpha / count >= SNAPSHOT_OPAQUE
        val glass = Color.rgb((red / count).toInt(), (green / count).toInt(), (blue / count).toInt())
        val sharp = if (opaque) edges(pixels, w, h) else -1
        val expected = if (opaque && picture != null) expectedEdges(picture, w, h, glass) else -1
        val blurred = expected >= SNAPSHOT_MIN_EDGE && sharp < expected * SNAPSHOT_SHARP_SHARE
        HookDiagnostics.event(
            TAG, "SNAPSHOT",
            "${w}x$h alpha=${alpha / count} rgb=${red / count},${green / count},${blue / count} edges $sharp/$expected" + when {
                !opaque -> ", see-through: frost kept"
                blurred -> ", blurred: the last copy kept"
                else -> ""
            }
        )
        when {
            !opaque -> snapshots.remove(view)
            blurred -> Unit
            else -> snapshots[view] = Snapshot(bitmap, key)
        }
    }

    /**
     * How sharp the copy's content is: the step between neighbouring pixels that only 1 % of the
     * middle half exceeds (the plate's rim and corners are outside it), in luminance levels.
     */
    private fun edges(pixels: IntArray, w: Int, h: Int): Int {
        fun luma(p: Int) = (((p shr 16) and 0xff) * 77 + ((p shr 8) and 0xff) * 150 + (p and 0xff) * 29) shr 8
        val counts = IntArray(256)
        var n = 0
        for (y in h / 4 until h - h / 4 - 1) for (x in w / 4 until w - w / 4 - 1) {
            val l = luma(pixels[y * w + x])
            counts[max(abs(luma(pixels[y * w + x + 1]) - l), abs(luma(pixels[(y + 1) * w + x]) - l))]++
            n++
        }
        var left = n / 100
        for (step in 255 downTo 0) {
            left -= counts[step]
            if (left < 0) return step
        }
        return 0
    }

    /** [edges] of the plate of [picture] at the copy's size over the [glass] colour: the copy at rest. */
    private fun expectedEdges(picture: Bitmap, w: Int, h: Int, glass: Int): Int = runCatching {
        if (picture.isRecycled) return -1
        val plate = drawnPlate(picture) ?: return -1
        val readable = if (picture.config == Bitmap.Config.HARDWARE) picture.copy(Bitmap.Config.ARGB_8888, false) else picture
        val pw = picture.width
        val ph = picture.height
        val source = Rect((plate.left * pw).toInt(), (plate.top * ph).toInt(), (plate.right * pw).toInt(), (plate.bottom * ph).toInt())
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(out).apply {
            drawColor(glass)
            drawBitmap(readable, source, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        val pixels = IntArray(w * h)
        out.getPixels(pixels, 0, w, 0, 0, w, h)
        edges(pixels, w, h)
    }.getOrDefault(-1)

    /** What a copy depends on: the icon's place and picture, night mode and the glass style. */
    private fun snapshotKey(view: View): String? {
        val icon = (view as? TextView)?.compoundDrawables?.getOrNull(1) ?: return null
        val style = GlassStyleHook.style(view.context)
        return "${view.left},${view.top} ${view.width}x${view.height} icon=${System.identityHashCode(icon)} " +
            "ui=${view.resources.configuration.uiMode} style=${style.highlights},${style.tint},${style.strength},${style.tone}"
    }

    /**
     * [picture] with the copy of the live glass over its plate, cut to the plate's silhouette:
     * the tint marks it, as in [frosted]. Null without a copy that still matches the icon.
     */
    private fun snapshotted(picture: Bitmap, view: View): Bitmap? {
        val snapshot = snapshots[view] ?: return null
        val key = snapshotKey(view)
        if (snapshot.key != key) {
            HookDiagnostics.event(TAG, "SNAPSHOT", "stale (${snapshot.key} -> $key): frost used")
            return null
        }
        if (picture.isRecycled || picture.width <= 0 || picture.height <= 0) return null
        val plate = drawnPlate(picture) ?: return null
        val w = picture.width
        val h = picture.height
        val pixels = IntArray(w * h)
        runCatching {
            val readable = if (picture.config == Bitmap.Config.HARDWARE) picture.copy(Bitmap.Config.ARGB_8888, false) else picture
            readable.getPixels(pixels, 0, w, 0, 0, w, h)
        }.getOrElse { return null }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(
            snapshot.bitmap, null, RectF(plate.left * w, plate.top * h, plate.right * w, plate.bottom * h), Paint(Paint.FILTER_BITMAP_FLAG)
        )
        val glass = IntArray(w * h)
        out.getPixels(glass, 0, w, 0, 0, w, h)
        val tint = markAlpha(pixels) ?: ThemedIcons.glassTintAlpha(isDark(view.context))
        val edge = edgeAlpha(tint)
        for (i in pixels.indices) {
            val a = pixels[i] ushr 24
            val coverage = if (a <= edge) 0f else ((a - edge) / (tint - edge).toFloat()).coerceAtMost(1f)
            glass[i] = ((coverage * (glass[i] ushr 24) + 0.5f).toInt() shl 24) or (glass[i] and 0xFFFFFF)
        }
        out.setPixels(glass, 0, w, 0, 0, w, h)
        HookDiagnostics.applied(TAG, "copy of the live glass on the morph")
        return out
    }

    private fun isDark(context: Context) =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    /**
     * [picture] with a frosted plate under the glyph, close to how the live glass reads at rest.
     * Measured on the X300 over a plain wallpaper: the glass shows it darkened to about 0.6 under
     * the smoky tint, and its edge light is a bright band along the top and bottom edges (white at
     * about 0.46 on the edge, fading over a few pixels) but not the sides. The tint marks the
     * plate, so the frost follows vivo's own silhouette and anti-aliased edge.
     */
    private fun frosted(picture: Bitmap, context: Context): Bitmap? {
        if (picture.isRecycled || picture.width <= 0 || picture.height <= 0) return null
        val w = picture.width
        val h = picture.height
        val pixels = IntArray(w * h)
        runCatching {
            val readable = if (picture.config == Bitmap.Config.HARDWARE) picture.copy(Bitmap.Config.ARGB_8888, false) else picture
            readable.getPixels(pixels, 0, w, 0, 0, w, h)
        }.getOrElse { return null }
        val dark = isDark(context)
        val tint = markAlpha(pixels) ?: ThemedIcons.glassTintAlpha(dark)
        val edge = edgeAlpha(tint)
        val style = GlassStyleHook.style(context)
        // Under Like Apple the live glass is the shell glass, in the dark theme too: its own mask.
        val shell = GlassStyleHook.shellTone()
        val frost = if (shell) style.apple.color(true) else style.color(if (dark) FROST_DARK else FROST_LIGHT)
        // With the layer blurring behind it, the plate only has to tint like the glass at rest.
        val base = when {
            shell -> style.apple.opacity(true)
            blurRadiusSetter != null -> if (dark) FROST_ALPHA_BLURRED_DARK else FROST_ALPHA_BLURRED
            else -> Color.alpha(frost) / 255f
        }
        val frostAlpha = if (shell) base else style.opacity(base, 0)
        val rimLight = if (style.highlights) rim(pixels, w, h, edge) else null
        var plate = false
        for (i in pixels.indices) {
            val p = pixels[i]
            val a = p ushr 24
            if (a <= edge) continue
            val coverage = ((a - edge) / (tint - edge).toFloat()).coerceAtMost(1f)
            val cover = coverage * frostAlpha
            // Edge light over the frost, under the glyph and the tint.
            val light = (rimLight?.get(i) ?: 0f) * coverage
            val source = a / 255f
            val under = (cover + light * (1f - cover)) * (1f - source)
            val out = source + under
            fun channel(shift: Int, frostChannel: Int) =
                ((((p shr shift) and 0xff) * source + (255f * light + frostChannel * cover * (1f - light)) * (1f - source)) / out)
                    .toInt().coerceIn(0, 255)
            pixels[i] = Color.argb(
                (out * 255f + 0.5f).toInt(), channel(16, Color.red(frost)), channel(8, Color.green(frost)), channel(0, Color.blue(frost))
            )
            plate = true
        }
        if (!plate) return null
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { setPixels(pixels, 0, w, 0, 0, w, h) }
    }

    /**
     * Edge light per pixel of the plate: strongest on its top and bottom edges, fading inwards. The
     * distance is counted along the column, so the light thins out where the corners turn into
     * the sides and is absent along them.
     */
    private fun rim(pixels: IntArray, w: Int, h: Int, edge: Int): FloatArray {
        val light = FloatArray(w * h)
        var height = 0
        for (x in 0 until w) {
            var run = 0
            for (y in 0 until h) {
                if (pixels[y * w + x] ushr 24 > edge) run++ else run = 0
                if (run > height) height = run
            }
        }
        if (height == 0) return light
        val fade = RIM_FADE * height
        for (x in 0 until w) {
            var depth = -1
            for (y in 0 until h) {
                val i = y * w + x
                if (pixels[i] ushr 24 <= edge) { depth = -1; continue }
                depth++
                light[i] = RIM_ALPHA * exp(-depth / fade)
            }
            depth = -1
            for (y in h - 1 downTo 0) {
                val i = y * w + x
                if (pixels[i] ushr 24 <= edge) { depth = -1; continue }
                depth++
                light[i] = max(light[i], RIM_ALPHA * exp(-depth / fade))
            }
        }
        return light
    }

    /**
     * The close animation can hand the picture back without C7(255) (it ends on
     * setIsDrawableVisible or the drawable's own alpha), so a hidden icon is also checked until
     * its picture is visible again.
     */
    private fun watchShown(view: View) {
        if (view !in hidden || view in watching) return
        // Checked when the launcher draws, not on a timer: while an app covers the launcher
        // nothing draws and nothing runs.
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (view in hidden) {
                    val visible = field(view, "J") as? Boolean ?: true
                    val icon = (view as? TextView)?.compoundDrawables?.getOrNull(1)
                    if (!visible || (icon?.alpha ?: 255) == 0 || !view.isShown) return true
                    show(view)
                }
                view.viewTreeObserver.removeOnPreDrawListener(this)
                watching.remove(view)
                return true
            }
        }
        watching += view
        view.viewTreeObserver.addOnPreDrawListener(listener)
    }

    private fun isMain() = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()

    private fun onMain(view: View, action: () -> Unit) {
        if (isMain()) action() else view.post(action)
    }

    private fun hide(view: View) {
        if (!hidden.add(view)) return
        // Without setMaterialAlpha the material comes off and is built again when shown.
        if (!fade(view, 0f)) {
            regions.remove(view)
            clear(view)
        }
        watchShown(view)
    }

    private fun show(view: View) {
        if (!hidden.remove(view)) return
        fade(view, 1f)
        update(view)
    }

    private val materialAlpha: Method? by lazy {
        runCatching { View::class.java.getMethod("setMaterialAlpha", Float::class.javaPrimitiveType) }
            .onFailure { HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "View.setMaterialAlpha", it) }.getOrNull()
    }

    /** Fades the view's material without rebuilding it; false when it cannot. */
    private fun fade(view: View, alpha: Float): Boolean {
        val setter = materialAlpha ?: return false
        if (regions[view] == null) return false
        return runCatching { setter.invoke(view, alpha) }
            .onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", "material alpha $alpha", it) }.isSuccess
    }

    /** Drag snapshots may carry a faint drop shadow; the plate tint is well above it. */
    private const val SNAPSHOT_MIN_ALPHA = 20
    /** Mean alpha from which a copy of the window shows the glass rather than a see-through plate. */
    private const val SNAPSHOT_OPAQUE = 250
    /** Below this the picture has no edges to compare with (see [keep]). */
    private const val SNAPSHOT_MIN_EDGE = 24
    /** Share of the picture's edge step a copy at rest keeps; a blurred one keeps far less. */
    private const val SNAPSHOT_SHARP_SHARE = 0.5f
    /** Below this a pixel is anti-aliasing or shadow, not plate. */
    private const val FROST_EDGE_ALPHA = 8

    /** [FROST_EDGE_ALPHA], or a quarter of a plate mark too faint for it (ThemedIcons.MARK_ALPHA). */
    private fun edgeAlpha(tint: Int) = if (tint > 2 * FROST_EDGE_ALPHA) FROST_EDGE_ALPHA else max(tint / 4, 1)

    /**
     * The alpha of the plate in [pixels]: the most common one between anti-aliasing and the glyph,
     * which is the plate's bare inside. A picture may carry the tint or only the faint mark of an
     * icon under vivo's folder glass (ThemedIcons.drawPlateMark). Null without a plate.
     */
    private fun markAlpha(pixels: IntArray): Int? {
        val counts = IntArray(MARK_SEARCH + 1)
        for (p in pixels) {
            val a = p ushr 24
            if (a in 3..MARK_SEARCH) counts[a]++
        }
        val best = counts.indices.maxBy { counts[it] }
        return best.takeIf { counts[it] > 0 }
    }

    /** Above the tints (30 and 46) and below the glyph. */
    private const val MARK_SEARCH = 63
    /** Dark enough that the blurred backdrop reads at about 0.6 of itself, as through the live glass. */
    private val FROST_DARK = Color.argb(174, 31, 31, 33)
    /** Not measured: light mode keeps a mid grey so the white glyph still reads. */
    private val FROST_LIGHT = Color.argb(150, 112, 112, 118)
    private const val FROST_ALPHA_BLURRED = 0.46f
    private const val FROST_ALPHA_BLURRED_DARK = 0.39f
    /** Edge light on the outermost plate pixel. */
    private const val RIM_ALPHA = 0.46f
    /** Distance, as a share of the plate height, over which the edge light falls to 1/e. */
    private const val RIM_FADE = 0.013f
    /** Pixels on screen, close to the blur of the material at rest. */
    private const val MORPH_BLUR_RADIUS = 48


    private fun hook(
        loader: ClassLoader, className: String, name: String, first: Class<*>?, second: Class<*>?,
        before: Boolean = false, body: (de.robv.android.xposed.XC_MethodHook.MethodHookParam) -> Unit
    ) {
        val type = runCatching { Class.forName(className, false, loader) }.getOrElse {
            HookDiagnostics.event(TAG, "NOT_FOUND", className, it)
            return
        }
        val methods = type.declaredMethods.filter {
            it.name == name && !it.isSynthetic && (first == null || it.parameterTypes.firstOrNull() == first) &&
                (second == null || it.parameterTypes.getOrNull(1) == second)
        }
        if (methods.isEmpty()) {
            HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "$className.$name not found")
            return
        }
        methods.forEach { method ->
            HookBridge.hookMethod(method, object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) { if (before) body(param) }
                override fun afterSafe(param: MethodHookParam) { if (!before) body(param) }
            })
        }
    }

    private fun field(target: Any, name: String): Any? = runCatching {
        var type: Class<*>? = target.javaClass
        var found: Field? = null
        while (type != null && found == null) {
            found = runCatching { type!!.getDeclaredField(name) }.getOrNull()
            type = type.superclass
        }
        found?.apply { isAccessible = true }?.get(target)
    }.getOrNull()

    private fun update(view: View) {
        // vivo binds spanning icons on a worker thread; the material requests a layout, which
        // throws there half-way and leaves the page without one.
        if (!isMain()) {
            view.post { update(view) }
            return
        }
        val ours = bound[view] ?: return
        if (view in hidden) return
        val text = view as? TextView ?: return
        val icon = text.compoundDrawables.getOrNull(1) ?: return
        val dw = icon.bounds.width().takeIf { it > 0 } ?: icon.intrinsicWidth
        val dh = icon.bounds.height().takeIf { it > 0 } ?: icon.intrinsicHeight
        if (dw <= 0 || dh <= 0 || view.width <= 0) return
        val plate = (icon as? BitmapDrawable)?.bitmap?.let(::drawnPlate) ?: ours
        // Where TextView draws the top compound drawable.
        val space = view.width - text.compoundPaddingLeft - text.compoundPaddingRight
        val left = text.compoundPaddingLeft + (space - dw) / 2f
        val top = text.paddingTop.toFloat()
        val region = whole(RectF(left + plate.left * dw, top + plate.top * dh, left + plate.right * dw, top + plate.bottom * dh))
        val last = regions[view]
        if (last != null && abs(last.left - region.left) < 0.5f && abs(last.top - region.top) < 0.5f &&
            abs(last.width() - region.width()) < 0.5f && abs(last.height() - region.height()) < 0.5f) return
        val api = api(view) ?: return
        val (spanX, spanY) = span(view)
        if (spanX > 1 || spanY > 1) {
            HookDiagnostics.event(TAG, "SPAN_ICON", "${spanX}x$spanY ${view.width}x${view.height} drawable ${dw}x$dh region $region")
        }
        if (apply(api, view, radius(api, view, region), region)) {
            regions[view] = region
            materialAlpha?.let { runCatching { it.invoke(view, 1f) } }
        }
    }

    /**
     * [region] on whole pixels, where vivo's folder plates have their edges: a plate edge between
     * two pixels left its outer row half clear, and the edge light beside a folder looked weaker.
     */
    private fun whole(region: RectF) = RectF(
        region.left.roundToInt().toFloat(), region.top.roundToInt().toFloat(),
        region.right.roundToInt().toFloat(), region.bottom.roundToInt().toFloat(),
    )

    private fun apply(api: Api, view: View, radius: Float, region: RectF): Boolean = runCatching {
        api.apply.invoke(api.instance, view, radius, region)
        api.style.invoke(null, view, true)
        HookDiagnostics.applied(TAG, "vivo glass material on ${view.javaClass.simpleName}")
    }.onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", "apply material", it) }.isSuccess

    private fun clear(view: View) {
        api(view)?.let { api -> runCatching { api.clear.invoke(null, view) } }
    }

    /**
     * vivo normalizes a bound icon: it crops transparent margins and scales the content up to its
     * icon size, so our plate fills more of the drawable than in the bitmap we handed over. The
     * plate is therefore measured in the bitmap that is drawn.
     */
    private fun drawnPlate(bitmap: Bitmap, minAlpha: Int = 6): Plate? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        if (minAlpha == 6) drawn[bitmap]?.let { return it }
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        runCatching {
            val readable = if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap
            readable.getPixels(pixels, 0, w, 0, 0, w, h)
        }.getOrElse { return null }
        var left = w
        var top = h
        var right = -1
        var bottom = -1
        for (y in 0 until h) for (x in 0 until w) {
            if (pixels[y * w + x] ushr 24 < minAlpha) continue
            if (x < left) left = x
            if (x > right) right = x
            if (y < top) top = y
            if (y > bottom) bottom = y
        }
        if (right <= left || bottom <= top) return null
        return Plate(left / w.toFloat(), top / h.toFloat(), (right + 1) / w.toFloat(), (bottom + 1) / h.toFloat())
            .also { if (minAlpha == 6) drawn[bitmap] = it }
    }

    private fun api(view: View): Api? {
        api?.let { return it }
        if (apiFailed) return null
        return runCatching {
            val loader = view.javaClass.classLoader
            val manager = Class.forName(LauncherNames.pick(loader, "c9.c", "d9.c", "c9.d"), false, loader)
            val utils = Class.forName(LauncherNames.pick(loader, "dm.l", "dn.l", "bn.l"), false, loader)
            val shapes = LauncherNames.pick(loader, "x3.b", "y3.b", "x3.b")
            Api(
                manager.getMethod("n").invoke(null)!!,
                manager.getMethod(LauncherNames.pick(loader, "C", "D", "D"), View::class.java, Float::class.javaPrimitiveType, RectF::class.java),
                utils.getMethod("j", View::class.java, Boolean::class.javaPrimitiveType),
                utils.getMethod("h", View::class.java),
                runCatching { Class.forName(shapes, false, loader).getMethod("b0").invoke(null) }.getOrNull(),
                runCatching {
                    val int = Int::class.javaPrimitiveType
                    Class.forName(shapes, false, loader).getMethod("R", int, int, int, int)
                }.getOrNull()
            )
        }.onSuccess { api = it }.onFailure {
            apiFailed = true
            HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "MaterialEffectManager / dm.l not found", it)
        }.getOrNull()
    }

    /** Cells the item spans on the grid. */
    private fun span(view: View): Pair<Int, Int> = runCatching {
        val info = view.javaClass.getMethod("getInfo").invoke(view)
        val loader = view.javaClass.classLoader
        val spanX = info?.javaClass?.getMethod(LauncherNames.spanXGetter(loader))?.invoke(info) as? Int ?: 1
        val spanY = info?.javaClass?.getMethod(LauncherNames.spanYGetter(loader))?.invoke(info) as? Int ?: 1
        spanX.coerceAtLeast(1) to spanY.coerceAtLeast(1)
    }.getOrDefault(1 to 1)

    /** vivo's own icon corner for the item's cell span; a typical squircle ratio when unavailable. */
    private fun radius(api: Api, view: View, region: RectF): Float {
        val w = region.width().toInt()
        val h = region.height().toInt()
        val vivo = runCatching {
            val (spanX, spanY) = span(view)
            (api.radius?.invoke(api.shapes, w, h, spanX, spanY) as? Int)?.toFloat()
        }.getOrNull()
        return vivo?.takeIf { it > 0f } ?: (0.22f * min(w, h))
    }
}
