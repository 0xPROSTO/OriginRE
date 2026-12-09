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
    val allowed = setOf("android", "com.bbk.launcher2", "com.android.systemui", "com.vivo.systemuiplugin", HookRouter.MUSIC_CARD, HookRouter.SETTINGS, HookRouter.SMARTSHOT, AospInstaller.PACKAGE, CircleSearch.GOOGLE)
    fun required(context: Context): List<String> {
        fun on(key: String) = Settings.Global.getInt(context.contentResolver, key, 0) == 1
        val result = linkedSetOf("com.bbk.launcher2", "com.android.systemui", "com.vivo.systemuiplugin")
        // The key relay in system_server serves the dents and the power-hold assistant alike.
        if (on(EdgeKeys.SETTING_ENABLED) || on(EdgeKeys.SETTING_POWER_ASSISTANT) || on(CircleSearch.SETTING) || on(GmsGlobal.SETTING) || on(FcmWake.SETTING)) result.add("android")
        if (on(CircleSearch.SETTING)) result.add(CircleSearch.GOOGLE)
        if (on(Keys.ISLAND_LIKE) || on(Keys.ISLAND_PLAYBACK_MODE) || on(Keys.PLAYER_LYRICS)) result.add(HookRouter.MUSIC_CARD)
        if (Settings.Global.getString(context.contentResolver, Keys.ABOUT_BANNER).let { !it.isNullOrEmpty() && it != "0" } ||
            AboutSpecs.rows.any { !Settings.Global.getString(context.contentResolver, it.key).isNullOrEmpty() }) result.add(HookRouter.SETTINGS)
        if (Settings.Global.getInt(context.contentResolver, SystemNotices.SETTING_SCREENSHOT, 0) != 0) result.add(HookRouter.SMARTSHOT)
        if (on(AospInstaller.SETTING)) result.add(AospInstaller.PACKAGE)
        // The switch key under the keyboard is drawn by each keyboard's own process.
        val keyboards = if (on(ImeSwitchKey.SETTING) || on(ImeSwitchKey.SETTING_SWAP)) ImeSwitchKey.keyboards(context) else emptyList()
        return result.filter { it in allowed && (it == "android" || runCatching { context.packageManager.getApplicationInfo(it, 0) }.isSuccess) } +
            keyboards.filter { it !in result }
    }

    /**
     * Vector's name for system_server in a scope. Only a row of this name loads the module there
     * (`ConfigCache`); a row "android" is a package's own and loads it nowhere, so the framework is
     * asked for, and counted, by this name.
     */
    const val FRAMEWORK = "system"

    /** The scope as Vector lists it, in the names of [required] ("android" for the framework). */
    fun granted(scope: List<String>): List<String> = scope.filter { it != "android" }.map { if (it == FRAMEWORK) "android" else it }

    /** [required] names as a scope request takes them. */
    fun requestNames(packages: List<String>): List<String> = packages.map { if (it == "android") FRAMEWORK else it }

    /** Packages that load the module only once restarted after the scope took them in: they may be running already. */
    fun restartAfterGrant(context: Context, approved: Collection<String>): List<String> {
        val keyboards = ImeSwitchKey.installed(context)
        return approved.filter { it == AospInstaller.PACKAGE || it == CircleSearch.GOOGLE || it in keyboards }
    }

    /**
     * Packages in the scope the module does nothing in: neither a target nor a keyboard (one taken
     * in by Vector's "include new apps", say). They leave the scope again.
     */
    fun unused(context: Context, granted: Collection<String>): List<String> {
        val keyboards = ImeSwitchKey.installed(context)
        // A phone always has a keyboard: none read means the list failed, and nothing is removed.
        if (keyboards.isEmpty()) return emptyList()
        return granted.filter { it !in allowed && it != FRAMEWORK && it !in keyboards }
    }
}

data class ScopeState(val connected: Boolean = false, val message: String = "Включите ZeroXWare в Vector", val granted: List<String> = emptyList(), val missing: List<String> = emptyList())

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

    /**
     * A keyboard, the installer or the Google app running when the scope took it in gets the module
     * from its next start: every running process of it is killed now. Vector's own approval callback
     * never comes when its request could not be shown (vivo), so newly granted packages are found by
     * comparing the scope with the one seen last ([KNOWN]).
     */
    private fun restartGranted(app: Context, granted: List<String>) {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val known = prefs.getStringSet(KNOWN, null).orEmpty()
        prefs.edit().putStringSet(KNOWN, granted.toSet()).apply()
        val stale = ScopeTargets.restartAfterGrant(app, granted - known).filter { PACKAGE.matches(it) }
        if (stale.isEmpty()) return
        Log.i("ZeroXWareScope", "restart after grant: $stale")
        // Killed, not force-stopped: a force-stop of the current keyboard makes the system pick
        // another one as the default (InputMethodManagerService resets it); a killed one is bound
        // again as it was. An app's other processes are named `package:name`, which pidof does not
        // match: the Google app runs several, and one left alive kept running without the module.
        val names = stale.joinToString("|") { "$it|$it:*" }
        val script = "ps -A -o PID,NAME | while read -r pid name; do case \"\$name\" in $names) kill -9 \$pid;; esac; done"
        runCatching { ProcessBuilder("su", "-c", script).redirectErrorStream(true).start().waitFor() }
            .onFailure { Log.w("ZeroXWareScope", "restart after grant failed", it) }
    }

    private const val PREFS = "scope"
    private const val KNOWN = "granted"

    private val PACKAGE = Regex("[A-Za-z0-9_.]+")
    fun requestMissing() { worker.execute {
        val app = context ?: return@execute
        val framework = service ?: return@execute
        runCatching {
            ScopeTargets.unused(app, framework.scope).filter { PACKAGE.matches(it) }.takeIf { it.isNotEmpty() }?.let { unused ->
                Log.i("ZeroXWareScope", "removeScope=$unused")
                runCatching { framework.removeScope(unused) }.onFailure { Log.w("ZeroXWareScope", "removeScope failed", it) }
            }
            val granted = ScopeTargets.granted(framework.scope)
            restartGranted(app, granted)
            val missing = ScopeTargets.required(app).filter { it !in granted }
            Log.i("ZeroXWareScope", "granted=$granted missing=$missing")
            mutableState.value = ScopeState(true, if (missing.isEmpty()) "Vector: доступ предоставлен" else "Vector: требуется ${missing.joinToString()}", granted, missing)
            if (missing.isEmpty() || missing == lastRequest) return@runCatching
            lastRequest = missing
            val currentRequest = ++requestId
            Log.i("ZeroXWareScope", "requestScope=$missing")
            framework.requestScope(ScopeTargets.requestNames(missing), object : XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(approved: List<String>) {
                    ++requestId
                    Log.i("ZeroXWareScope", "Scope approved: $approved")
                    requestMissing()
                }
                override fun onScopeRequestFailed(message: String) { ++requestId; Log.e("ZeroXWareScope", message); mutableState.value = ScopeState(true, "Vector: $message", granted, missing) }
            })
            handler.postDelayed({
                if (currentRequest == requestId && service === framework) {
                    mutableState.value = ScopeState(true, "Vector не подтвердил запрос. Проверьте уведомление Vector или scope модуля в менеджере; нажмите для повтора", granted, mutableState.value.missing)
                    Log.w("ZeroXWareScope", "Scope consent callback timed out; no grant assumed")
                }
            }, 30_000)
        }.onFailure { Log.e("ZeroXWareScope", "Scope request failed", it); mutableState.value = ScopeState(service != null, "Ошибка Vector: ${it.message}") }
    } }
}
