package zrx.zeroxware

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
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
 * dark scrim both follow that progress, so scaling it weakens the whole backdrop. The panel is a
 * view of ours behind the folder's pager (OriginFolderMain, R.id.origin_paged_folder), placed over
 * the grid of the first page; it fades in and out with the same progress.
 */
internal object FolderGlassHook {
    private const val TAG = "FolderGlassHook"
    private const val FOLDER = "com.bbk.launcher2.folder.OriginFolderMain"
    private const val BLUR_VIEW = "com.bbk.launcher2.ui.blur.NewVivoDynamicBlurView"

    /** 1 = the grid of an open folder sits on a glass panel. */
    const val SETTING_PANEL = "zeroxware_folder_glass"
    /** Percent of vivo's backdrop blur behind an open folder, 100 = vivo's. */
    const val SETTING_BLUR = "zeroxware_folder_blur"

    private val panels = Collections.synchronizedMap(WeakHashMap<ViewGroup, View>())
    @Volatile private var progress = 0f

    fun install(loader: ClassLoader) {
        val folder = HookDiagnostics.findClass(FOLDER, false, loader)
        HookBridge.hookAllMethods(folder, "onFinishInflate", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val root = param.thisObject as? FrameLayout ?: return
                attach(root)
            }
        })
        val blur = HookDiagnostics.findClass(BLUR_VIEW, false, loader)
        HookBridge.hookAllMethods(blur, "setVivoBlurRadius", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val value = param.args.firstOrNull() as? Float ?: return
                val view = param.thisObject as? View ?: return
                progress = value
                val scale = blurScale(view.context)
                if (scale != 1f) param.args[0] = value * scale
                view.post { fade(view.context) }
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
        val panel = View(root.context).apply {
            alpha = 0f
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(panel, 0, FrameLayout.LayoutParams(0, 0))
        panels[root] = panel
        // A GONE panel is not laid out: its glass goes on once it has a size.
        panel.addOnLayoutChangeListener { v, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) v.post { applyMaterial(v) }
        }
        pager.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> root.post { place(root, pager, panel) } }
        HookDiagnostics.applied(TAG, "panel added to ${root.javaClass.simpleName}")
    }

    /** The panel over the grid of the pager's first page, in the folder's coordinates. */
    private fun place(root: FrameLayout, pager: ViewGroup, panel: View) {
        val page = (0 until pager.childCount).map(pager::getChildAt).firstOrNull { it is ViewGroup } as? ViewGroup ?: return
        val grid = gridBounds(page) ?: return
        // Pages sit side by side in the pager; the grid's place on screen is the same on each.
        val origin = Rect(0, 0, pager.width, pager.height)
        root.offsetDescendantRectToMyCoords(pager, origin)
        val margin = (MARGIN_DP * root.resources.displayMetrics.density).roundToInt()
        val left = origin.left + page.left - pager.getChildAt(0).left + grid.left - margin
        val top = origin.top + page.top + grid.top - margin
        val width = grid.width() + 2 * margin
        val height = grid.height() + 2 * margin
        val params = panel.layoutParams as FrameLayout.LayoutParams
        if (params.width == width && params.height == height && params.leftMargin == left && params.topMargin == top) return
        params.width = width
        params.height = height
        params.leftMargin = left
        params.topMargin = top
        panel.layoutParams = params
        HookDiagnostics.event(TAG, "PLACED", "grid=$grid page=${page.width}x${page.height} panel=$left,$top ${width}x$height")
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

    /** Shows the panels of open folders at the backdrop's progress. */
    private fun fade(context: Context) {
        val on = panelEnabled(context)
        val live = synchronized(panels) { panels.entries.map { it.key to it.value } }
        live.forEach { (root, panel) ->
            val show = on && root.isAttachedToWindow && root.visibility == View.VISIBLE && progress > 0f
            if (show) {
                if (panel.visibility != View.VISIBLE) panel.visibility = View.VISIBLE
                panel.alpha = progress.coerceIn(0f, 1f)
            } else if (panel.visibility != View.GONE) {
                panel.alpha = 0f
                panel.visibility = View.GONE
            }
        }
    }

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
                .invoke(panel, RectF(0f, 0f, panel.width.toFloat(), panel.height.toFloat()), radius)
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
    private const val RADIUS_DP = 36f
    /** Clear liquid glass, as iOS 26's folders: the icons' light blur and faint masks. */
    private const val PANEL_BLUR = 0.004f
    private const val LENS_INTENSITY = 260f
    private const val LENS_RANGE = 150f
}
