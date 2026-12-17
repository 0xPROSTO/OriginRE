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
import zrx.zeroxware.core.diagnosticMethod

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
    private const val STACK = "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"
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
                saved.get()!!.addLast(entry to belongs.getBoolean(entry))
                belongs.setBoolean(entry, true)
                if (recovery.getBoolean(param.thisObject)) recovery.setBoolean(param.thisObject, false)
            }

            override fun afterSafe(param: MethodHookParam) {
                val entry = param.args[0] ?: return
                val stack = saved.get()!!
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
     *
     * A getter that small can be compiled into vivo's layout itself (ART inlines a call it knows
     * the receivers of), and the hook then never runs: the line stayed under the clock on 17.1.13.26.
     * Every lock screen pass asks for the line before it clips, so passes that never ask tell it:
     * the layout is then sent back to the interpreter ([deoptimize]), which calls the hooked getters.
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
                    if (!keyguard) return
                    asked.set(true)
                    if (!on(Keys.LOCK_NOTIFICATIONS_OVERLAP)) return
                    line = (param.result as? Float) ?: return
                    param.result = 0f
                    if (!moved) {
                        moved = true
                        HookDiagnostics.applied("LockscreenNotificationsHook", "lock screen clip line $line moved to the top")
                    }
                }
            })
        }
        val layout = algorithm.getDeclaredMethod("resetViewStates", ambient, Int::class.javaPrimitiveType)
        val stackTop = runCatching { ambient.getDeclaredField("mStackY").apply { isAccessible = true } }
            .onFailure { HookDiagnostics.event("LockscreenNotificationsHook", "NOT_FOUND", "list top", it) }.getOrNull()
        val scrollY = runCatching { ambient.getDeclaredField("mScrollY").apply { isAccessible = true } }
            .onFailure { HookDiagnostics.event("LockscreenNotificationsHook", "NOT_FOUND", "list scroll", it) }.getOrNull()
        val listState = expandedCheck(loader)
        HookBridge.hookMethod(layout, object : DiagnosticHook() {
            /** The list's top this pass laid out from the screen's top instead, px; 0 for none. */
            private var lent = 0f

            override fun beforeSafe(param: MethodHookParam) {
                val keyguard = onKeyguard.invoke(param.args[0]) == true
                laying.set(keyguard)
                asked.set(false)
                lent = 0f
                if (!keyguard || stackTop == null || scrollY == null || !on(Keys.LOCK_NOTIFICATIONS_OVERLAP) || listState() != EXPANDED) return
                val state = param.args[0] ?: return
                val from = stackTop.getFloat(state)
                // The scroll is whole pixels: the rest of the top stays, the rows keep their places.
                val shift = from.toInt()
                if (shift <= 0) return
                stackTop.setFloat(state, from - shift)
                scrollY.setInt(state, scrollY.getInt(state) - shift)
                lent = from
                if (!topLent) {
                    topLent = true
                    HookDiagnostics.applied("LockscreenNotificationsHook", "expanded list stacks from the screen top, not $from")
                }
            }

            override fun afterSafe(param: MethodHookParam) {
                laying.set(false)
                if (lent > 0f) {
                    val state = param.args[0]
                    runCatching {
                        scrollY?.setInt(state, scrollY.getInt(state) + lent.toInt())
                        stackTop?.setFloat(state, lent)
                    }
                    lent = 0f
                }
                val stack = host.get(param.thisObject) as? android.view.ViewGroup ?: return
                if (!on(Keys.LOCK_NOTIFICATIONS_OVERLAP) || onKeyguard.invoke(param.args[0]) != true) {
                    lift(stack, false)
                    return
                }
                if (asked.get() == true) unasked = 0
                else if (!deoptimized && stack.childCount > 0 && ++unasked >= UNASKED_PASSES) {
                    deoptimized = true
                    deoptimize(layout, stack)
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
        // The expanded list clips its rows again before every frame (NotificationStackScrollLayout's
        // pre-draw: setClipTopAmount by getClipTopDuringAnimation, the line under the clock), past the layout.
        runCatching {
            val stackType = HookDiagnostics.findClass(STACK, false, loader)
            val ambientField = stackType.getDeclaredField("mAmbientState").apply { isAccessible = true }
            HookBridge.hookMethod(stackType.diagnosticMethod("getClipTopDuringAnimation"), object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    if ((param.result as? Int ?: -1) < 0 || !on(Keys.LOCK_NOTIFICATIONS_OVERLAP)) return
                    val state = ambientField.get(param.thisObject) ?: return
                    if (onKeyguard.invoke(state) == true) param.result = -1
                }
            })
        }.onFailure { HookDiagnostics.event("LockscreenNotificationsHook", "NOT_FOUND", "expanded list clip", it) }
        // 17.1.13.26 fades the expanded lock screen list out under the clock (mFadingEdgeActive, only with
        // vivo's lock screen glass): updateClipping cuts the list at that line (clip bounds from it down,
        // rows over the clock were cut flat), and dispatchDraw erases the band under it with a DST_OUT
        // gradient as tall as the top row has scrolled past the line (up to
        // vivo_keyguard_fullshade_fading_edge_length). With rows over the clock that band is a pale strip
        // across the card on the line: on the lock screen the fade stays off.
        runCatching {
            val stackType = HookDiagnostics.findClass(STACK, false, loader)
            val ambientField = stackType.getDeclaredField("mAmbientState").apply { isAccessible = true }
            val active = stackType.getDeclaredField("mFadingEdgeActive").apply { isAccessible = true }
            val clipping = stackType.getDeclaredMethod("updateClipping")
            HookBridge.hookMethod(stackType.diagnosticMethod("updateFadingEdgeState"), object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    if (!on(Keys.LOCK_NOTIFICATIONS_OVERLAP)) return
                    val stack = param.thisObject as? android.view.View ?: return
                    val state = ambientField.get(stack) ?: return
                    if (onKeyguard.invoke(state) != true) return
                    param.result = null
                    if (!fadeOff) {
                        fadeOff = true
                        HookDiagnostics.applied("LockscreenNotificationsHook", "lock screen list fade and clip under the clock kept off")
                    }
                    if (!active.getBoolean(stack)) return
                    active.setBoolean(stack, false)
                    clipping.invoke(stack)
                    stack.invalidate()
                }
            })
        }.onFailure { HookDiagnostics.event("LockscreenNotificationsHook", "NOT_FOUND", "list fade under the clock", it) }
        HookDiagnostics.applied("LockscreenNotificationsHook", "lock screen clip line moved to the top in ${clipLines.joinToString { it.declaringClass.simpleName }}")
    }

    /** The lock screen list's fade under the clock was kept off at least once (reported once). */
    @Volatile private var fadeOff = false

    /** vivo's own line under the clock, from its last lock screen layout. */
    @Volatile private var line = 0f

    /** Whether the layout pass running on this thread is the lock screen's. */
    private val laying = ThreadLocal<Boolean>()

    /** VivoKeyguardNotificationStateManage.mCurrentState of the expanded lock screen list (with its collapse button). */
    private const val EXPANDED = 2
    private const val STATE_MANAGE = "com.vivo.systemui.statusbar.notification.VivoKeyguardNotificationStateManage"
    /** The expanded list was laid out from the screen's top at least once (reported once). */
    @Volatile private var topLent = false

    /**
     * The state of vivo's lock screen list (pill, plain, expanded, stack); -1 when unknown. Only
     * the expanded list scrolls: rows scrolled past its top fold into vivo's stack there
     * (`overlapAmountTop`: smaller, fainter, under the next one), and that top is the list's top,
     * `AmbientState.mStackY`, the line under the clock. The others stand where vivo puts them.
     */
    private fun expandedCheck(loader: ClassLoader): () -> Int = runCatching {
        val type = HookDiagnostics.findClass(STATE_MANAGE, false, loader)
        val instance = type.getMethod("getInstance")
        val current = type.getDeclaredField("mCurrentState").apply { isAccessible = true }
        val read: () -> Int = { runCatching { current.getInt(instance.invoke(null)) }.getOrDefault(-1) }
        read
    }.onFailure { HookDiagnostics.event("LockscreenNotificationsHook", "NOT_FOUND", "lock screen list state", it) }
        .getOrDefault { -1 }

    /** The lock screen pass running on this thread asked for the line. */
    private val asked = ThreadLocal<Boolean>()
    /** Lock screen passes in a row, with the switch on, that never asked for the line. */
    private var unasked = 0
    private const val UNASKED_PASSES = 3
    @Volatile private var deoptimized = false
    /** The line was moved at least once (reported once). */
    @Volatile private var moved = false

    /**
     * vivo's lock screen layout [method] runs in the interpreter from now on, so the line getters
     * compiled into it are called (and hooked) again; [stack] is laid out anew with the line moved.
     */
    private fun deoptimize(method: java.lang.reflect.Member, stack: android.view.View) {
        runCatching {
            de.robv.android.xposed.XposedBridge::class.java
                .getDeclaredMethod("deoptimizeMethod", java.lang.reflect.Member::class.java)
                .invoke(null, method)
            HookDiagnostics.applied("LockscreenNotificationsHook", "lock screen layout never asked for the clip line, deoptimized")
        }.onFailure { HookDiagnostics.event("LockscreenNotificationsHook", "NOT_APPLIED", "deoptimize lock screen layout", it); return }
        // Not from within this pass: the list clears its update request after it.
        stack.post {
            runCatching {
                generateSequence<Class<*>>(stack.javaClass) { it.superclass }
                    .firstNotNullOf { runCatching { it.getDeclaredMethod("requestChildrenUpdate") }.getOrNull() }
                    .apply { isAccessible = true }.invoke(stack)
            }
                .onFailure { HookDiagnostics.event("LockscreenNotificationsHook", "CALLBACK_ERROR", "lock screen relayout", it) }
        }
    }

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
