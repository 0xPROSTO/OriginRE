package zrx.zeroxware

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

object ScopeTargets {
    val allowed = setOf("android", "com.bbk.launcher2", "com.android.systemui", "com.vivo.systemuiplugin", HookRouter.MUSIC_CARD, HookRouter.SETTINGS, HookRouter.SMARTSHOT)
    fun required(context: Context): List<String> {
        fun on(key: String) = Settings.Global.getInt(context.contentResolver, key, 0) == 1
        val result = linkedSetOf("com.bbk.launcher2", "com.android.systemui", "com.vivo.systemuiplugin")
        if (on(PopOutButtonsHook.SETTING_ENABLED) || on("zeroxware_predictive_back")) result.add("android")
        if (on(Keys.ISLAND_LIKE) || on(Keys.ISLAND_PLAYBACK_MODE)) result.add(HookRouter.MUSIC_CARD)
        if (Settings.Global.getString(context.contentResolver, Keys.ABOUT_BANNER).let { !it.isNullOrEmpty() && it != "0" } ||
            AboutSpecs.rows.any { !Settings.Global.getString(context.contentResolver, it.key).isNullOrEmpty() }) result.add(HookRouter.SETTINGS)
        if (Settings.Global.getInt(context.contentResolver, SystemNotices.SETTING_SCREENSHOT, 0) != 0) result.add(HookRouter.SMARTSHOT)
        return result.filter { it in allowed && (it == "android" || runCatching { context.packageManager.getApplicationInfo(it, 0) }.isSuccess) }
    }
}

data class ScopeState(val connected: Boolean = false, val message: String = "Включите ZeroXWare в Vector", val granted: List<String> = emptyList())

/** Framework-owned consent. No sqlite access or silent scope grants. */
object LsposedScopeSync {
    private val mutableState = MutableStateFlow(ScopeState())
    val state = mutableState.asStateFlow()
    @Volatile private var service: XposedService? = null
    private var context: Context? = null
    private var started = false
    @Volatile private var lastRequest = emptyList<String>()
    @Volatile private var requestId = 0
    private val worker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = Runnable { requestMissing() }
    @Synchronized fun start(app: Context) {
        if (started) return
        started = true
        context = app.applicationContext
        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(value: XposedService) { Log.i("ZeroXWareScope", "Service bound"); service = value; lastRequest = emptyList(); requestMissing() }
            override fun onServiceDied(value: XposedService) {
                if (service === value) { service = null; mutableState.value = ScopeState(message = "Связь с Vector потеряна") }
            }
        })
        app.contentResolver.registerContentObserver(Settings.Global.CONTENT_URI, true, object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) { handler.removeCallbacks(refresh); handler.postDelayed(refresh, 500) }
        })
    }
    fun requestAgain() { lastRequest = emptyList(); requestMissing() }
    fun requestMissing() { worker.execute {
        val app = context ?: return@execute
        val framework = service ?: return@execute
        runCatching {
            val granted = framework.scope.map { if (it == "system") "android" else it }
            val missing = ScopeTargets.required(app).filter { it !in granted }
            Log.i("ZeroXWareScope", "granted=$granted missing=$missing")
            mutableState.value = ScopeState(true, if (missing.isEmpty()) "Vector: доступ предоставлен" else "Vector: требуется ${missing.joinToString()}", granted)
            if (missing.isEmpty() || missing == lastRequest) return@runCatching
            lastRequest = missing
            val currentRequest = ++requestId
            Log.i("ZeroXWareScope", "requestScope=$missing")
            framework.requestScope(missing, object : XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(approved: List<String>) { ++requestId; Log.i("ZeroXWareScope", "Scope approved: $approved"); requestMissing() }
                override fun onScopeRequestFailed(message: String) { ++requestId; Log.e("ZeroXWareScope", message); mutableState.value = ScopeState(true, "Vector: $message", granted) }
            })
            handler.postDelayed({
                if (currentRequest == requestId && service === framework) {
                    mutableState.value = ScopeState(true, "Vector не подтвердил запрос. Проверьте уведомление Vector или scope модуля в менеджере; нажмите для повтора", granted)
                    Log.w("ZeroXWareScope", "Scope consent callback timed out; no grant assumed")
                }
            }, 30_000)
        }.onFailure { Log.e("ZeroXWareScope", "Scope request failed", it); mutableState.value = ScopeState(service != null, "Ошибка Vector: ${it.message}") }
    } }
}
