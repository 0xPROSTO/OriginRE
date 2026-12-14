package zrx.zeroxware.systemui

import android.content.Context
import android.database.ContentObserver
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.RelativeLayout
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.lang.ref.WeakReference
import zrx.zeroxware.app.Keys
import zrx.zeroxware.app.TYPED_MAX
import zrx.zeroxware.app.text
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.VivoPlugin

/**
 * Anime clock on the OriginOS 7 lock screen. vivo's legacy keyguard (KeyguardOsView) keeps the
 * clock in two TimeContainers: the normal one and the "deep" copy drawn behind the wallpaper
 * subject. Our face is added inside the normal container, so vivo's own container transitions
 * (alpha, translation, spring) move it, and the native children of both containers are clipped to
 * nothing while it shows. vivo draws a style's content past that clip during the unlock swipe and
 * in the expanded list (its date showed under ours), so a style that is a ConstraintLayout also
 * stops drawing its children ([silenced]).
 *
 * vivo's clock styles differ in height and move on their own: up when notifications arrive, out of
 * sight while the full screen player shows. Before each frame ours follows the native clock it
 * replaces (the style layout under the container, with its date and digits): it starts where that
 * clock's visible parts start, sits in their vertical middle when they are the taller, and hides
 * while they are hidden. Settings apply live through a settings observer.
 */
