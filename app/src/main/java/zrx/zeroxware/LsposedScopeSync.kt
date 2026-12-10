package zrx.zeroxware

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.concurrent.Executors

object ScopeTargets {
    /** Switches whose hooks live in system_server: they need the framework row and a restart that loaded the module there. */
    val SERVER_KEYS = setOf(EdgeKeys.SETTING_ENABLED, EdgeKeys.SETTING_POWER_ASSISTANT, CircleSearch.SETTING, GmsGlobal.SETTING, FcmWake.SETTING)

    val allowed = setOf("android", "com.bbk.launcher2", "com.android.systemui", "com.vivo.systemuiplugin", HookRouter.MUSIC_CARD, HookRouter.SETTINGS, HookRouter.SMARTSHOT, AospInstaller.PACKAGE, CircleSearch.GOOGLE)
    fun required(context: Context): List<String> {
        fun on(key: String) = Settings.Global.getInt(context.contentResolver, key, 0) == 1
        val result = linkedSetOf("com.bbk.launcher2", "com.android.systemui", "com.vivo.systemuiplugin")
        // The key relay in system_server serves the dents and the power-hold assistant alike.
        if (SERVER_KEYS.any(::on)) result.add("android")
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

/** [byCli]: read through Vector's command line, where the card's button adds [missing] itself. */
data class ScopeState(val connected: Boolean = false, val message: String = "Включите ZeroXWare в Vector", val granted: List<String> = emptyList(), val missing: List<String> = emptyList(), val byCli: Boolean = false)

/**
 * Framework-owned consent. No sqlite access or silent scope grants.
 *
 * Vector hands the module its service by calling the module's provider on behalf of the system
 * (uid 1000). Its daemon started by the temporary root's late-load runs as uid 2000, and Android
 * refuses that call ("Calling uid: 2000 doesn't match source uid: 1000"), so the service never
 * comes. Started as root instead, the same daemon ran out of memory within minutes and took
 * system_server down with it (10.12.2026). Without the service the app asks Vector's command line
 * through root, while the app is on screen: it reads whether the module is on and its scope, and
 * adds what is missing only when the card's button is pressed.
 */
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

    /** Whether the app's screen is up: only then is Vector's command line asked, see [viaCli]. */
    @Volatile var visible = false

    /** The card's button: through the service a request Vector shows; through the command line the grant itself. */
    fun grantMissing() {
        if (service != null) return requestAgain()
        worker.execute { context?.let { viaCli(it, grant = true) } }
    }

    private const val CLI = "/data/adb/modules/zygisk_vector/cli"
    private const val CLI_GAP_MS = 2_000L
    @Volatile private var lastCli = 0L

    /**
     * The module's state from Vector's command line, for when its service does not come. Settings
     * change all the time and each call starts a root shell and a Java process, so reads come at
     * most every [CLI_GAP_MS] and only while the app is on screen. Unused packages are not removed
     * here: that is left to the service, as is everything not asked for by a press.
     */
    private fun viaCli(app: Context, grant: Boolean) {
        if (!grant) {
            val wait = lastCli + CLI_GAP_MS - SystemClock.elapsedRealtime()
            if (wait > 0) { handler.removeCallbacks(refresh); handler.postDelayed(refresh, wait); return }
        }
        lastCli = SystemClock.elapsedRealtime()
        // No root or no command line: the state stays as it is.
        val modules = cli("modules", "ls") ?: return
        val mine = rows(modules).firstOrNull { it.optString("PACKAGE") == app.packageName }
        if (mine?.optString("STATUS") != "enabled") {
            mutableState.value = ScopeState(message = "Включите ZeroXWare в Vector", byCli = true)
            return
        }
        var granted = cliScope(app) ?: return
        if (grant) {
            val missing = ScopeTargets.required(app).filter { it !in granted && PACKAGE.matches(it) }
            if (missing.isNotEmpty()) {
                // The scope before the add is the one to compare with: only what the add brings
                // is restarted, also when nothing was seen before ([restartGranted]).
                restartGranted(app, granted)
                Log.i("ZeroXWareScope", "cli scope add $missing")
                cli("scope", "add", app.packageName, *ScopeTargets.requestNames(missing).map { "$it/${user()}" }.toTypedArray())
                granted = cliScope(app) ?: return
            }
        }
        restartGranted(app, granted)
        val missing = ScopeTargets.required(app).filter { it !in granted }
        Log.i("ZeroXWareScope", "cli granted=$granted missing=$missing")
        mutableState.value = ScopeState(true, if (missing.isEmpty()) "Vector: доступ предоставлен" else "Vector: требуется ${missing.joinToString()}", granted, missing, byCli = true)
    }

    private fun cliScope(app: Context): List<String>? = cli("scope", "ls", app.packageName)?.let { json ->
        ScopeTargets.granted(rows(json).filter { it.optInt("USER_ID", -1) == user() }.map { it.optString("APP_PACKAGE") })
    }

    private fun user() = android.os.Process.myUid() / 100_000

    private fun rows(json: JSONObject): List<JSONObject> = json.optJSONArray("data")?.let { array -> (0 until array.length()).mapNotNull { array.optJSONObject(it) } }.orEmpty()

    /** One command of Vector's CLI in JSON; null when it fails. Arguments are package names checked by [PACKAGE]. */
    private fun cli(vararg args: String): JSONObject? = runCatching {
        val command = "timeout 20 sh $CLI --json ${args.joinToString(" ")}"
        val process = ProcessBuilder("su", "-c", command).start()
        val out = process.inputStream.bufferedReader().readText()
        process.waitFor()
        JSONObject(out.substring(out.indexOf('{'))).takeIf { it.optBoolean("success") }
    }.onFailure { Log.w("ZeroXWareScope", "Vector CLI ${args.firstOrNull()} failed", it) }.getOrNull()

    /**
     * A keyboard, the installer or the Google app running when the scope took it in gets the module
     * from its next start: every running process of it is killed now. Vector's own approval callback
     * never comes when its request could not be shown (vivo), so newly granted packages are found by
     * comparing the scope with the one seen last ([KNOWN]). The first scope seen (a new install,
     * cleared data, an update from a build without [KNOWN]) has nothing to compare with: it is only
     * remembered, or every keyboard and the Google app would be killed for nothing. An empty read
     * (the service just bound, the CLI without rows) is not remembered either: at the next read
     * the whole scope would look new.
     */
    private fun restartGranted(app: Context, granted: List<String>) {
        if (granted.isEmpty()) return
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val known = prefs.getStringSet(KNOWN, null)
        prefs.edit().putStringSet(KNOWN, granted.toSet()).apply()
        if (known == null) return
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
        val framework = service ?: return@execute run { if (visible) viaCli(app, grant = false) }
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
