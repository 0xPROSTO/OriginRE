package zrx.zeroxware

import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * The tilt shift of [IconParallax] in SystemUI's shade window, on two switches.
 *
 * Control center: the layer with every tile (rv_container). vivo springs the tiles inside it and
 * translates the container around it, not the layer.
 *
 * Lock screen: the clock, the widgets, the two shortcut buttons and the notification list, each
 * by its outermost view; the wallpaper and its depth cut-out stay put, the clock slides between
 * them. The notification center over an unlocked phone goes with the same switch: it is the same
 * list under a header of its own (the small clock and the date), which shifts with it.
 *
 * The sensor runs only while the shade window shows on a screen that is on. A hidden window puts
 * every view back, so the next one opens from rest.
 */
internal object ShadeParallax : TiltShift("ShadeParallax") {
    const val SETTING_PANEL = "zeroxware_panel_parallax"
    /** Percent of the default travel. */
    const val SETTING_PANEL_STRENGTH = "zeroxware_panel_parallax_strength"
    const val SETTING_LOCK = "zeroxware_lock_parallax"
    const val SETTING_LOCK_STRENGTH = "zeroxware_lock_parallax_strength"

    private const val WINDOW = "com.android.systemui.shade.NotificationShadeWindowView"
    /** View ids of what shifts; nothing below such a view is searched. */
    private val NAMES = mapOf(
        "rv_container" to TiltKind.TILES,
        "time_container" to TiltKind.LOCK,
        "keyguard_widget_container" to TiltKind.LOCK,
        "tools_view" to TiltKind.LOCK,
        "notification_stack_scroller" to TiltKind.LOCK,
        "vivo_qs_header" to TiltKind.LOCK,
    )
    private const val SEARCH_DEPTH = 14
    /** A view that is not there yet (the panel is built on its first opening) is looked for this often. */
    private const val SEARCH_MS = 3_000L

    private val installed = AtomicBoolean(false)
    private var window: WeakReference<ViewGroup>? = null
    private var screenWatched = false
    /** Strength of each kind, percent; 0 = off. */
    private var tiles = 0
    private var lock = 0
    private val found = HashMap<String, WeakReference<View>>()
    private var searchedAt = 0L
    /** Entry names of view ids, "" for an id without one. */
    private val entries = SparseArray<String>()

    override val keys = listOf(SETTING_PANEL, SETTING_PANEL_STRENGTH, SETTING_LOCK, SETTING_LOCK_STRENGTH)

    fun install(loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        val type = HookDiagnostics.findClass(WINDOW, false, loader)
        val seen = object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val view = param.thisObject as? ViewGroup ?: return
                handler.post { shown(view) }
            }
        }
        HookBridge.hookAllMethods(type, "onAttachedToWindow", seen)
        HookBridge.hookAllMethods(type, "onVisibilityChanged", seen)
        HookDiagnostics.event("ShadeParallax", "REGISTERED", "shade window and its visibility")
    }

    private fun shown(view: ViewGroup) {
        if (window?.get() !== view) {
            window = WeakReference(view)
            found.clear()
            searchedAt = 0L
            recollect()
        }
        if (!screenWatched) {
            screenWatched = true
            val app = view.context.applicationContext ?: view.context
            app.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = update()
            }, IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }, null, handler, Context.RECEIVER_NOT_EXPORTED)
        }
        update()
    }

    private fun update() {
        val view = window?.get() ?: return
        val showing = view.isAttachedToWindow && view.isShown
        val screenOn = view.context.getSystemService(PowerManager::class.java)?.isInteractive != false
        if (showing && screenOn) wake(view.context) else sleep(home = !showing)
    }

    /** Tiles lying in a pile ([ShakeToFall]) lie still. */
    override fun busy(): Boolean = ShakeToFall.panelBusy()

    override fun strength(resolver: ContentResolver): Int {
        val panel = if (on(resolver, SETTING_PANEL)) percent(resolver, SETTING_PANEL_STRENGTH, MIN_STRENGTH) else 0
        val screen = if (on(resolver, SETTING_LOCK)) percent(resolver, SETTING_LOCK_STRENGTH, MIN_STRENGTH) else 0
        if (tiles > 0 && panel == 0) drop(TiltKind.TILES)
        if (lock > 0 && screen == 0) drop(TiltKind.LOCK)
        if ((tiles > 0) != (panel > 0) || (lock > 0) != (screen > 0)) recollect()
        tiles = panel
        lock = screen
        return max(panel, screen)
    }

    private fun part(kind: TiltKind) = when (kind) {
        TiltKind.TILES -> tiles
        TiltKind.LOCK -> lock
        else -> 0
    }

    /** The stronger kind takes the whole shift, the other its part of it. */
    override fun share(kind: TiltKind): Float = max(tiles, lock).let { if (it == 0) 0f else part(kind) / it.toFloat() }

    override fun collect(add: (View, TiltKind) -> Unit) {
        val root = window?.get() ?: return
        val wanted = NAMES.filterValues { part(it) > 0 }
        fun there(name: String) = found[name]?.get()?.takeIf { it.isAttachedToWindow }
        val now = SystemClock.uptimeMillis()
        if (wanted.keys.any { there(it) == null } && now - searchedAt > SEARCH_MS) {
            searchedAt = now
            search(root, 0)
        }
        for ((name, kind) in wanted) there(name)?.let { add(it, kind) }
    }

    private fun search(group: ViewGroup, depth: Int) {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            val name = entry(child)
            if (name in NAMES) found[name] = WeakReference(child)
            else if (child is ViewGroup && depth < SEARCH_DEPTH) search(child, depth + 1)
        }
    }

    /** Ids made at run time have no package byte and no name. */
    private fun entry(view: View): String {
        val id = view.id
        if (id == View.NO_ID || id ushr 24 == 0) return ""
        entries.get(id)?.let { return it }
        return (runCatching { view.resources.getResourceEntryName(id) }.getOrNull() ?: "").also { entries.put(id, it) }
    }
}
