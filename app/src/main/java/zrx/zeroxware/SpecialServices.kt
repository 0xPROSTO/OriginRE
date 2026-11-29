package zrx.zeroxware

import android.content.res.Resources
import de.robv.android.xposed.XC_MethodHook.MethodHookParam

/**
 * The control center's running services row reads "Работает спецслужб: 4" instead of
 * "Работает служб: 4". vivo's `VivoFrontServiceView` (and the theme overlay lambda that redraws
 * it) set `mFrontServiceText` from SystemUI's `plurals/vivo_running_services_description` with
 * `Resources.getQuantityString(id, count, count)`, so that call gets its result rewritten for
 * this one id. Other locales have no "служб" and stay as they are.
 */
object SpecialServices {
    private const val PLURAL = "vivo_running_services_description"

    /** 0 until resolved, -1 when SystemUI has no such plural. */
    @Volatile private var pluralId = 0

    fun install() {
        val method = Resources::class.java.getMethod(
            "getQuantityString", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Array<Any>::class.java,
        )
        HookBridge.hookMethod(method, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                if (param.args[0] as Int != pluralId()) return
                val text = param.result as? String ?: return
                if ("служб" in text && "спецслужб" !in text) param.result = text.replace("служб", "спецслужб")
            }
        })
        HookDiagnostics.applied("SpecialServices", "Resources.getQuantityString")
    }

    /** Read from SystemUI's own resources: a plugin's `Resources` passing through here may not know the id. */
    private fun pluralId(): Int {
        pluralId.takeIf { it != 0 }?.let { return it }
        val resources = HookDiagnostics.currentApplication()?.resources ?: return 0
        return resources.getIdentifier(PLURAL, "plurals", HookRouter.SYSTEMUI).let { if (it == 0) -1 else it }.also { pluralId = it }
    }
}
