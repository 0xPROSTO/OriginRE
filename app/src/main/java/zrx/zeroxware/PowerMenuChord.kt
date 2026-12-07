package zrx.zeroxware

import android.view.KeyEvent
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The power menu on volume down + volume up, pressed together.
 *
 * Android 17 keeps its two-key chords in `KeyGestureController` as anonymous
 * `KeyCombinationManager.TwoKeysCombinationRule`s; on this firmware volume down + volume up is the
 * accessibility shortcut chord (`KeyGestureController$6`: `preCondition` = a shortcut is set up,
 * `execute` / `cancel` = start / stop the shortcut's countdown). With [SETTING] on that rule always
 * applies and its `execute` opens the power menu instead (`WindowManagerPolicy.showGlobalActions`,
 * the menu power + volume up opens), so the chord replaces the accessibility shortcut.
 *
 * The rule is found by its keys (`mKeyCode1` / `mKeyCode2`), not by its class number. Like any
 * active chord it keeps a volume key up to 150 ms (`COMBINE_KEY_DELAY_MILLIS`) for the other one,
 * and when the chord fires neither key changes the volume.
 */
object PowerMenuChord {
    const val SETTING = "zeroxware_power_menu_volume_keys"
    private const val FEATURE = "PowerMenuChord"
    private const val CONTROLLER = "com.android.server.input.KeyGestureController"
    private const val RULE = "com.android.server.input.KeyCombinationManager\$TwoKeysCombinationRule"
    private const val POLICY = "com.android.server.policy.WindowManagerPolicy"
    private val VOLUMES = setOf(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_UP)

    private val installed = AtomicBoolean(false)

    fun install(loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        val rule = HookDiagnostics.findClass(RULE, false, loader)
        val first = rule.getDeclaredField("mKeyCode1").apply { isAccessible = true }
        val second = rule.getDeclaredField("mKeyCode2").apply { isAccessible = true }
        fun volumes(self: Any?) = self != null && runCatching { setOf(first.getInt(self), second.getInt(self)) == VOLUMES }.getOrDefault(false)
        ServerSettings.watch(loader, SETTING)

        // KeyGestureController's own rules are its numbered inner classes.
        val rules = (1..64).mapNotNull { runCatching { Class.forName("$CONTROLLER\$$it", false, loader) }.getOrNull() }
            .filter { it != rule && rule.isAssignableFrom(it) }
        val chord = object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                if (!ServerSettings.on(SETTING) || !volumes(param.thisObject)) return
                when (param.method.name) {
                    "preCondition" -> param.result = true
                    "execute" -> { showPowerMenu(loader); param.result = null }
                    // Nothing pending to stop: the menu is already open.
                    "cancel" -> param.result = null
                }
            }
        }
        // A rule without its own preCondition always applies (the base class answers true).
        val hooked = rules.sumOf { type ->
            val own = type.declaredMethods.map { it.name }.toSet()
            listOf("preCondition", "execute", "cancel").filter { it in own }.sumOf { HookBridge.hookAllMethods(type, it, chord).size }
        }
        if (hooked == 0) HookDiagnostics.event(FEATURE, "UNSUPPORTED_SIGNATURE", "$CONTROLLER: no two-key rules (${rules.size} classes)")
        else HookDiagnostics.event(FEATURE, "INSTALLED", "system_server: $hooked methods in ${rules.size} rules")
    }

    /** `WindowManagerPolicy.showGlobalActions()`: the PhoneWindowManager posts it to its own handler. */
    private fun showPowerMenu(loader: ClassLoader) = runCatching {
        val policyType = loader.loadClass(POLICY)
        val policy = loader.loadClass("com.android.server.LocalServices").getMethod("getService", Class::class.java).invoke(null, policyType)
            ?: return@runCatching HookDiagnostics.event(FEATURE, "NOT_APPLIED", "no WindowManagerPolicy in LocalServices")
        policyType.getMethod("showGlobalActions").invoke(policy)
        HookDiagnostics.applied(FEATURE, "volume down + volume up opened the power menu")
    }.onFailure { HookDiagnostics.event(FEATURE, "CALLBACK_ERROR", "show the power menu", it) }
}
