package zrx.zeroxware

import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.lang.reflect.Modifier

/**
 * Installs through Android's own installer screens instead of vivo's.
 *
 * vivo's installer (`com.android.packageinstaller`) still carries AOSP's second-generation flow
 * (`com.google.packageinstaller.v2.ui.InstallLaunch`) and sends a request there itself, but only
 * for a "special source" (Google's and CTS installers): at the end of `InstallStart.onCreate`,
 * `if (v && SDK >= 37 && isVersionTwoEnabled) -> InstallLaunch`, with the caller's name, uid and
 * source info in the extras. Every other install goes to vivo's intercept screen
 * (`PackageInterceptActivity`): the external-source prompt, the cloud registration / virus check
 * with its long wait, the "continue install" box.
 *
 * With [SETTING] on, `v` is set right after `b(Z)` (the device-policy check, the last call before
 * that branch; `v` is read nowhere in between), so vivo forwards everything there. AOSP's flow then
 * checks on its own the "unknown apps" permission of the caller, session ownership and device
 * policy. vivo's own checks (cloud scan, SuperGuard, its blocklist, child and health controls)
 * are skipped. Uninstalling stays vivo's.
 *
 * The names are this build's (12.4.2.x, R8): a missing method or field skips the feature with a
 * diagnostic record, and vivo's flow stays.
 */
object AospInstaller {
    const val PACKAGE = "com.android.packageinstaller"
    const val SETTING = "zeroxware_aosp_installer"
    private const val FEATURE = "AospInstaller"
    private const val START = "com.android.packageinstaller.InstallStart"
    private const val LAUNCH = "com.google.packageinstaller.v2.ui.InstallLaunch"
    /** `InstallStart.v`: the request comes from a special source, sent to [LAUNCH]. */
    private const val SPECIAL = "v"
    /** `InstallStart.b(boolean)`: checkDevicePolicyRestrictions, called just before the branch. */
    private const val POLICY = "b"

    fun install(loader: ClassLoader) {
        val start = runCatching { HookDiagnostics.findClass(START, false, loader) }.getOrElse {
            return HookDiagnostics.event(FEATURE, "CLASS_MISSING", START, it)
        }
        // Without AOSP's screens in this build there is nothing to forward to.
        runCatching { HookDiagnostics.findClass(LAUNCH, false, loader) }.onFailure {
            return HookDiagnostics.event(FEATURE, "CLASS_MISSING", LAUNCH, it)
        }
        val special = start.declaredFields.firstOrNull { it.name == SPECIAL && it.type == Boolean::class.javaPrimitiveType && !Modifier.isStatic(it.modifiers) }
        val policy = start.declaredMethods.firstOrNull {
            it.name == POLICY && it.returnType == Void.TYPE && it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType)) && !Modifier.isStatic(it.modifiers)
        }
        if (special == null || policy == null) return HookDiagnostics.event(FEATURE, "UNSUPPORTED_SIGNATURE", "$START#$POLICY(Z) / $SPECIAL:Z")
        special.isAccessible = true
        HookBridge.hookMethod(policy, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                if (!SettingCache.on(SETTING)) return
                if (special.getBoolean(param.thisObject)) return
                special.setBoolean(param.thisObject, true)
                HookDiagnostics.applied(FEATURE, "install request sent to AOSP's installer")
            }
        })
    }
}
