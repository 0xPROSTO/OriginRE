package zrx.zeroxware

import android.content.ContentResolver
import android.os.SystemClock
import android.provider.Settings

/**
 * Apps whose progress notifications stay out of the island under "Any progress": a comma-separated
 * list of package names in Settings.Global. Their own native ProgressStyle cards still follow
 * vivo's rules.
 */
object ProgressExclusions {
    const val SETTING = "zeroxware_progress_excluded"

    @Volatile private var cached: Set<String> = emptySet()
    @Volatile private var cachedAt = -TTL_MS

    fun parse(value: String?): Set<String> =
        value.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSortedSet()

    fun format(packages: Collection<String>): String = packages.toSortedSet().joinToString(",")

    fun read(resolver: ContentResolver): Set<String> {
        val now = SystemClock.uptimeMillis()
        if (now - cachedAt < TTL_MS) return cached
        return parse(Settings.Global.getString(resolver, SETTING)).also {
            cached = it
            cachedAt = now
        }
    }

    private const val TTL_MS = 2_000L
}
