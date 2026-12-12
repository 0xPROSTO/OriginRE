package zrx.zeroxware.systemui

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.lang.ref.WeakReference
import zrx.zeroxware.app.Keys
import zrx.zeroxware.app.on
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics

/**
 * Lock screen notifications that stay. vivo shows a notification on the lock screen only while it
 * "belongs to the keyguard": the flag is set when it arrives or updates while locked, and
 * `CentralSurfacesImpl.hideKeyguard` clears it on every unlock, so whatever was seen once is left
 * to the shade. After a SystemUI restart vivo also hides everything older than the lock.
 *
 * With the switch on, every notification counts as a lock screen one while vivo's own filter
 * (`vivoKeyguardNotificationFilter`) decides, and gets its own flag back right after, so turning
 * the switch off gives vivo's behaviour back at once. The rest of the filter stays: the per-app
 * lock screen switch, low priority, focus mode, ongoing rules. A notification it lets through is
 * marked as shown on the lock screen too, so an app set to hide details there keeps them hidden.
 * Applies live: a change re-runs vivo's keyguard filter.
 *
 * Notifications over the lock screen ([installOverlap]): when the list is long, scrolling it moves
 * rows above the line under the clock, where vivo's layout clips them (`clipTopAmount`). Without
 * the clip they would still go under the clock: vivo's lock screen (clock, widgets, the blurred
 * header of the notification centre) is `vivo_keyguard_overlay`, a later sibling of the
 * notification container in `notification_panel`, so it is drawn over the list. With the switch
 * on, vivo's clip line is at the screen top on the lock screen, and while rows are above the real
 * line the container is lifted above the overlay (translationZ), so they go over the clock up to
 * the screen edge. At
 * rest the order is vivo's, so the lock screen's own touches are untouched; the shade keeps its own.
 */
object LockscreenNotificationsHook {
    private const val PROVIDER = "com.android.systemui.statusbar.notification.interruption.VivoKeyguardNotificationVisibilityProviderImpl"
    private const val ENTRY = "com.android.systemui.statusbar.notification.collection.NotificationEntry"
    private const val AMBIENT = "com.android.systemui.statusbar.notification.stack.AmbientState"
    private const val VIVO_ALGORITHM = "com.vivo.systemui.statusbar.notification.stack.VivoStackScrollAlgorithm"
    private const val EXPANDABLE_VIEW = "com.android.systemui.statusbar.notification.row.ExpandableView"
    private const val VIEW_STATE = "com.android.systemui.statusbar.notification.stack.ExpandableViewState"
    /** The two layout strategies behind `ILayoutStrategy`, which hold the line under the clock. */
    private const val STRATEGIES = "com.vivo.systemui.statusbar.notification.stack.strategy"
    private val keys = listOf(Keys.LOCK_NOTIFICATIONS_ALWAYS, Keys.LOCK_NOTIFICATIONS_OVERLAP)
    private val values = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    @Volatile private var provider: WeakReference<Any>? = null
    /** vivo's own flags of the entries being filtered; the filter recurses into group children. */
    private val saved = ThreadLocal.withInitial { ArrayDeque<Pair<Any, Boolean>>() }

