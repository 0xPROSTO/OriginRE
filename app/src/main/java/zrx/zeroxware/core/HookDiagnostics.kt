package zrx.zeroxware.core

import android.app.Application
import android.os.Process
import android.provider.Settings
import android.util.Log
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.io.File
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bounded diagnostics: no notification content, app names or arguments are logged.
 * Nothing here polls: records are flushed once, shortly after they arrive, and kill switches
 * are read once per process. A hooked process must be able to sleep.
 */
object HookDiagnostics {
    private const val TAG = "ZeroXWare"
    @Volatile var processName = ""
    private val seen = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var disabled: Set<String>? = null
    private data class Record(val line: String, val error: Throwable?, val important: Boolean)
    private val pending = LinkedBlockingQueue<Record>(8192)
    private val flushScheduled = AtomicBoolean(false)
    private val writer = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "ZeroXWare-diagnostics").apply { isDaemon = true }
    }

    private fun scheduleFlush(delayMs: Long = 800) {
        if (flushScheduled.compareAndSet(false, true)) {
            writer.schedule({
                flushScheduled.set(false)
                flush()
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    /** A process keeps its Application: found once, it is not looked up again. */
    @Volatile private var application: Application? = null
    private val currentApplicationMethod by lazy {
        runCatching {
            Class.forName("android.app.ActivityThread", false, Application::class.java.classLoader).getMethod("currentApplication")
        }.getOrNull()
    }

    /** Called from hot hooks (every notification list pass): no lookups once the Application exists. */
    fun currentApplication(): Application? = application ?: runCatching {
        currentApplicationMethod?.invoke(null) as? Application
    }.getOrNull()?.also { application = it }

    private fun flush() {
        if (pending.isEmpty()) return
        val app = currentApplication()
        if (app == null) {
            if (processName == "system_server") {
                // system_server never creates an Application. Drain at most 20 records per pass
                // to logcat instead of losing all startup/registration diagnostics.
                val records = ArrayList<Record>()
                pending.drainTo(records, 20)
                records.forEach { record ->
                    if (record.error == null) Log.i(TAG, record.line) else Log.e(TAG, record.line, record.error)
                }
                if (pending.isNotEmpty()) scheduleFlush(500)
            } else {
                // Other processes keep startup records until Application exists.
                scheduleFlush(2000)
            }
            return
        }
        val batch = ArrayList<Record>()
        pending.drainTo(batch)
        runCatching {
            val dir = File(app.filesDir, "zeroxware-diagnostics").apply { mkdirs() }
            val file = File(dir, "hooks-${Process.myPid()}.log")
            // Bound disk use to this and the previous process, max 2 MiB per file.
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(1)?.forEach { old ->
                if (old != file) old.delete()
            }
            if (file.length() > 2 * 1024 * 1024) file.writeText("[rotated]\n")
            file.appendText(batch.joinToString("\n", postfix = "\n") { record ->
                record.line + (record.error?.let { "\n" + Log.getStackTraceString(it) } ?: "")
            })
        }.onFailure { Log.e(TAG, "Cannot persist hook diagnostics", it) }
        // OEM logd has a 250 lines/second process limit. Full detail stays in the file.
        var ordinary = 0
        batch.forEach { record ->
            if (record.important || ordinary++ < 10) {
                if (record.error == null) Log.i(TAG, record.line) else Log.e(TAG, record.line, record.error)
            }
        }
    }

    /** [once]: a repeated line is dropped. Lines unique by design (traces, counters) pass false, so they are not kept in [seen]. */
    fun event(feature: String, stage: String, detail: String, error: Throwable? = null, once: Boolean = true) {
        if (once && !seen.add("$feature|$stage|$detail")) return
        val line = "time=${System.currentTimeMillis()} pid=${Process.myPid()} feature=$feature stage=$stage $detail"
        val important = error != null || stage in IMPORTANT
        if (!pending.offer(Record(line, error, important))) Log.e(TAG, "Diagnostics queue full: $line", error)
        else scheduleFlush()
    }

    private val IMPORTANT = setOf("APPLIED", "NOT_APPLIED", "MODULE_LOADED", "PACKAGE_READY", "UNSUPPORTED_SIGNATURE")

    fun feature(): String = Throwable().stackTrace.firstOrNull {
        it.className.startsWith("zrx.zeroxware.") &&
            it.className.substringAfterLast('.').substringBefore('$') !in
            setOf("HookDiagnostics", "HookDiagnosticsKt", "HookBridge", "DiagnosticHook", "ClassWatcher")
    }?.className?.substringAfterLast('.')?.substringBefore('$') ?: "entry"

    fun applied(feature: String, detail: String) = event(feature, "APPLIED", detail)

    /** Installs one [part] of a [feature] on its own: when it fails, the rest goes on without it. */
    inline fun guarded(feature: String, part: String, install: () -> Unit) {
        runCatching(install).onFailure { event(feature, "INSTALL_ERROR", part, it) }
    }

    /** What [find] finds in the firmware, or null: [what] is not there on every one, and its absence is only noted. */
    inline fun <T> optional(feature: String, what: String, find: () -> T): T? =
        runCatching(find).onFailure { event(feature, "NOT_FOUND", what, it) }.getOrNull()

    /** Does one thing at run time; a failure goes to the log under [what] and gives null. */
    inline fun <T> attempt(feature: String, what: String, action: () -> T): T? =
        runCatching(action).onFailure { event(feature, "CALLBACK_ERROR", what, it) }.getOrNull()

    /**
     * `settings put global zeroxware_disable_<Feature> 1` switches a feature's callbacks off.
     * Read once, as soon as the process has an Application; takes effect after a restart.
     */
    fun enabled(feature: String): Boolean {
        val blocked = disabled ?: loadKillSwitches() ?: return true
        return blocked.isEmpty() || feature !in blocked
    }

    /**
     * [enabled] read now through [context], for work done before the process has an Application
     * (when [enabled] cannot read and lets everything through) and for switches that follow a setting.
     */
    fun enabled(context: android.content.Context, feature: String): Boolean =
        runCatching { Settings.Global.getString(context.contentResolver, KILL_SWITCH + feature) != "1" }.getOrDefault(true)

    /** The kill switch's own key, for observers. */
    fun killSwitch(feature: String) = KILL_SWITCH + feature

    private const val KILL_SWITCH = "zeroxware_disable_"

    private fun loadKillSwitches(): Set<String>? {
        val app = currentApplication() ?: return null
        val blocked = mutableSetOf<String>()
        runCatching {
            // The settings provider takes no LIKE: it answers a whole-table query or one exact name.
            app.contentResolver.query(Settings.Global.CONTENT_URI, arrayOf("name", "value"), null, null, null)?.use { cursor ->
                val nameColumn = cursor.getColumnIndexOrThrow("name")
                val valueColumn = cursor.getColumnIndexOrThrow("value")
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameColumn) ?: continue
                    if (name.startsWith(KILL_SWITCH) && cursor.getString(valueColumn) == "1") blocked.add(name.removePrefix(KILL_SWITCH))
                }
            }
        }.onFailure { event("controls", "ERROR", "read kill switches", it) }
        if (blocked.isNotEmpty()) applied("controls", "kill switches on: ${blocked.sorted().joinToString()}")
        disabled = blocked
        return blocked
    }

    fun findClass(name: String): Class<*> = findClass(name, true, HookDiagnostics::class.java.classLoader)

    /** [feature]: whose class it is in the log; left out, the class that asks. */
    fun findClass(name: String, initialize: Boolean, loader: ClassLoader?, feature: String = feature()): Class<*> {
        return try {
            Class.forName(name, initialize, loader).also { event(feature, "CLASS_FOUND", name) }
        } catch (e: Throwable) {
            event(feature, "CLASS_MISSING", name, e)
            throw e
        }
    }
}

/** The method declared by this class; found or missing, it goes to the log under the class that asks. */
fun Class<*>.diagnosticMethod(name: String, vararg types: Class<*>?): Method =
    diagnosticMethodOf(HookDiagnostics.feature(), name, *types)

/** [diagnosticMethod] for a class that is a part of another one's [feature]. */
fun Class<*>.diagnosticMethodOf(feature: String, name: String, vararg types: Class<*>?): Method {
    return try {
        getDeclaredMethod(name, *types).also { HookDiagnostics.event(feature, "METHOD_FOUND", it.toString()) }
    } catch (error: Throwable) {
        HookDiagnostics.event(feature, "METHOD_MISSING", "${this.name}#$name(${types.joinToString { it?.name.orEmpty() }})", error)
        throw error
    }
}

/**
 * Every module callback is isolated; repeated failures disable that callback in this process.
 * The per-call path is allocation-light: keys are built once per hooked member, CALLBACK and
 * VALUE_CHANGED are recorded once, and nothing is read from Settings here.
 *
 * [owner] names the feature the hook belongs to (its kill switch and its group on the hook status
 * screen); left out, it is the class that creates the hook.
 */
abstract class DiagnosticHook(priority: Int = 50, owner: String? = null) : XC_MethodHook(priority) {
    companion object {
        private val active = ThreadLocal.withInitial { HashSet<DiagnosticHook>(4) }
        private val earlyField by lazy {
            runCatching { MethodHookParam::class.java.getDeclaredField("returnEarly").apply { isAccessible = true } }.getOrNull()
        }
    }
    internal val feature = owner ?: HookDiagnostics.feature()
    private class State(val key: String) {
        @Volatile var failures = 0
        @Volatile var called = false
        @Volatile var changed = false
    }
    private val states = ConcurrentHashMap<Member, Array<State>>()
    /** A side nobody overrode says so on its first call and costs nothing from then on. */
    @Volatile private var noBefore = false
    @Volatile private var noAfter = false
    protected open fun beforeSafe(param: MethodHookParam) {
        noBefore = true
    }
    protected open fun afterSafe(param: MethodHookParam) {
        noAfter = true
    }

    final override fun beforeHookedMethod(param: MethodHookParam) {
        if (!noBefore) invokeSafe(param, true)
    }
    final override fun afterHookedMethod(param: MethodHookParam) {
        if (!noAfter) invokeSafe(param, false)
    }

    private fun invokeSafe(param: MethodHookParam, before: Boolean) {
        val running = active.get()!!
        if (!running.add(this)) return
        try { invokeGuarded(param, before) } finally { running.remove(this) }
    }

    private fun stateOf(member: Member, before: Boolean): State {
        val pair = states[member] ?: run {
            val name = member.toString()
            arrayOf(State("$name:true"), State("$name:false")).also { states.putIfAbsent(member, it) }
        }
        return if (before) pair[0] else pair[1]
    }

    private fun invokeGuarded(param: MethodHookParam, before: Boolean) {
        val state = stateOf(param.method, before)
        if (state.failures >= 3 || !HookDiagnostics.enabled(feature)) return
        if (!state.called) {
            state.called = true
            HookDiagnostics.event(feature, "CALLBACK", state.key)
        }
        val args = param.args
        val saved = if (args.isNullOrEmpty()) args else args.copyOf()
        val result = param.result
        val error = param.throwable
        val early = if (before) earlyField else null
        val returnEarly = early?.let { runCatching { it.getBoolean(param) }.getOrNull() }
        try {
            if (before) beforeSafe(param) else afterSafe(param)
            if (!state.changed && (param.result !== result || (saved != null && !param.args.contentEquals(saved)))) {
                state.changed = true
                HookDiagnostics.event(feature, "VALUE_CHANGED", state.key)
            }
        } catch (e: Throwable) {
            state.failures++
            saved?.copyInto(param.args)
            if (error != null) param.throwable = error else param.result = result
            if (returnEarly != null) runCatching { early.setBoolean(param, returnEarly) }
            HookDiagnostics.event(feature, "CALLBACK_ERROR", "${state.key} attempt=${state.failures}", e)
        }
    }
}

/** The Xposed bridge with every hook's registration written to [HookDiagnostics]. */
object HookBridge {
    fun log(text: String) = XposedBridge.log(text)
    fun log(error: Throwable) {
        XposedBridge.log(error)
        Log.e("ZeroXWare", "hook error", error)
    }
    fun hookMethod(member: Member, callback: XC_MethodHook): XC_MethodHook.Unhook {
        val feature = (callback as? DiagnosticHook)?.feature ?: HookDiagnostics.feature()
        HookDiagnostics.event(feature, "METHOD_FOUND", member.toString())
        return XposedBridge.hookMethod(member, callback).also {
            HookDiagnostics.event(feature, "REGISTERED", member.toString())
        }
    }
    fun hookAllMethods(type: Class<*>, name: String, callback: XC_MethodHook): Set<XC_MethodHook.Unhook> {
        val feature = (callback as? DiagnosticHook)?.feature ?: HookDiagnostics.feature()
        val methods = type.declaredMethods.filter { it.name == name }
        if (methods.isEmpty()) HookDiagnostics.event(feature, "METHOD_MISSING", "${type.name}#$name")
        return methods.mapNotNull { method ->
            runCatching { hookMethod(method, callback) }.onFailure { HookDiagnostics.event(feature, "REGISTER_ERROR", method.toString(), it) }.getOrNull()
        }.toSet()
    }
    fun hookAllConstructors(type: Class<*>, callback: XC_MethodHook): Set<XC_MethodHook.Unhook> =
        type.declaredConstructors.mapNotNull { constructor ->
            runCatching { hookMethod(constructor, callback) }.onFailure { log(it) }.getOrNull()
        }.toSet()
}

/**
 * One shared `ClassLoader.loadClass` hook per process instead of one per feature. The callback is
 * a plain hook with a single map lookup by class name, so it costs next to nothing per load.
 * Each watcher sees each loaded class once, also when several loaders load the same name.
 */
object ClassWatcher {
    private class Watcher(val onLoaded: (Class<*>) -> Unit) {
        val seen: MutableSet<Class<*>> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())
        fun deliver(type: Class<*>) {
            if (!synchronized(seen) { seen.add(type) }) return
            runCatching { onLoaded(type) }.onFailure { HookDiagnostics.event("ClassWatcher", "CALLBACK_ERROR", type.name, it) }
        }
    }
    private val watchers = ConcurrentHashMap<String, MutableList<Watcher>>()
    private val installed = AtomicBoolean(false)

    /** Calls [onLoaded] for every loader that loads [name], including one already loaded by [loader]. */
    fun watch(name: String, loader: ClassLoader?, onLoaded: (Class<*>) -> Unit) {
        val watcher = Watcher(onLoaded)
        watchers.getOrPut(name) { java.util.concurrent.CopyOnWriteArrayList() }.add(watcher)
        install()
        loader?.let { runCatching { Class.forName(name, false, it) }.getOrNull() }?.let(watcher::deliver)
    }

    private fun install() {
        if (!installed.compareAndSet(false, true)) return
        HookBridge.hookAllMethods(ClassLoader::class.java, "loadClass", object : XC_MethodHook(Int.MIN_VALUE) {
            override fun afterHookedMethod(param: MethodHookParam) {
                val type = param.result as? Class<*> ?: return
                val list = watchers[type.name] ?: return
                list.forEach { it.deliver(type) }
            }
        })
    }
}
