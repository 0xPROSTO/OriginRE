package zrx.zeroxware.systemui

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.widget.ImageView
import androidx.core.graphics.PathParser
import kotlin.math.roundToInt
import zrx.zeroxware.core.pixels

/** Small white masks, one per size and signal level. Each slot gets its own tintable drawable. */
internal object StatusGlyphs {
    private val cache = LruCache<String, Bitmap>(48)

    fun height(res: Resources) = (12 * res.displayMetrics.density).roundToInt()

    private inline fun mask(res: Resources, name: String, width: Int, height: Int, trim: Boolean = false,
                            draw: (Canvas, Paint) -> Unit): Bitmap {
        val key = "$name/$width/$height/${res.displayMetrics.densityDpi}"
        cache.get(key)?.let { return it }
        val bitmap = Bitmap.createBitmap(res.displayMetrics, width, height, Bitmap.Config.ARGB_8888)
        draw(Canvas(bitmap), Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        val result = if (trim) bitmap.trimSides() else bitmap
        cache.put(key, result)
        return result
    }

    // The original square slot leaves invisible side bearings on narrow glyphs such as the alarm.
    // Trim only the sides, once per cached mask, keeping the drawing's height and baseline.
    private fun Bitmap.trimSides(): Bitmap {
        val data = pixels() ?: return this
        var left = width
        var right = -1
        for (i in data.indices) {
            if (Color.alpha(data[i]) < 64) continue
            val x = i % width
            left = minOf(left, x)
            right = maxOf(right, x)
        }
        if (right < left || right - left + 1 == width) return this
        return Bitmap.createBitmap(this, left, 0, right - left + 1, height)
    }

    private fun ImageView.show(bitmap: Bitmap) {
        if ((drawable as? BitmapDrawable)?.bitmap !== bitmap) setImageDrawable(BitmapDrawable(resources, bitmap))
    }

    fun cell(view: ImageView, bars: Int, row: Int = 0) {
        val res = view.resources
        val h = height(res)
        val w = (h * 1.49f).roundToInt()
        view.show(mask(res, "cell$row/$bars", w, h) { canvas, paint ->
            canvas.scale(w / 219f, h / 147f)
            for (i in 0..3) {
                val x = i * 60.5f
                val bottom = when (row) { 1 -> 89f; 2 -> 144f; else -> 143f }
                val top = when (row) { 1 -> 45f - 14f * i; 2 -> 107f; else -> 89f - 28.5f * i }
                paint.alpha = if (i < bars) 255 else 62
                canvas.drawRoundRect(x, top, x + 37.5f, bottom, 18.75f, 18.75f, paint)
            }
        })
    }

    fun wifi(view: ImageView, level: Int) {
        val res = view.resources
        val h = height(res)
        val w = (h * 1.29f).roundToInt()
        view.show(mask(res, "wifi$level", w, h) { canvas, paint ->
            canvas.scale(w / 189f, h / 147f)
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeWidth = 26f
            paint.alpha = if (level >= 3) 255 else 62
            canvas.drawArc(-23f, 16.5f, 212f, 251.5f, 226f, 88f, false, paint)
            paint.alpha = if (level >= 2) 255 else 62
            canvas.drawArc(26f, 66f, 163f, 203f, 226.5f, 87f, false, paint)
            paint.alpha = if (level >= 1) 255 else 62
            paint.style = Paint.Style.FILL
            canvas.drawPath(PathParser.createPathFromPathData(
                "M72 112 Q94.5 94 117 112 Q124 119 117 126 L102 140 Q94.5 147 87 140 L72 126 Q65 119 72 112Z"
            ), paint)
        })
    }

    fun system(res: Resources, name: String, original: Drawable): Drawable? {
        val path = when (name) {
            "vivo_alarm_white", "stat_sys_alarm", "stat_sys_alarm_dim" -> ALARM
            "vivo_stat_sys_airplane_mode", "stat_sys_airplane_mode" -> PLANE
            "vivo_zen_important_white", "stat_sys_dnd" -> MOON
            "vivo_ringer_silent_white", "stat_sys_ringer_silent" -> SILENT
            "vivo_headset_white" -> HEADPHONES
            "vivo_permission_location_icon", "vivo_permission_location_icon_portrait", "ic_location" -> ARROW
            "vivo_wifi_hotspot_white", "vivo_stat_sys_hotspot" -> HOTSPOT
            else -> return null
        }
        val w = original.intrinsicWidth
        val h = original.intrinsicHeight
        if (w <= 0 || h <= 0) return null
        val bitmap = mask(res, name, w, h, trim = true) { canvas, paint ->
            val size = minOf(w, h).toFloat()
            canvas.translate((w - size) / 2f, (h - size) / 2f)
            canvas.scale(size / 24f, size / 24f)
            canvas.drawPath(PathParser.createPathFromPathData(path).apply { fillType = Path.FillType.EVEN_ODD }, paint)
        }
        return BitmapDrawable(res, bitmap)
    }

    // 24-unit silhouettes. The holes in the face and bell reveal the actual background.
    private const val ALARM =
        "M2.4 5.9C.3 2.4 4.7 -1.6 8.2 1.2Q4.6 2.4 2.4 5.9Z M21.6 5.9C23.7 2.4 19.3 -1.6 15.8 1.2Q19.4 2.4 21.6 5.9Z " +
        "M12 2.6A10.1 10.1 0 0 1 19.4 19.6L21.2 21.6Q22.2 23 20.6 23.6Q20 23.8 19.4 23.1L17.6 21.2Q12 24.5 6.4 21.2L4.6 23.1Q3.4 24.4 2.6 22.8Q2.4 22.2 2.8 21.6L4.6 19.6A10.1 10.1 0 0 1 12 2.6Z " +
        "M11 7Q11 5.4 12.8 6Q13.1 6.3 13.1 7V13Q13.1 14 12 14H7.4Q5.9 14 6.4 12.3Q6.6 12 7.4 12H11Z"
    private const val PLANE =
        "M1 6.7H3L5.5 9.8H10L6 .9H8.8L16.3 9.8H20C25 9.8 25 14.2 20 14.2H16.3L8.8 23.1H6L10 14.2H5.5L3 17.3H1L2 12Z"
    private const val MOON =
        "M12.4 1C9.6 7.8 16.3 15.3 23 12.2A11 11 0 1 1 12.4 1Z"
    private const val ARROW =
        "M20.9 1.1Q23.8 -.1 22.8 2.8L15 21.8Q14 24.2 13 21.7L10 14L2.3 11Q-.2 10 2.2 9Z"
    private const val SILENT =
        "M2 1Q2.8 .2 3.6 1L22.4 20.6Q23.5 21.8 21.9 22.7Q21.3 22.8 20.8 22.3L2 2.8Q1.2 1.9 2 1Z " +
        "M7.9 3.2Q8.9 2.5 10 2.3Q12 -1.9 14 2.3C19.8 3.7 18.6 10.3 19.5 14.8Z " +
        "M4.9 6.5L17.1 19.1H3.5Q1 19 2.5 16.6C5.3 13.5 3.8 10.5 4.9 6.5Z M9 20.6H15Q12 26.1 9 20.6Z"
    private const val HEADPHONES =
        "M1 15V11A11 11 0 0 1 23 11V15Q23 19 20 22Q19 23.5 16.6 22.6Q15 22 15.4 20L16.5 15Q17.1 12.4 20.6 13.7V11A8.6 8.6 0 0 0 3.4 11V13.7Q6.9 12.4 7.5 15L8.6 20Q9 22 7.4 22.6Q5 23.5 4 22Q1 19 1 15Z"
    private const val HOTSPOT =
        "M6 15.7A5.7 5.7 0 0 1 6 4.3H11A5.7 5.7 0 0 1 11 15.7H9.8V13.2H11A3.2 3.2 0 0 0 11 6.8H6A3.2 3.2 0 0 0 6 13.2Z " +
        "M18 8.3A5.7 5.7 0 0 1 18 19.7H13A5.7 5.7 0 0 1 13 8.3H14.2V10.8H13A3.2 3.2 0 0 0 13 17.2H18A3.2 3.2 0 0 0 18 10.8Z"
}
