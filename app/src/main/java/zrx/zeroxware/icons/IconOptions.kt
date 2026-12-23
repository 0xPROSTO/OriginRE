package zrx.zeroxware.icons

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import zrx.zeroxware.app.Keys

/**
 * The icon settings, read once and kept until one of them changes: binds come by the dozen
 * on every launcher start, and each would query them all otherwise.
 */
internal object IconOptions {
    private val keys = listOf(
        Keys.THEMED_ICONS, Keys.MONET_SCALE, Keys.GLASS_KEEP_ICONS, Keys.GLASS_DOCK_DIM, Keys.GLASS_WIDGETS,
        ThemedIconColors.SETTING_COLOR, ThemedIconColors.SETTING_INVERT,
        ThemedIcons.SETTING_THEMED_GLASS, ThemedIcons.SETTING_THEMED_GLASS_TONES, ThemedIcons.SETTING_GLASS_GLYPH,
        LiveIconPack.SETTING_PACK, LiveIconPack.SETTING_SCALE, LiveIconPack.SETTING_MONOCHROME, LiveIconPack.SETTING_TINT,
        LiveIconPack.SETTING_INVERT, LiveIconPack.SETTING_AUTO_RECOLOR, LiveIconPack.SETTING_REPLACE_BACKGROUND,
        FluxIcons.SETTING, FluxIcons.SETTING_COLOR, FluxIcons.SETTING_SHAPE, FluxIcons.SETTING_RADIUS, FluxIcons.SETTING_SIZE
    )
    @Volatile private var values: Map<String, String?>? = null
    private var observing = false

    fun of(context: Context): Map<String, String?> = values ?: synchronized(this) {
        values ?: read(context).also {
            values = it
            observe(context)
        }
    }

    /** Whether the switch [key] is on. */
    fun isOn(context: Context, key: String) = of(context).isOn(key)

    private fun read(context: Context) = keys.associateWith { Settings.Global.getString(context.contentResolver, it) }

    private fun observe(context: Context) {
        if (observing) return
        observing = true
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { values = null }
        }
        keys.forEach { context.contentResolver.registerContentObserver(Settings.Global.getUriFor(it), false, observer) }
    }
}

internal fun Map<String, String?>.isOn(key: String) = this[key] == "1"
