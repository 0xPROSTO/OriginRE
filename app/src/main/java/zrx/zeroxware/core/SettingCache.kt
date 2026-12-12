package zrx.zeroxware.core

import android.content.ContentResolver
import android.database.ContentObserver
import android.provider.Settings
import java.util.concurrent.ConcurrentHashMap
import zrx.zeroxware.app.int
import zrx.zeroxware.app.on
import zrx.zeroxware.app.text

/**
 * `Settings.Global` values for callbacks that run on every notification or list pass: read once,
 * then kept current by a content observer instead of asking the settings cache on each call.
 * The observer writes the fresh value itself, so a read that raced a change cannot keep the old one.
 */
internal object SettingCache {
    /** Wraps the raw string: the map cannot hold null, and an unset key must stay cached too. */
    private class Value(val text: String?)

    private val values = ConcurrentHashMap<String, Value>()
    private val watched = ConcurrentHashMap.newKeySet<String>()

    fun string(key: String): String? {
        values[key]?.let { return it.text }
        val resolver = HookDiagnostics.currentApplication()?.contentResolver ?: return null
        // Watch before the first read: a change between the two then lands after it.
        if (watched.add(key) && !watch(resolver, key)) {
            watched.remove(key)
            return Settings.Global.getString(resolver, key)
        }
        values.putIfAbsent(key, Value(Settings.Global.getString(resolver, key)))
        return values[key]?.text
    }

    fun int(key: String, default: Int): Int = string(key)?.toIntOrNull() ?: default

    fun on(key: String) = int(key, 0) == 1

    private fun watch(resolver: ContentResolver, key: String) = runCatching {
        resolver.registerContentObserver(Settings.Global.getUriFor(key), false, object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) {
                values[key] = Value(Settings.Global.getString(resolver, key))
            }
        })
    }.onFailure { HookDiagnostics.event("SettingCache", "NOT_APPLIED", "observe $key", it) }.isSuccess
}
