package zrx.zeroxware

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * Open folders like iOS: the home screen behind them blurred less (or not at all), and the app
 * grid on a glass panel of vivo's own material.
 *
 * The folder's backdrop is the launcher's NewVivoDynamicBlurView, which the folder (and stacked
 * widget) open / close animations drive with setVivoBlurRadius(progress 0..1): its blur and the
 * dark scrim both follow that progress, so scaling it weakens the whole backdrop.
 *
 * The panel is a view of ours behind the folder's pager (OriginFolderMain, R.id.origin_paged_folder)
 * as big as the folder; its glass is the material region, which grows out of the folder icon's
 * plate to the grid of the first page and shrinks back on close, as iOS's folders do. vivo's
 * material is drawn under the window and ignores view alpha, so nothing fades: the icon and the
 * panel swap in one frame where they have the same place, size and corners, and the move between
 * them runs on an animator of its own (the backdrop's progress ends before vivo's icons land).
 * The icon stays hidden while the folder is open: it has become the panel.
 */
internal object FolderGlassHook {
    private const val TAG = "FolderGlassHook"
    private const val FOLDER = "com.bbk.launcher2.folder.OriginFolderMain"
    private const val BLUR_VIEW = "com.bbk.launcher2.ui.blur.NewVivoDynamicBlurView"

    /** 1 = the grid of an open folder sits on a glass panel. */
    const val SETTING_PANEL = "zeroxware_folder_glass"
    /** Percent of vivo's backdrop blur behind an open folder, 100 = vivo's. */
    const val SETTING_BLUR = "zeroxware_folder_blur"

    /** A folder's panel and where its glass is: [t] 0 = on the icon, 1 = over the grid. */
    private class State(val panel: View, val pager: ViewGroup) {
        var target: RectF? = null
        var t = 0f
        var opening = false
        var animator: ValueAnimator? = null
        var icon: View? = null
        /** While closing: follows vivo's icons as they fly back into the folder icon. */
        var tracker: android.view.ViewTreeObserver.OnPreDrawListener? = null
        var closeStart = 0L
        /** Where the panel's glass was, as the frame before: the panel never grows back. */
        var last: RectF? = null
        /** How wide the first page's icons are once they have landed in the icon (learned). */
        var landedWidth = 0f
        var lastBox = 0f
    }

    private val states = Collections.synchronizedMap(WeakHashMap<ViewGroup, State>())
    @Volatile private var progress = 0f

