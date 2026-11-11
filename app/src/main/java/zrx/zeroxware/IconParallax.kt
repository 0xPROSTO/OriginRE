package zrx.zeroxware

import android.app.Activity
import android.content.ContentResolver
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Icons that shift a little as the phone tilts, like the home screen of iOS 26: the icon layer
 * floats over the wallpaper and slides against the tilt, then eases back as the new angle becomes
 * the resting one.
 *
 * What moves is the cell container of every workspace page and of the dock
 * (ShortcutAndWidgetContainer), by its translation: icons, labels, folders and widgets go
 * together, one RenderNode property per page and nothing is drawn again. vivo's launcher does not
 * move these containers itself (it translates the pages and the dock around them), and should it
 * ever do so the container is left alone until it is back at rest. The dock's glass plate and the
 * search pill above it join in on switches of their own.
 *
 * Launch and close animations need no help. vivo flies a copy of the icon's picture in
 * SurfaceFlinger and keeps reading the grid icon's place through the view matrices while it does
 * (its own close springs the page and the dock under the copy), so the copy lands on the icon
 * wherever the shift has taken it; checked with the icons swinging 24 px each way. A launch pauses
 * the launcher within a few frames, and while it is paused or has no focus nothing moves;
 * afterwards the tilt it is held at becomes the starting point, so nothing jumps.
 */
internal object IconParallax : TiltShift("IconParallax") {
    const val SETTING = "zeroxware_icon_parallax"
    /** Percent of the default travel. */
    const val SETTING_STRENGTH = "zeroxware_icon_parallax_strength"
    /** 1 = the dock's glass plate shifts with its icons. */
    const val SETTING_DOCK = "zeroxware_icon_parallax_dock"
    /** Percent of the icons' shift the dock's plate takes: under 100 it lags behind them, over 100 it leads. */
    const val SETTING_DOCK_STRENGTH = "zeroxware_icon_parallax_dock_strength"
    /** 1 = the search pill above the dock shifts too. */
    const val SETTING_SEARCH = "zeroxware_icon_parallax_search"

    private val installed = AtomicBoolean(false)
    private var home: WeakReference<Activity>? = null
    private var dockBar = false
    private var searchPill = false
    /** The plate's share of the icons' shift. */
    private var dockShare = 1f

    override val keys = listOf(SETTING, SETTING_STRENGTH, SETTING_DOCK, SETTING_DOCK_STRENGTH, SETTING_SEARCH)

    fun install(loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        val lifecycle = ShakeToFall.lifecycle(loader)
        HookBridge.hookAllMethods(lifecycle, "onResume", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                ShakeToFall.launcher(param)?.let(::resumed)
            }
        })
        HookBridge.hookAllMethods(lifecycle, "onPause", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                if (ShakeToFall.launcher(param) != null) sleep()
            }
        })
    }

    private fun resumed(activity: Activity) {
        if (home?.get() !== activity) {
            home = WeakReference(activity)
            recollect()
        }
        wake(activity)
    }

    override fun busy(): Boolean = ShakeToFall.homeBusy() || home?.get()?.hasWindowFocus() != true

    override fun strength(resolver: ContentResolver): Int {
        dockShare = Settings.Global.getInt(resolver, SETTING_DOCK_STRENGTH, 100).coerceIn(0, MAX_STRENGTH) / 100f
        val dock = on(resolver, SETTING_DOCK)
        val search = on(resolver, SETTING_SEARCH)
        if (dockBar && !dock) drop(TiltKind.DOCK)
        if (searchPill && !search) drop(TiltKind.SEARCH)
        if (dock != dockBar || search != searchPill) recollect()
        dockBar = dock
        searchPill = search
        return if (on(resolver, SETTING)) percent(resolver, SETTING_STRENGTH, MIN_STRENGTH) else 0
    }

    override fun share(kind: TiltKind): Float = if (kind == TiltKind.DOCK) dockShare else 1f

    /**
     * The cell containers of the workspace pages and of the dock (pages come and go), and with
     * their switches on the dock's glass plate and the search pill: its background and its label
     * are siblings, and vivo translates the indicator around them, not them.
     */
    override fun collect(add: (View, TiltKind) -> Unit) {
        val activity = home?.get() ?: return
        fun view(name: String): View? = activity.findViewById(activity.resources.getIdentifier(name, "id", ShakeToFall.LAUNCHER))
        fun cells(layout: View) {
            val group = layout as? ViewGroup ?: return
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i)
                if (child is ViewGroup && child.javaClass.name.endsWith("ShortcutAndWidgetContainer")) return add(child, TiltKind.CELLS)
            }
        }
        (view("workspace") as? ViewGroup)?.let { pages -> for (i in 0 until pages.childCount) cells(pages.getChildAt(i)) }
        (view("hotseat") as? ViewGroup)?.let { dock ->
            for (i in 0 until dock.childCount) dock.getChildAt(i).takeIf { "CellLayout" in it.javaClass.name }?.let(::cells)
        }
        if (dockBar) view("hotseat_background")?.let { add(it, TiltKind.DOCK) }
        if (searchPill) listOf("slider_indicator_bg", "indicator_search_layout").forEach { name -> view(name)?.let { add(it, TiltKind.SEARCH) } }
    }
}
