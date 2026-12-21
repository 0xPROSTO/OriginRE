package zrx.zeroxware.notificationcenter

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.lang.ref.WeakReference
import zrx.zeroxware.app.on
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.diagnosticMethod

/**
 * vivo's round "clear all" cross under the shade's list, taken away. One method decides whether it
 * shows (`NotificationStackScrollLayout.setClearAllButtonVisibility`, run on every list change and
 * opening), so with the switch on it hides the button instead. vivo reads the rest off its
 * visibility: the list scrolls no further for it and touches go past it. Applies live.
 */
internal object ClearAllButton {
    const val SETTING = "zeroxware_no_clear_all"
    private const val TAG = "ClearAllButton"
    private const val STACK = "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"

    @Volatile private var on: Boolean? = null
    private var stack: WeakReference<View>? = null

    fun install(loader: ClassLoader) {
        val type = HookDiagnostics.findClass(STACK, false, loader)
        val update = type.diagnosticMethod("setClearAllButtonVisibility").apply { isAccessible = true }
        val button = type.getDeclaredField("mClearAllButton").apply { isAccessible = true }
        HookBridge.hookMethod(update, object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val list = param.thisObject as? View ?: return
                if (stack?.get() !== list) stack = WeakReference(list)
                if (!hidden()) return
                val cross = button.get(list) as? View ?: return
                cross.visibility = View.INVISIBLE
                param.result = null
                HookDiagnostics.applied(TAG, "clear all button hidden")
            }
        })
        refresh = { stack?.get()?.let { update.invoke(it) } }
    }

    private var refresh: () -> Unit = {}

    /**
     * The cover sheet is on with no place for the cross: in its lock screen look (the lock screen has
     * none, [SheetLock]), or in landscape with its clock beside the list ([CoverSheet.LANDSCAPE]):
     * vivo stands the cross at the screen's right edge there, over the cards or the clock.
     */
    @Volatile private var sheet = false

    fun sheet(on: Boolean) {
        if (sheet == on) return
        sheet = on
        runCatching(refresh).onFailure { HookDiagnostics.event(TAG, "REFRESH_ERROR", it.toString(), it) }
    }

    /** Whether the cross is taken away. */
    fun hidden(): Boolean = sheet || setting()

    private fun setting(): Boolean = on ?: run {
        val resolver = HookDiagnostics.currentApplication()?.contentResolver ?: return false
        fun read() = Settings.Global.getInt(resolver, SETTING, 0) == 1
        synchronized(this) {
            on ?: run {
                resolver.registerContentObserver(Settings.Global.getUriFor(SETTING), false, object : ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        on = read()
                        runCatching(refresh).onFailure { HookDiagnostics.event(TAG, "REFRESH_ERROR", it.toString(), it) }
                    }
                })
                read().also { on = it }
            }
        }
    }
}