    fun install(loader: ClassLoader) {
        val folder = HookDiagnostics.findClass(FOLDER, false, loader)
        HookBridge.hookAllMethods(folder, "onFinishInflate", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val root = param.thisObject as? FrameLayout ?: return
                attach(root)
            }
        })
        // D6: vivo's end of closing, which shows the icon again. Whatever our animation is doing,
        // the folder is shut now.
        HookBridge.hookAllMethods(folder, "D6", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val root = param.thisObject as? ViewGroup ?: return
                states[root]?.let { finishClosed(it) }
            }
        })
        val blur = HookDiagnostics.findClass(BLUR_VIEW, false, loader)
        HookBridge.hookAllMethods(blur, "setVivoBlurRadius", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val value = param.args.firstOrNull() as? Float ?: return
                val view = param.thisObject as? View ?: return
                val previous = progress
                progress = value
                val scale = blurScale(view.context)
                if (scale != 1f) param.args[0] = value * scale
                view.post { follow(view.context, previous, value) }
            }
        })
    }

    private fun blurScale(context: Context) =
        Settings.Global.getInt(context.contentResolver, SETTING_BLUR, 100).coerceIn(0, 100) / 100f

    private fun panelEnabled(context: Context) =
        Settings.Global.getInt(context.contentResolver, SETTING_PANEL, 0) == 1

    private fun attach(root: FrameLayout) {
        val pagerId = root.resources.getIdentifier("origin_paged_folder", "id", root.context.packageName)
        val pager = root.findViewById<ViewGroup>(pagerId) ?: run {
            HookDiagnostics.event(TAG, "NOT_FOUND", "origin_paged_folder")
            return
        }
        // INVISIBLE, not GONE: it keeps its size, so its material is ready before the first frame.
        val panel = View(root.context).apply {
            visibility = View.INVISIBLE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(panel, 0, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val state = State(panel, pager)
        states[root] = state
        panel.addOnLayoutChangeListener { v, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) v.post { applyMaterial(v); morph(root, state) }
        }
        pager.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> root.post { place(root, pager, state) } }
        HookDiagnostics.applied(TAG, "panel added to ${root.javaClass.simpleName}")
    }

    /** The panel over the grid of the pager's first page, in the folder's coordinates. */
    private fun place(root: FrameLayout, pager: ViewGroup, state: State) {
        val page = (0 until pager.childCount).map(pager::getChildAt).firstOrNull { it is ViewGroup } as? ViewGroup ?: return
        val grid = gridBounds(page) ?: return
        // Pages sit side by side in the pager; the grid's place on screen is the same on each.
        val origin = Rect(0, 0, pager.width, pager.height)
        root.offsetDescendantRectToMyCoords(pager, origin)
        val margin = (MARGIN_DP * root.resources.displayMetrics.density).roundToInt()
        val left = origin.left + page.left - pager.getChildAt(0).left + grid.left - margin
        val top = origin.top + page.top + grid.top - margin
        val target = RectF(left.toFloat(), top.toFloat(), (left + grid.width() + 2 * margin).toFloat(), (top + grid.height() + 2 * margin).toFloat())
        if (state.target == target) return
        state.target = target
        morph(root, state)
        HookDiagnostics.event(TAG, "PLACED", "grid=$grid page=${page.width}x${page.height} panel=$target")
    }

    /**
     * The icons of the first page (the page itself fills the screen): the first page is the full
     * one, so the panel keeps one size whatever page is shown.
     */
    private fun gridBounds(page: ViewGroup): Rect? {
        val union = Rect()
        var label = 0
        fun collect(group: ViewGroup, dx: Int, dy: Int) {
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i)
                if (child.visibility == View.GONE) continue
                if (child is ViewGroup && child.javaClass.simpleName.contains("ShortcutAndWidgetContainer")) {
                    collect(child, dx + child.left, dy + child.top)
                } else if (child.width > 0) {
                    union.union(dx + child.left, dy + child.top, dx + child.right, dy + child.bottom)
                    label = maxOf(label, child.height - child.width)
                }
            }
        }
        collect(page, 0, 0)
        // Icons are taller than wide by the room of their (hidden) labels: drop it under the last row.
        union.bottom -= label.coerceAtLeast(0)
        return union.takeUnless { it.isEmpty }
    }

    /** The folder's icon on the home screen or in the dock: the field of OriginFolderMain that holds it. */
    private fun folderIcon(root: ViewGroup): View? = iconFields.getOrPut(root.javaClass) {
        generateSequence<Class<*>>(root.javaClass) { it.superclass }.flatMap { it.declaredFields.asSequence() }
            .filter { it.type.simpleName == "OriginFolderIcon" }.onEach { it.isAccessible = true }.toList()
    }.firstNotNullOfOrNull { runCatching { it.get(root) as? View }.getOrNull()?.takeIf { v -> v.isAttachedToWindow } }

    private val iconFields = Collections.synchronizedMap(WeakHashMap<Class<*>, List<java.lang.reflect.Field>>())

    /** The icon's glass plate in [root]'s coordinates (its label left out), or null when off screen. */
    private fun iconRect(root: ViewGroup, icon: View): RectF? {
        val plate = findPlate(icon) ?: icon
        if (plate.width <= 0) return null
        val at = IntArray(2)
        val base = IntArray(2)
        plate.getLocationOnScreen(at)
        root.getLocationOnScreen(base)
        val x = (at[0] - base[0]).toFloat()
        val y = (at[1] - base[1]).toFloat()
        val scale = icon.scaleX.takeIf { it > 0f } ?: 1f
        return RectF(x, y, x + plate.width * scale, y + plate.height * scale)
    }

    private fun findPlate(view: View): View? {
        if (view.javaClass.simpleName.contains("BlurView") && view.width > 0) return view
        if (view !is ViewGroup) return null
        for (i in 0 until view.childCount) findPlate(view.getChildAt(i))?.let { return it }
        return null
    }

    /**
     * Starts the panel's own animation when the backdrop starts to open or close: the
     * backdrop's progress only says which way the folder goes, not where the glass is.
     */
    private fun follow(context: Context, previous: Float, value: Float) {
        val on = panelEnabled(context)
        val live = synchronized(states) { states.entries.map { it.key to it.value } }
        live.forEach { (root, state) ->
            val open = root.isAttachedToWindow && root.visibility == View.VISIBLE
            when {
                !on -> if (state.t > 0f || state.opening) finishClosed(state)
                open && value > previous && !state.opening -> animate(root, state, true)
                value < previous && state.opening -> animate(root, state, false)
            }
        }
    }

    private fun animate(root: ViewGroup, state: State, open: Boolean) {
        state.opening = open
        state.animator?.cancel()
        stopTracking(root, state)
        val panel = state.panel
        if (!open && trackClose(root, state)) return
        if (open) {
            // The swap: the panel's glass appears exactly over the icon's plate, which hides.
            state.icon = folderIcon(root)
            morph(root, state)
            panel.visibility = View.VISIBLE
            state.icon?.alpha = 0f
        }
        state.animator = ValueAnimator.ofFloat(state.t, if (open) 1f else 0f).apply {
            duration = if (open) OPEN_MS else CLOSE_MS
            interpolator = if (open) OPEN_CURVE else CLOSE_CURVE
            addUpdateListener {
                state.t = it.animatedValue as Float
                morph(root, state)
                // vivo shows the icon again at the end of its own open animation.
                if (state.opening) state.icon?.alpha = 0f
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    if (open) state.icon?.alpha = 0f else finishClosed(state)
                }
            })
            start()
        }
    }

    /**
     * Closing follows vivo's own icons: each frame, before it is drawn, the panel's glass is put
     * around where the first page's icons are on screen (with the margin scaled as they shrink),
     * blending into the folder icon's plate as they land. vivo's D6 ends it; a timeout too.
     */
    private fun trackClose(root: ViewGroup, state: State): Boolean {
        val target = state.target ?: return false
        val icons = pageIcons(state.pager)
        if (icons.isEmpty()) return false
        val gridWidth = target.width() - 2 * MARGIN_DP * root.resources.displayMetrics.density
        state.icon = state.icon ?: folderIcon(root)
        state.closeStart = android.os.SystemClock.uptimeMillis()
        state.last = null
        state.lastBox = 0f
        val listener = android.view.ViewTreeObserver.OnPreDrawListener {
            if (android.os.SystemClock.uptimeMillis() - state.closeStart > CLOSE_TIMEOUT_MS) {
                finishClosed(state)
                return@OnPreDrawListener true
            }
            val box = iconsBox(root, icons)
            val plate = state.icon?.let { iconRect(root, it) }
            if (box == null || plate == null) return@OnPreDrawListener true
            state.lastBox = box.width()
            val landed = state.landedWidth.takeIf { it > 0f } ?: (plate.width() * LANDED_GUESS)
            val f = ((box.width() - landed) / (gridWidth - landed)).coerceIn(0f, 1f)
            val margin = (target.width() - gridWidth) / 2f * (box.width() / gridWidth)
            val around = RectF(box.left - margin, box.top - margin, box.right + margin, box.bottom + margin)
            var rect = RectF(
                lerp(plate.left, around.left, f), lerp(plate.top, around.top, f),
                lerp(plate.right, around.right, f), lerp(plate.bottom, around.bottom, f)
            )
            // Never wider than the frame before (the icons' first frame can still be the open grid).
            state.last?.let { if (rect.width() > it.width()) rect = it }
            state.last = rect
            state.t = f
            region(state.panel, rect, lerp(plate.width() * ICON_CORNER, RADIUS_DP * root.resources.displayMetrics.density, f), f)
            true
        }
        state.tracker = listener
        root.viewTreeObserver.addOnPreDrawListener(listener)
        root.invalidate()
        return true
    }

    private fun stopTracking(root: ViewGroup?, state: State) {
        val tracker = state.tracker ?: return
        state.tracker = null
        val observer = (root ?: state.panel.parent as? ViewGroup)?.viewTreeObserver ?: return
        if (observer.isAlive) observer.removeOnPreDrawListener(tracker)
    }

    /** The icons on the pager's first page, which vivo flies back into the folder icon. */
    private fun pageIcons(pager: ViewGroup): List<View> {
        val page = (0 until pager.childCount).map(pager::getChildAt).firstOrNull { it is ViewGroup } as? ViewGroup ?: return emptyList()
        val icons = ArrayList<View>()
        fun collect(group: ViewGroup) {
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i)
                if (child.visibility == View.GONE) continue
                if (child is ViewGroup && child.javaClass.simpleName.contains("ShortcutAndWidgetContainer")) collect(child)
                else if (child.width > 0) icons += child
            }
        }
        collect(page)
        return icons
    }

    /** Where [icons] are drawn now (their transforms and their parents' included), in [root]'s coordinates. */
    private fun iconsBox(root: ViewGroup, icons: List<View>): RectF? {
        val union = Rect()
        val r = Rect()
        val base = Rect()
        root.getGlobalVisibleRect(base)
        var label = 0f
        icons.forEach { icon ->
            if (!icon.isAttachedToWindow || !icon.getGlobalVisibleRect(r)) return@forEach
            union.union(r)
            // The label's room under the plate, shrunk with the icon.
            val shown = r.width().toFloat() / icon.width.coerceAtLeast(1)
            label = maxOf(label, (icon.height - icon.width) * shown)
        }
        if (union.isEmpty) return null
        return RectF(
            (union.left - base.left).toFloat(), (union.top - base.top).toFloat(),
            (union.right - base.left).toFloat(), union.bottom - base.top - label.coerceAtLeast(0f)
        )
    }

    /** The glass back on the icon: the icon shows, the panel goes, in the same frame. */
    private fun finishClosed(state: State) {
        val grid = state.target?.width() ?: 0f
        if (state.tracker != null && state.lastBox > 0f && state.lastBox < grid * 0.5f) {
            HookDiagnostics.event(TAG, "LANDED", "box=${state.lastBox} grid=$grid")
            state.landedWidth = state.lastBox
        }
        stopTracking(null, state)
        state.opening = false
        state.animator?.cancel()
        state.animator = null
        state.t = 0f
        state.icon?.alpha = 1f
        state.icon = null
        state.panel.visibility = View.INVISIBLE
    }

    /**
     * The panel's glass at [State.t]: from the folder icon's plate (and its rounder corners and
     * smaller lens) to the panel over the grid.
     */
    private fun morph(root: ViewGroup, state: State) {
        val target = state.target ?: return
        val panel = state.panel
        if (panel.width <= 0) return
        val t = state.t
        val density = panel.resources.displayMetrics.density
        val source = (state.icon ?: folderIcon(root))?.let { iconRect(root, it) }
        // Past 1 when the curve overshoots: the glass swells a little beyond the grid and settles.
        val rect = if (source == null) RectF(target) else RectF(
            lerp(source.left, target.left, t), lerp(source.top, target.top, t),
            lerp(source.right, target.right, t), lerp(source.bottom, target.bottom, t)
        )
        val iconRadius = (source?.width() ?: 0f) * ICON_CORNER
        val k = t.coerceIn(0f, 1f)
        val radius = if (source == null) RADIUS_DP * density else lerp(iconRadius, RADIUS_DP * density, k)
        region(panel, rect, radius, k)
    }

    /** The panel's glass at [rect], its lens between the icons' ([k] 0) and the panel's (1). */
    private fun region(panel: View, rect: RectF, radius: Float, k: Float) {
        runCatching {
            val f = Float::class.javaPrimitiveType!!
            View::class.java.getMethod("setMaterialRegion", RectF::class.java, f).invoke(panel, rect, radius)
            View::class.java.getMethod("setMaterialCornerRadius", f).invoke(panel, radius)
            View::class.java.getMethod("setGlassEffectCustomized", f, f)
                .invoke(panel, lerp(ICON_LENS_INTENSITY, LENS_INTENSITY, k), lerp(ICON_LENS_RANGE, LENS_RANGE, k))
        }.onFailure { HookDiagnostics.event(TAG, "ERROR", "region", it) }
        panel.invalidate()
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    /**
     * vivo's glass with the launcher's lens and edge light, sampling the launcher window under the
     * panel (content type 1) so the blurred home screen shows through. The calls pass through
     * [GlassStyleHook], which applies the user's glass style and replays them when it changes.
     */
    private fun applyMaterial(panel: View) {
        if (panel.width <= 0 || panel.height <= 0) return
        val radius = RADIUS_DP * panel.resources.displayMetrics.density
        runCatching {
            val f = Float::class.javaPrimitiveType!!
            val i = Int::class.javaPrimitiveType!!
            fun call(name: String, vararg args: Any) {
                val types = args.map { if (it is Float) f else i }.toTypedArray()
                View::class.java.getMethod(name, *types).invoke(panel, *args)
            }
            View::class.java.getMethod("setMaterial", i, i).invoke(panel, 0, 1)
            View::class.java.getMethod("setMaterialDrawOnHwUnderlay", Boolean::class.javaPrimitiveType).invoke(panel, true)
            View::class.java.getMethod("setMaterialRegion", RectF::class.java, f)
                .invoke(panel, RectF(0f, 0f, 1f, 1f), radius)
            // A wider, stronger lens than the icons' (140, 60): on a panel this size the bent rim
            // is what reads as liquid glass.
            call("setGlassEffectCustomized", LENS_INTENSITY, LENS_RANGE)
            call("setGlassEffectInnerStrokeLight", -1, 0.45f, 0f, 1f, 1f, 4, 0.4f)
            call("setMaterialCustomized", PANEL_BLUR, 20f, 0x00E1E5E2, 0.02f, 0, 0x002F3230, 0.04f, 7, 0x00F8FBF9, 0.0245f, 0, 1f, 0)
            call("setMaterialCornerRadius", radius)
        }.onFailure {
            HookDiagnostics.event(TAG, "ERROR", "material", it)
            panel.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = radius
                setColor(0x33FFFFFF)
            }
        }
        panel.invalidate()
    }

    private const val MARGIN_DP = 14f
    /** vivo's icon plates are rounded at about a quarter of their size. */
    private const val ICON_CORNER = 0.25f
    private const val RADIUS_DP = 36f
    /** Clear liquid glass, as iOS 26's folders: the icons' light blur and faint masks. */
    private const val PANEL_BLUR = 0.004f
    private const val LENS_INTENSITY = 260f
    private const val LENS_RANGE = 150f
    /** The lens of vivo's icons, setGlassEffectCustomized(140, 60). */
    private const val ICON_LENS_INTENSITY = 140f
    private const val ICON_LENS_RANGE = 60f
    private const val OPEN_MS = 420L
    private const val CLOSE_MS = 480L
    /** Closing that vivo never finished (no D6): the glass goes back to the icon anyway. */
    private const val CLOSE_TIMEOUT_MS = 1200L
    /** Before the first close: how much of the icon's plate its little grid of apps takes. */
    private const val LANDED_GUESS = 0.7f
    /** iOS-like: quick out of the icon, a long soft landing with a touch of overshoot. */
    private val OPEN_CURVE = PathInterpolator(0.28f, 0.84f, 0.32f, 1.06f)
    private val CLOSE_CURVE = PathInterpolator(0.4f, 0f, 0.2f, 1f)
}