object LockscreenClockHook {
    private const val OS_VIEW = "com.vivo.systemuiplugin.keyguard.legacy.keyguard.views.keyguardstyleos5.KeyguardOsView"
    private const val PLUGIN_PACKAGE = "com.vivo.systemuiplugin"
    private val EMPTY = Rect()
    private val containers = mutableListOf<WeakReference<Attached>>()
    private var observing = false
    private val hooked = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Class<*>, Boolean>())
    /** Native clock styles that draw nothing while the anime clock shows. */
    private val silenced = java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())

    private class Attached(val container: ViewGroup, val deep: ViewGroup?, val clock: LockClockView) {
        var source: WeakReference<View>? = null
        var widgets: WeakReference<View>? = null
        var offset = 0f
        val area = android.graphics.RectF()
        /** Scratch rectangle of [visibleArea]: it runs before every frame of the lock screen. */
        val leaf = android.graphics.RectF()
        var enabled = false
        val follow = ViewTreeObserver.OnPreDrawListener { follow(this); true }
    }

    fun install() {
        VivoPlugin.onLoaded { loader ->
            val type = VivoPlugin.find(loader, OS_VIEW) ?: return@onLoaded
            if (!hooked.add(type)) return@onLoaded
            VivoPlugin.find(loader, "androidx.constraintlayout.widget.ConstraintLayout")?.let { layout ->
                layout.declaredMethods.firstOrNull { it.name == "dispatchDraw" && it.parameterTypes.size == 1 }?.let { method ->
                    HookBridge.hookMethod(method, object : DiagnosticHook() {
                        override fun beforeSafe(param: MethodHookParam) {
                            if (param.thisObject in silenced) param.result = null
                        }
                    })
                }
            }
            HookBridge.hookAllMethods(type, "onFinishInflate", object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    val root = param.thisObject as? ViewGroup ?: return
                    val container = field(root, "mTimeContainer") ?: return
                    attach(container, field(root, "mTimeContainerDeep"))
                }
            })
        }
    }

    private fun field(owner: Any, name: String): ViewGroup? = runCatching {
        var type: Class<*>? = owner.javaClass
        while (type != null) {
            type.declaredFields.firstOrNull { it.name == name }?.let { return@runCatching it.apply { isAccessible = true }.get(owner) as? ViewGroup }
            type = type.superclass
        }
        null
    }.getOrNull()

    private fun attach(container: ViewGroup, deep: ViewGroup?) {
        val context = container.context
        val clock = LockClockView(context).apply { id = View.generateViewId() }
        container.addView(clock, RelativeLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val attached = Attached(container, deep, clock)
        // Style components come and go with vivo's clock style; keep each new one hidden too.
        val listener = object : ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View, child: View) {
                if (child === clock) return
                attached.source = null
                apply(attached)
            }
            override fun onChildViewRemoved(parent: View, child: View) {
                if (attached.source?.get() === child) attached.source = null
            }
        }
        container.setOnHierarchyChangeListener(listener)
        deep?.setOnHierarchyChangeListener(listener)
        synchronized(containers) {
            containers.removeAll { it.get() == null }
            containers += WeakReference(attached)
        }
        observe(context)
        apply(attached)
        HookDiagnostics.applied("LockscreenClockHook", "clock attached deep=${deep != null}")
    }

    private fun observe(context: Context) {
        if (observing) return
        observing = true
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                synchronized(containers) { containers.mapNotNull { it.get() } }.forEach(::apply)
            }
        }
        listOf(Keys.LOCK_CLOCK_ANIME, Keys.LOCK_CLOCK_SCALE, Keys.LOCK_CLOCK_OFFSET, Keys.LOCK_CLOCK_DATE).forEach {
            context.contentResolver.registerContentObserver(Settings.Global.getUriFor(it), false, observer)
        }
    }

    private fun apply(attached: Attached) {
        val resolver = attached.container.context.contentResolver
        val enabled = Settings.Global.getInt(resolver, Keys.LOCK_CLOCK_ANIME, 0) == 1
        // The style's own children are clipped too: vivo draws the style view itself during the
        // unlock swipe and in the expanded list, and a view drawn directly skips its own clip.
        val clip = if (enabled) EMPTY else null
        listOfNotNull(attached.container, attached.deep).forEach { group ->
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i)
                if (child === attached.clock) continue
                child.clipBounds = clip
                if (child is ViewGroup) for (j in 0 until child.childCount) child.getChildAt(j).clipBounds = clip
                if (enabled) silenced += child else silenced -= child
                child.invalidate()
            }
        }
        val observer = attached.container.viewTreeObserver
        observer.removeOnPreDrawListener(attached.follow)
        attached.enabled = enabled
        attached.clock.visibility = if (enabled) View.VISIBLE else View.GONE
        if (!enabled) return
        val density = attached.container.resources.displayMetrics.density
        attached.clock.configure(
            Settings.Global.getInt(resolver, Keys.LOCK_CLOCK_SCALE, 100).coerceIn(1, TYPED_MAX) / 100f,
            Settings.Global.getInt(resolver, Keys.LOCK_CLOCK_DATE, 0) == 1
        )
        attached.offset = Settings.Global.getInt(resolver, Keys.LOCK_CLOCK_OFFSET, 0).coerceIn(-TYPED_MAX, TYPED_MAX) * density
        observer.addOnPreDrawListener(attached.follow)
        reportChildren(attached)
    }

    /**
     * Mirrors the native clock: the area its visible parts (date, digits) cover, cut off above
     * vivo's widget row. Ours starts there, or sits in its middle when that area is the taller one,
     * and hides while nothing of the native clock shows.
     */
    private fun follow(attached: Attached) {
        if (!attached.enabled) return
        val clock = attached.clock
        val container = attached.container
        val source = attached.source?.get()?.takeIf { it.parent === container } ?: pickSource(attached)
        val area = attached.area.apply { setEmpty() }
        val alpha = if (source != null && source.visibility == View.VISIBLE) visibleArea(source, container, source.alpha, area, attached.leaf) else 0f
        val density = clock.resources.displayMetrics.density
        val widgets = attached.widgets?.get()?.takeIf { it.isAttachedToWindow } ?: findWidgets(clock)?.also { attached.widgets = WeakReference(it) }
        val floor = widgets?.takeIf { it.isShown && it.height > 0 }?.let { relativeTop(it, container) - 12 * density }
        if (floor != null && area.bottom > floor) area.bottom = floor
        val shown = !area.isEmpty && alpha > 0.01f
        // Hidden, not just transparent: an invisible clock stops its sprite animation.
        val visibility = if (shown) View.VISIBLE else View.INVISIBLE
        if (clock.visibility != visibility) clock.visibility = visibility
        if (!shown) return
        if (clock.alpha != alpha) clock.alpha = alpha
        clock.fitHeight(floor?.let { (it - area.top).toInt().coerceAtLeast(1) } ?: 0)
        val height = clock.faceHeight
        val top = if (area.height() > height) area.top + (area.height() - height) / 2f else area.top
        // The girls go where the native clock is; the date, when shown, stands above them.
        val translation = top - clock.dateHeight + attached.offset - clock.top
        if (clock.translationY != translation) clock.translationY = translation
    }

    /**
     * Where the anime clock stands on a lock screen at rest, for the cover sheet's lock screen look
     * ([zrx.zeroxware.notificationcenter.SheetLock]). Over an unlocked phone the keyguard is hidden
     * and [follow] finds the widget row unseen, so its own placement goes without the row: here
     * the row counts by its layout, and vivo's own shift of the clock and the row (up, for a long
     * list) is left out. [top] and [bottom] are the native clock's area cut off above the row,
     * [floor] that cut (NaN without a row), px in [root]'s coordinates by layout; [offset] is the
     * user's offset of the clock, px. Null while the anime clock is off or not in [root].
     */
    class Spot(val top: Float, val bottom: Float, val floor: Float, val offset: Float)

    fun restingSpot(root: View): Spot? {
        val attached = synchronized(containers) { containers.mapNotNull { it.get() } }
            .firstOrNull { it.enabled && it.container.isAttachedToWindow && layoutTop(it.container, root) != null } ?: return null
        val container = attached.container
        val base = layoutTop(container, root) ?: return null
        val source = attached.source?.get()?.takeIf { it.parent === container } ?: pickSource(attached) ?: return null
        val area = android.graphics.RectF()
        if (source.visibility != View.VISIBLE || visibleArea(source, container, 1f, area, android.graphics.RectF()) <= 0f) return null
        area.offset(0f, -source.translationY)
        val density = container.resources.displayMetrics.density
        val widgets = attached.widgets?.get()?.takeIf { it.isAttachedToWindow } ?: findWidgets(attached.clock)?.also { attached.widgets = WeakReference(it) }
        val floor = widgets?.takeIf { it.visibility == View.VISIBLE && it.height > 0 }
            ?.let { row -> layoutTop(row, root)?.let { it - base - 12 * density } }
        if (floor != null && area.bottom > floor) area.bottom = floor
        if (area.isEmpty) return null
        return Spot(base + area.top, base + area.bottom, floor?.let { base + it } ?: Float.NaN, attached.offset)
    }

    /** [view]'s top in [root] by layout alone (translations left out), or null when [root] does not hold it. */
    private fun layoutTop(view: View, root: View): Float? {
        var y = 0f
        var at: View = view
        while (at !== root) {
            y += at.top
            val parent = at.parent as? View ?: return null
            y -= parent.scrollY
            at = parent
        }
        return y
    }

    /**
     * Grows [area] (container coordinates) by the leaves of [view] that draw something, and
     * returns the strongest opacity among them, [alpha] being the product of the ancestors'.
     */
    private fun visibleArea(view: View, container: View, alpha: Float, area: android.graphics.RectF, rect: android.graphics.RectF): Float {
        if (view.visibility != View.VISIBLE || alpha < 0.01f || view.width == 0 || view.height == 0) return 0f
        if (view is ViewGroup && view.childCount > 0) {
            var best = 0f
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i)
                best = maxOf(best, visibleArea(child, container, alpha * child.alpha, area, rect))
            }
            return best
        }
        rect.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
        var current: View = view
        while (current !== container) {
            if (!current.matrix.isIdentity) current.matrix.mapRect(rect)
            rect.offset(current.left.toFloat(), current.top.toFloat())
            val parent = current.parent as? View ?: return 0f
            rect.offset(-parent.scrollX.toFloat(), -parent.scrollY.toFloat())
            current = parent
        }
        if (area.isEmpty) area.set(rect) else area.union(rect)
        return alpha
    }

    /** The native clock: a clock or time view of the container, else its tallest child under the top. */
    private fun pickSource(attached: Attached): View? {
        val container = attached.container
        val children = (0 until container.childCount).map(container::getChildAt).filter { it !== attached.clock && it.height > 0 }
        val named = children.filter { it.javaClass.name.substringAfterLast('.').contains(Regex("Clock|Time", RegexOption.IGNORE_CASE)) }
        val source = (named.ifEmpty { children.filter { it.top > 0 } }).maxByOrNull { it.height } ?: return null
        attached.source = WeakReference(source)
        return source
    }

    private fun findWidgets(view: View): View? {
        val id = view.resources.getIdentifier("vivo_keyguard_widget_group", "id", PLUGIN_PACKAGE)
        return if (id == 0) null else view.rootView.findViewById(id)
    }

    private fun relativeTop(view: View, container: View): Float {
        val a = IntArray(2).also(view::getLocationInWindow)
        val b = IntArray(2).also(container::getLocationInWindow)
        return (a[1] - b[1]).toFloat()
    }

    @Volatile private var reported = false


    /** Once per process: the container's children, to check which one is followed. */
    private fun reportChildren(attached: Attached) {
        if (reported) return
        reported = true
        attached.container.post {
            val container = attached.container
            val text = (0 until container.childCount).map(container::getChildAt).joinToString("; ") { child ->
                val name = runCatching { child.resources.getResourceEntryName(child.id) }.getOrDefault("-")
                "${child.javaClass.name.substringAfterLast('.')}#$name top=${child.top} h=${child.height} v=${child.visibility}"
            }
            HookDiagnostics.event("LockscreenClockHook", "CHILDREN", text)
        }
    }
}
