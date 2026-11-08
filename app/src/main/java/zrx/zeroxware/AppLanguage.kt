package zrx.zeroxware

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

/** In-app language; UI strings carry both languages ([Txt], [t]) and pick by [current]. */
object AppLanguage {
    const val ENGLISH = "en"
    const val RUSSIAN = "ru"
    private const val PREFERENCES = "settings"
    private const val KEY = "app_language"

    var current by mutableStateOf(RUSSIAN)
        private set

    fun init(context: Context) {
        val stored = context.getSharedPreferences(PREFERENCES, 0).getString(KEY, null)
        current = stored ?: if (Locale.getDefault().language == ENGLISH) ENGLISH else RUSSIAN
    }

    fun set(context: Context, language: String) {
        current = language
        context.getSharedPreferences(PREFERENCES, 0).edit().putString(KEY, language).apply()
    }
}
