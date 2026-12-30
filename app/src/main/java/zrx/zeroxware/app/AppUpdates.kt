package zrx.zeroxware.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.net.Network
import android.os.PersistableBundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import java.net.URL
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import zrx.zeroxware.BuildConfig

private const val REPOSITORY = "0xPROSTO/OriginRE"
internal const val PROJECT_URL = "https://github.com/$REPOSITORY"
private const val LATEST = "https://api.github.com/repos/$REPOSITORY/releases/latest"

internal fun compareRelease(tag: String, installed: String): Int {
    fun parts(version: String): List<Int> {
        val fields = version.removePrefix("v").split('.')
        require(fields.size == 3 && fields.all { it.isNotEmpty() && it.all { c -> c in '0'..'9' } })
        return fields.map { it.toInt() }
    }
    val remote = parts(tag)
    val local = parts(installed)
    for (i in remote.indices) {
        if (remote[i] != local[i]) return remote[i].compareTo(local[i])
    }
    return 0
}

internal enum class CheckInterval(val minutes: Int, val label: Txt) {
    HALF_HOUR(30, Txt("Каждые 30 минут", "Every 30 minutes")),
    HOUR(60, Txt("Раз в час", "Every hour")),
    THREE_HOURS(180, Txt("Раз в 3 часа", "Every 3 hours")),
    SIX_HOURS(360, Txt("Раз в 6 часов", "Every 6 hours")),
    TWELVE_HOURS(720, Txt("Раз в 12 часов", "Every 12 hours")),
    DAY(1440, Txt("Раз в 24 часа", "Every 24 hours")),
    WEEK(10080, Txt("Раз в неделю", "Every week"));

    val millis get() = TimeUnit.MINUTES.toMillis(minutes.toLong())
}

internal data class UpdatePreferences(val auto: Boolean, val interval: CheckInterval) {
    fun save(prefs: SharedPreferences) = prefs.edit {
        putBoolean(AUTO, auto)
        putInt(INTERVAL, interval.minutes)
    }

    companion object {
        const val AUTO = "updates_auto"
        const val INTERVAL = "updates_interval_minutes"

        fun read(prefs: SharedPreferences): UpdatePreferences {
            val values = prefs.all
            val auto = values[AUTO]
            val minutes = values[INTERVAL]
            val interval = CheckInterval.entries.firstOrNull { it.minutes == minutes }
            // An older import could store arbitrary types. Never opt in on a malformed switch.
            val settings = UpdatePreferences(auto as? Boolean ?: (auto == null), interval ?: CheckInterval.DAY)
            if ((auto != null && auto !is Boolean) || (minutes != null && interval == null)) settings.save(prefs)
            return settings
        }
    }
}

private suspend fun fetchRelease(network: Network?): String = withContext(Dispatchers.IO) {
    val url = URL(LATEST)
    val connection = (network?.openConnection(url) ?: url.openConnection()) as HttpsURLConnection
    try {
        suspendCancellableCoroutine { continuation ->
            // JobService stops on the main thread. Interrupt blocking I/O off that thread.
            continuation.invokeOnCancellation {
                Dispatchers.IO.dispatch(EmptyCoroutineContext) { runCatching { connection.disconnect() } }
            }
            if (continuation.isActive) continuation.resumeWith(runCatching { readRelease(connection) })
        }
    } finally {
        connection.disconnect()
    }
}

private fun readRelease(connection: HttpsURLConnection): String {
    connection.connectTimeout = 10_000
    connection.readTimeout = 12_000
    connection.setRequestProperty("Accept", "application/vnd.github+json")
    connection.setRequestProperty("User-Agent", "ZeroXWare-OriginRE/${BuildConfig.VERSION_NAME}")
    check(connection.responseCode == 200)
    val json = connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
    check(!json.getBoolean("draft") && !json.getBoolean("prerelease"))
    val tag = json.getString("tag_name")
    compareRelease(tag, BuildConfig.VERSION_NAME)
    return tag.removePrefix("v")
}

/** Shared by the foreground UI and the system job. Only the schedule travels in settings backups. */
internal class AppUpdates(private val app: Context) {
    private val prefs = app.getSharedPreferences(MainViewModel.PREFS, Context.MODE_PRIVATE)
    private val cache = app.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val scheduler = app.getSystemService(JobScheduler::class.java)!!
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var request by mutableStateOf<Job?>(null)
    private var foreground: Job? = null
    private var catchUp: Job? = null

    var latest by mutableStateOf(cache.getString("release", null))
        private set
    var lastSuccess by mutableStateOf(cache.getLong("success", 0))
        private set
    var failed by mutableStateOf(cache.getBoolean("failed", false))
        private set
    val checking get() = request != null
    private var settings by mutableStateOf(UpdatePreferences.read(prefs))
    val enabled get() = settings.auto
    val interval get() = settings.interval
    var scheduleFailed by mutableStateOf(false)
        private set
    val comparison get() = latest?.let { compareRelease(it, BuildConfig.VERSION_NAME) }

