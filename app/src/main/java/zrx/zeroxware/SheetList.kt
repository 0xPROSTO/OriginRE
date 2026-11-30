package zrx.zeroxware

import android.view.View
import android.view.ViewGroup
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import kotlin.math.max

/**
 * Where the notification list stands on the cover sheet ([CoverSheet]).
 *
 * vivo's list starts with the player and the system's own cards (a timer, a screen recording), then
 * its heading ("Notification center"), then the rest. The sheet hides the heading, and it used to
 * count on the heading's room above the first row: the player and the system's cards, which stand
 * before it, lay over the clock, and a hole was left between them and the rest. On the sheet the
 * heading is gone from the list altogether (`GONE`, no room kept for it), and whatever comes first
 * starts under the clock, through the list's own top padding (`updateTopPadding`).
 */
internal object SheetList {
    private const val STACK = "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"
    /** The "Notification center" heading of the list. */
    private const val HEADING = "com.vivo.systemui.statusbar.notification.stack.section.VivoSectionHeaderView"
    /** StatusBarState.SHADE: unlocked. */
    private const val SHADE = 0

    private var barState: () -> Int = { -1 }
    private var updateTopPadding: Method? = null

    private var list: WeakReference<ViewGroup>? = null
    private var on = false
    /** The first row's place, px from the list's top. */
    private var top = 0
    /** vivo's top padding of the list as it set it last over an unlocked phone. */
    private var basePadding = Float.NaN
    private var heading: WeakReference<View>? = null

    fun install(loader: ClassLoader, barState: () -> Int) {
        this.barState = barState
        runCatching {
            val type = HookDiagnostics.findClass(STACK, false, loader)
            val update = type.diagnosticMethod("updateTopPadding", Float::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            updateTopPadding = update
            HookBridge.hookMethod(update, object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    val wanted = param.args[0] as? Float ?: return
                    if (list?.get()?.let { it !== param.thisObject } == true) return
                    // Over the lock screen vivo puts its own padding in place of this value.
                    if (barState() == SHADE) basePadding = wanted
                    if (on) param.args[0] = max(wanted, top.toFloat())
                }
            })
        }.onFailure { HookDiagnostics.event("CoverSheet", "NOT_FOUND", "list top padding", it) }
    }

    /** The sheet comes: [stack]'s first row goes [top] px down, its heading makes way. */
    fun show(stack: ViewGroup, top: Int) {
        if (list?.get() !== stack) list = WeakReference(stack)
        on = true
        this.top = top
        beforeDraw()
        pad()
    }

    /** The sheet is gone: the list stands where vivo has it. Its heading comes back with [showHeading]. */
    fun hide() {
        if (!on) return
        on = false
        pad()
    }

    /** vivo's own value again, through the hook. */
    private fun pad() {
        val stack = list?.get() ?: return
        if (basePadding.isNaN()) return
        runCatching { updateTopPadding?.invoke(stack, basePadding, false) }
            .onFailure { HookDiagnostics.event("CoverSheet", "CALLBACK_ERROR", "list top padding", it) }
    }

    /** Before every draw of the shade window while the sheet is on: vivo shows its heading again on its own. */
    fun beforeDraw() {
        val stack = list?.get()?.takeIf { on } ?: return
        for (i in 0 until stack.childCount) {
            val child = stack.getChildAt(i)
            if (child.javaClass.name != HEADING) continue
            if (child.visibility != View.GONE) child.visibility = View.GONE
            if (heading?.get() !== child) {
                // Made again (a new theme, font size): the old one is not in the list any more.
                heading?.get()?.visibility = View.VISIBLE
                heading = WeakReference(child)
            }
            break
        }
    }

    fun showHeading() {
        heading?.get()?.visibility = View.VISIBLE
        heading = null
    }
}