    fun install(loader: ClassLoader) {
        val providerType = HookDiagnostics.findClass(PROVIDER, false, loader)
        val entryType = HookDiagnostics.findClass(ENTRY, false, loader)
        val belongs = entryType.getDeclaredField("mBelongToKeyguard").apply { isAccessible = true }
        val shown = entryType.getDeclaredField("mShouldShowOnKeyguard").apply { isAccessible = true }
        val recovery = providerType.getDeclaredField("mRestartRecoveryActive").apply { isAccessible = true }
        val refresh = providerType.declaredMethods.firstOrNull {
            it.name.startsWith("notifyStateChanged") && it.parameterTypes.contentEquals(arrayOf(String::class.java))
        }?.apply { isAccessible = true }
        val filter = providerType.getDeclaredMethod("vivoKeyguardNotificationFilter", entryType)
        HookBridge.hookMethod(filter, object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                if (provider?.get() !== param.thisObject) {
                    provider = WeakReference(param.thisObject)
                    refreshFilter = { provider?.get()?.let { refresh?.invoke(it, "zeroxware") } }
                    observe()
                }
                if (!on(Keys.LOCK_NOTIFICATIONS_ALWAYS)) return
                val entry = param.args[0] ?: return
                saved.get().addLast(entry to belongs.getBoolean(entry))
                belongs.setBoolean(entry, true)
                if (recovery.getBoolean(param.thisObject)) recovery.setBoolean(param.thisObject, false)
            }

            override fun afterSafe(param: MethodHookParam) {
                val entry = param.args[0] ?: return
                val stack = saved.get()
                if (stack.lastOrNull()?.first !== entry) return
                belongs.setBoolean(entry, stack.removeLast().second)
                if (param.result == false && !shown.getBoolean(entry)) shown.setBoolean(entry, true)
            }
        })
        HookDiagnostics.applied("LockscreenNotificationsHook", "keyguard filter hooked, live refresh=${refresh != null}")
    }

    /**
     * vivo lays the list out with its own VivoStackScrollAlgorithm (AOSP's StackScrollAlgorithm is
     * not called on this firmware, which is why the first version of this switch never did
     * anything). On the lock screen it takes the line under the clock from its layout strategy
     * (`getClippingDrawStart`) and, in the same layout pass, clips every row above it
     * (`clipTopAmount`), hides rows that are wholly above it and the children of a group above the
     * group's clip (`hidden`, alpha 0). Zeroing the clip after the pass left the hidden rows hidden
     * and made rows come and go while scrolling, so the line itself is moved to the screen top:
     * vivo then clips and hides nothing. While a row is above the real line the container is lifted
     * over the overlay; it goes back as soon as the list is below the line again.
     *
     * Up to firmware 17.1.13.6 the algorithm asked a holder for the line with the AmbientState
     * (`getClippingDrawStart(AmbientState)`). From 17.1.13.26 it asks the holder for the current
     * strategy and that for the line, with no arguments (`current().getClippingDrawStart()`, only
     * from `resetViewStates`): the strategies' own getters are hooked, and the lock screen is the
     * one `resetViewStates` is laying out at the time.
     */
    fun installOverlap(loader: ClassLoader) {
        val ambient = HookDiagnostics.findClass(AMBIENT, false, loader)
        val onKeyguard = ambient.getDeclaredMethod("isOnKeyguard")
        val viewType = HookDiagnostics.findClass(EXPANDABLE_VIEW, false, loader)
        val stateOf = viewType.getMethod("getViewState")
        val stateType = HookDiagnostics.findClass(VIEW_STATE, false, loader)
        val top = stateType.getField("mYTranslation")
        val hidden = stateType.getField("hidden")
        val algorithm = HookDiagnostics.findClass(VIVO_ALGORITHM, false, loader)
        val host = algorithm.getDeclaredField("mHostView").apply { isAccessible = true }
        val strategy = algorithm.getDeclaredField("mLayoutStrategy").type
        val withState = runCatching { strategy.getMethod("getClippingDrawStart", ambient) }.getOrNull()
        val clipLines = if (withState != null) listOf(withState) else listOf("FollowLayoutStrategy", "NonFollowLayoutStrategy").map {
            HookDiagnostics.findClass("$STRATEGIES.$it", false, loader).getDeclaredMethod("getClippingDrawStart")
        }
        clipLines.forEach { clipLine ->
            HookBridge.hookMethod(clipLine, object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    val keyguard = if (param.args.isNotEmpty()) onKeyguard.invoke(param.args[0]) == true else laying.get() == true
                    if (!on(Keys.LOCK_NOTIFICATIONS_OVERLAP) || !keyguard) return
                    line = (param.result as? Float) ?: return
                    param.result = 0f
                }
            })
        }
        val layout = algorithm.getDeclaredMethod("resetViewStates", ambient, Int::class.javaPrimitiveType)
        HookBridge.hookMethod(layout, object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                laying.set(onKeyguard.invoke(param.args[0]) == true)
            }

            override fun afterSafe(param: MethodHookParam) {
                laying.set(false)
                val stack = host.get(param.thisObject) as? android.view.ViewGroup ?: return
                if (!on(Keys.LOCK_NOTIFICATIONS_OVERLAP) || onKeyguard.invoke(param.args[0]) != true) {
                    lift(stack, false)
                    return
                }
                val edge = line - 1f
                var above = false
                for (i in 0 until stack.childCount) {
                    val child = stack.getChildAt(i)
                    if (!viewType.isInstance(child) || child.visibility != android.view.View.VISIBLE) continue
                    val state = stateOf.invoke(child) ?: continue
                    if (!hidden.getBoolean(state) && top.getFloat(state) < edge) { above = true; break }
                }
                lift(stack, above && stack.alpha > 0f)
            }
        })
        HookDiagnostics.applied("LockscreenNotificationsHook", "lock screen clip line moved to the top in ${clipLines.joinToString { it.declaringClass.simpleName }}")
    }

    /** vivo's own line under the clock, from its last lock screen layout. */
    @Volatile private var line = 0f

    /** Whether the layout pass running on this thread is the lock screen's. */
    private val laying = ThreadLocal<Boolean>()

    /** Containers this hook lifted: only those are put back, any Z vivo sets stays its own. */
    private val lifted = java.util.Collections.newSetFromMap(java.util.WeakHashMap<android.view.View, Boolean>())
    private const val LIFT = 1f

    /** The notification container over (or back under) vivo's lock screen overlay. */
    private fun lift(stack: android.view.View, up: Boolean) {
        val container = stack.parent as? android.view.View ?: return
        if (up) {
            if (container.translationZ == LIFT) return
            container.translationZ = LIFT
            lifted += container
            HookDiagnostics.applied("LockscreenNotificationsHook", "list lifted over the lock screen")
        } else if (container in lifted) {
            container.translationZ = 0f
            lifted -= container
        }
    }

    private fun on(key: String): Boolean = values[key] ?: run {
        val app = HookDiagnostics.currentApplication() ?: return false
        observe()
        (Settings.Global.getInt(app.contentResolver, key, 0) == 1).also { values[key] = it }
    }

    private var observing = false
    /** Re-runs vivo's keyguard filter after a change. */
    @Volatile private var refreshFilter: (() -> Unit)? = null

    private fun observe() {
        if (observing) return
        val app = HookDiagnostics.currentApplication() ?: return
        observing = true
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                values.clear()
                runCatching { refreshFilter?.invoke() }.onFailure { HookDiagnostics.event("LockscreenNotificationsHook", "REFRESH_ERROR", it.toString(), it) }
            }
        }
        keys.forEach { app.contentResolver.registerContentObserver(Settings.Global.getUriFor(it), false, observer) }
    }
}