    fun checkNow() {
        if (foreground?.isActive == true) return
        foreground = scope.launch { checkRelease(null) }
    }

    /** A job owns its connection. A manual check can reuse its result or take over after a stop. */
    private suspend fun checkRelease(network: Network?) {
        while (true) {
            val current = request ?: break
            current.join()
            if (!current.isCancelled && (!failed || network == null)) return
        }
        request = coroutineContext.job
        try {
            val result = runCatching { fetchRelease(network) }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            if (network != null && !enabled) return
            failed = result.isFailure
            result.onSuccess {
                latest = it
                lastSuccess = System.currentTimeMillis()
            }
            cache.edit {
                putBoolean("failed", failed)
                putString("release", latest)
                putLong("success", lastSuccess)
            }
        } finally {
            request = null
        }
    }

    fun configure(auto: Boolean, frequency: CheckInterval = interval) {
        UpdatePreferences(auto, frequency).save(prefs)
        syncSchedule()
    }

    /** Reconcile restored settings and catch up if vivo deferred the job while the app was closed. */
    fun syncSchedule() {
        val previous = settings
        settings = UpdatePreferences.read(prefs)
        if (!enabled) {
            catchUp?.cancel()
            JOBS.forEach { scheduler.cancel(it) }
            cache.edit { remove(DUE) }
            scheduleFailed = false
            return
        }
        val pending = JOBS.firstNotNullOfOrNull { scheduler.getPendingJob(it) }
        val now = System.currentTimeMillis()
        val due = when {
            pending?.extras?.getInt(INTERVAL) == interval.minutes -> pending.extras.getLong(DUE)
            pending != null || settings != previous -> now + interval.millis
            cache.getInt(INTERVAL, 0) == interval.minutes && cache.contains(DUE) -> cache.getLong(DUE, now)
            lastSuccess > 0 -> lastSuccess + interval.millis
            else -> now
        }
        if (pending == null || pending.extras.getInt(INTERVAL) != interval.minutes) {
            if (pending != null) JOBS.forEach { scheduler.cancel(it) }
            schedule(JOBS.first(), due)
        } else if (cache.getLong(DUE, 0) != due) {
            rememberDue(due)
        }
        // Leave the network-constrained job pending even if the foreground attempt fails offline.
        if (!checking && now >= due && needsCheck(due, now)) {
            catchUp = scope.launch { checkRelease(null) }
        }
    }

    private fun needsCheck(due: Long, now: Long) = lastSuccess < due || lastSuccess + interval.millis <= now

    private fun current(params: JobParameters): Boolean {
        val due = params.extras.getLong(DUE)
        return enabled && params.extras.getInt(INTERVAL) == interval.minutes && cache.getLong(DUE, due) == due
    }

    /** Return true when the scheduler should retry this job with backoff. */
    suspend fun runScheduled(params: JobParameters): Boolean {
        if (!current(params)) return false
        val due = params.extras.getLong(DUE)
        val next = if (needsCheck(due, System.currentTimeMillis())) {
            checkRelease(params.network ?: return true)
            System.currentTimeMillis() + interval.millis
        } else {
            // A foreground request already covered this deadline.
            lastSuccess + interval.millis
        }
        if (!current(params)) return false
        return !schedule(JOBS.first { it != params.jobId }, next)
    }

    private fun rememberDue(due: Long) = cache.edit {
        putInt(INTERVAL, interval.minutes)
        putLong(DUE, due)
    }

    private fun schedule(id: Int, due: Long): Boolean {
        val job = JobInfo.Builder(id, ComponentName(app, UpdateCheckJob::class.java))
            .setPersisted(true)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setMinimumLatency((due - System.currentTimeMillis()).coerceAtLeast(0L))
            .setExtras(PersistableBundle().apply {
                putInt(INTERVAL, interval.minutes)
                putLong(DUE, due)
            })
            .build()
        scheduleFailed = runCatching { scheduler.schedule(job) }.getOrNull() != JobScheduler.RESULT_SUCCESS
        if (!scheduleFailed) rememberDue(due)
        return !scheduleFailed
    }

    private companion object {
        const val INTERVAL = UpdatePreferences.INTERVAL
        const val DUE = "due"
        val JOBS = listOf(3101, 3102)
    }
}

class UpdateCheckJob : JobService() {
    private val updates get() = (application as ZeroXWareApp).updates
    private val running = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        if (!updates.enabled) return false
        running[params.jobId] = CoroutineScope(Dispatchers.Main).launch {
            try {
                jobFinished(params, updates.runScheduled(params))
            } finally {
                if (running[params.jobId] === coroutineContext.job) running.remove(params.jobId)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return updates.enabled
    }
}
