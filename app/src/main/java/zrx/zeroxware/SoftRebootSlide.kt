package zrx.zeroxware

import android.app.Dialog
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.lang.reflect.InvocationTargetException

/**
 * "Swipe to soft restart" in vivo's power menu, a slider like "Swipe to restart".
 *
 * vivo's `VivoShutdownActionDialog` has a fourth slider, "Update and power off", above "Power off":
 * its slot is always laid out and only shown when the updater has an update waiting
 * (`mShowUpdate`, read in `enterAnimator`). That slider gets the restart icon and texts, the dialog
 * always shows it, and its end (`updateAndShutdown`) restarts the system instead of installing.
 * vivo's slide physics, sweep light and animations stay its own.
 *
 * The restart is `IActivityManager.restart()`: system_server sends ACTION_SHUTDOWN (userspace
 * only), stops and kills itself, and zygote starts it again; the kernel and root stay. SystemUI
 * holds SET_ACTIVITY_WATCHER, which that call checks, so no root is needed. The call does not
 * return: system_server dies inside it, so it runs on a thread of its own.
 *
 * With "verify to power off" on and the phone locked, the restart waits for the unlock as vivo's
 * own sliders do: `startVerify` with an operation of this module's, which `notifyUnlocked` hands
 * back here instead of to vivo's three.
 */
object SoftRebootSlide {
    const val SETTING = "zeroxware_soft_reboot_slide"
    private const val FEATURE = "SoftRebootSlide"
    private const val PACKAGE = "com.vivo.systemuiplugin.systemui.statusbar.globalactions"
    /** The plugin component SystemUI loads by name; the dialog is found in its class loader. */
    private const val COMPONENT = "$PACKAGE.VivoGlobalActionImp"
    private const val DIALOG = "$PACKAGE.VivoShutdownActionDialog"
    private const val STATE = "$PACKAGE.VivoGlobalActionsStateManager"
    /** vivo's verify operations are 1 power off, 2 restart, 3 update; this one is the module's. */
    private const val VERIFY_OPERATION = 41
    private const val ICON = "reboot_anim.json"

    private val hooked = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Class<*>, Boolean>())
    /** Dialogs whose update slider is the soft restart. */
    private val ours = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>())

    fun install() {
        ClassWatcher.watch(COMPONENT, null) { type -> type.classLoader?.let { hook(it, true) } }
        VivoPlugin.onLoaded { hook(it, false) }
    }

    private fun hook(loader: ClassLoader, report: Boolean) {
        val dialog = if (report) VivoPlugin.find(loader, DIALOG) else runCatching { Class.forName(DIALOG, false, loader) }.getOrNull()
        dialog ?: return
        if (!synchronized(hooked) { hooked.add(dialog) }) return
        val state = HookDiagnostics.findClass(STATE, false, loader)

        HookBridge.hookAllMethods(dialog, "initDialogView", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val owner = param.thisObject as? Dialog ?: return
                val on = Settings.Global.getInt(owner.context.contentResolver, SETTING, 1) == 1
                synchronized(ours) { if (on) ours.add(owner) else ours.remove(owner) }
                if (on) relabel(owner)
            }
        })
        HookBridge.hookAllMethods(dialog, "enterAnimator", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                if (!isOurs(param.thisObject)) return
                field(param.thisObject, "mShowUpdate").setBoolean(param.thisObject, true)
                space(param.thisObject)
            }
        })
        // vivo lays the cards out again on every size change, with the update card's own gap.
        HookBridge.hookAllMethods(dialog, "updateGridSystem", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                if (isOurs(param.thisObject)) space(param.thisObject)
            }
        })
        HookBridge.hookAllMethods(dialog, "updateAndShutdown", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val owner = param.thisObject
                if (!isOurs(owner)) return
                param.result = null
                val manager = field(owner, "mStateManager").get(owner)
                if (manager != null && manager.javaClass.getMethod("needVerifyToShutdownOrReboot").invoke(manager) == true) {
                    owner.javaClass.getMethod("exitDialog").invoke(owner)
                    manager.javaClass.getMethod("startVerify", Int::class.javaPrimitiveType).invoke(manager, VERIFY_OPERATION)
                    HookDiagnostics.event(FEATURE, "VERIFY", "soft restart waits for unlock")
                    return
                }
                restart()
            }
        })
        HookBridge.hookAllMethods(state, "notifyUnlocked", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val manager = param.thisObject
                val operation = field(manager, "mUserOperation")
                if (operation.getInt(manager) != VERIFY_OPERATION) return
                param.result = null
                operation.setInt(manager, 0)
                field(manager, "mState").setInt(manager, 0)
                restart()
            }
        })
        HookDiagnostics.applied(FEATURE, "VivoShutdownActionDialog update slider")
    }

    private fun isOurs(dialog: Any?) = dialog != null && synchronized(ours) { dialog in ours }

    private fun relabel(dialog: Dialog) {
        val ru = dialog.context.resources.configuration.locales[0].language == "ru"
        (field(dialog, "mUpdateDesc").get(dialog) as? TextView)?.text = if (ru) "Проведите для мягкой перезагрузки" else "Swipe to soft restart"
        (field(dialog, "mAboutToUpdateView").get(dialog) as? TextView)?.text = if (ru) "Подготовка к мягкой перезагрузке" else "About to soft restart"
        (field(dialog, "mUpdateRoot").get(dialog) as? View)?.contentDescription = if (ru) "Мягкая перезагрузка" else "Soft restart"
        field(dialog, "mUpdateImageView").get(dialog)?.let { it.javaClass.getMethod("setAnimation", String::class.java).invoke(it, ICON) }
    }

    /**
     * vivo leaves a wide gap under the update card (Power off sits at its usual place either way).
     * The card moves down to Power off by the gap Restart has under Power off, so the three are
     * evenly spaced and Power off and Restart stay where they always are. Each card's top margin
     * is its gap to the card above (the update card's, to the top of the screen).
     */
    private fun space(dialog: Any) {
        val update = field(dialog, "mUpdateRoot").get(dialog) as? View ?: return
        val shutdown = field(dialog, "mShutdownRoot").get(dialog) as? View ?: return
        val reboot = field(dialog, "mRebootRoot").get(dialog) as? View ?: return
        val updateParams = update.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val shutdownParams = shutdown.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val gap = (reboot.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: return
        val extra = shutdownParams.topMargin - gap
        if (extra <= 0) return
        updateParams.topMargin += extra
        shutdownParams.topMargin = gap
        update.layoutParams = updateParams
        shutdown.layoutParams = shutdownParams
    }

    /** Asks system_server to restart itself; it dies inside the call. */
    private fun restart() {
        HookDiagnostics.event(FEATURE, "RESTART", "IActivityManager.restart", once = false)
        Thread({
            try {
                val service = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
                service.javaClass.getMethod("restart").invoke(service)
            } catch (e: InvocationTargetException) {
                // DeadObjectException is the restart itself; anything else is a refusal.
                val cause = e.targetException
                if (cause !is android.os.DeadObjectException) HookDiagnostics.event(FEATURE, "RESTART_ERROR", cause.toString(), cause, once = false)
            } catch (e: Throwable) {
                HookDiagnostics.event(FEATURE, "RESTART_ERROR", e.toString(), e, once = false)
            }
        }, "zeroxware-soft-restart").start()
    }

    private fun field(owner: Any, name: String): java.lang.reflect.Field {
        var type: Class<*>? = owner.javaClass
        while (type != null) {
            runCatching { return type.getDeclaredField(name).apply { isAccessible = true } }
            type = type.superclass
        }
        throw NoSuchFieldException(name)
    }
}
