package zrx.zeroxware

import android.content.Context
import android.provider.Settings
import android.util.Log
import java.util.concurrent.TimeUnit

/**
 * vivo's predictive back switch, a debug property that vivo resets to 0 on every boot. The
 * choice is kept in a setting of our own and put back after boot ([restore]).
 */
object PredictiveBack {
    const val PROPERTY = "persist.vivo.debug.predictive_back"
    private const val SETTING = "zeroxware_predictive_back"

    /** Remembers [enabled] for [restore]. */
    fun remember(context: Context, enabled: Boolean) {
        runCatching { Settings.Global.putInt(context.contentResolver, SETTING, if (enabled) 1 else 0) }
            .onFailure { Log.e("OriginPredictiveBack", "remember failed", it) }
    }

    /**
     * system_server, once booting finishes (ActivityManagerService.finishBooting): vivo keeps the
     * module app itself from starting on BOOT_COMPLETED, and of the processes that always run only
     * system_server may set this system_prop (SystemUI's platform_app may not).
     */
    fun restoreFromSystemServer(loader: ClassLoader) {
        val ams = HookDiagnostics.findClass("com.android.server.am.ActivityManagerService", false, loader)
        HookBridge.hookAllMethods(ams, "finishBooting", object : DiagnosticHook() {
            override fun afterSafe(param: de.robv.android.xposed.XC_MethodHook.MethodHookParam) {
                val context = runCatching {
                    ams.getDeclaredField("mContext").apply { isAccessible = true }.get(param.thisObject) as Context
                }.getOrNull() ?: return
                if (Settings.Global.getString(context.contentResolver, SETTING) != "1") return
                val properties = Class.forName("android.os.SystemProperties")
                if (properties.getMethod("get", String::class.java).invoke(null, PROPERTY) == "1") return
                properties.getMethod("set", String::class.java, String::class.java).invoke(null, PROPERTY, "1")
                HookDiagnostics.applied("PredictiveBack", "restored after boot")
            }
        })
    }

    /**
     * After boot: turns the property back on when it was on. A first run without a remembered
     * choice takes the property as it is now.
     */
    fun restore(context: Context) {
        val wanted = Settings.Global.getString(context.contentResolver, SETTING)
        val current = read() ?: return
        if (wanted == null) {
            remember(context, current)
            return
        }
        if (wanted == "1" && !current) Log.i("OriginPredictiveBack", "restored after boot: ${set(true).success}")
    }

    fun read(): Boolean? = runCatching {
        val process = ProcessBuilder("getprop", PROPERTY).redirectErrorStream(true).start()
        if (!process.waitFor(3, TimeUnit.SECONDS)) { process.destroyForcibly(); return null }
        when (process.inputStream.bufferedReader().readText().trim()) { "1" -> true; "0", "" -> false; else -> null }
    }.onFailure { Log.e("OriginPredictiveBack", "read failed", it) }.getOrNull()
    fun set(enabled: Boolean): RootResult = runCatching {
        val value = if (enabled) "1" else "0"
        val process = ProcessBuilder("su", "-c", "setprop $PROPERTY $value && [ \"\$(getprop $PROPERTY)\" = $value ]")
            .redirectErrorStream(true).start()
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return RootResult(false, "Root не ответил за 10 секунд")
        }
        val output = process.inputStream.bufferedReader().readText().take(2048)
        val success = process.exitValue() == 0 && read() == enabled
        Log.i("OriginPredictiveBack", "requested=$value verified=$success")
        RootResult(success, if (success) "Predictive back: $value (проверено getprop)" else "Не удалось изменить свойство: $output")
    }.getOrElse { Log.e("OriginPredictiveBack", "write failed", it); RootResult(false, it.message ?: "Ошибка root") }
}
