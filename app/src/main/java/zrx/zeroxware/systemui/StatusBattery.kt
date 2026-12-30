package zrx.zeroxware.systemui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import androidx.core.graphics.PathParser
import kotlin.math.roundToInt

/** Horizontal meter. All coordinates share a 310 × 147 grid with a 283-unit body. */
internal object StatusBattery {
    fun widthForHeight(height: Int) = (height * 310f / 147f).roundToInt()

    private val body = PathParser.createPathFromPathData(
        "M54 0H229C266 0 283 17 283 54V93C283 130 266 147 229 147H54C17 147 0 130 0 93V54C0 17 17 0 54 0Z"
    )
    private val cap = PathParser.createPathFromPathData("M295 50Q324 73.5 295 97Z")
    private val bolt = PathParser.createPathFromPathData(
        "M10 -49Q17 -55 15 -45L6 -11H23Q31 -11 26 -3L-10 49Q-17 55 -15 45L-6 10H-23Q-31 10 -26 2Z"
    )
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val digits = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, 800, false)
        textSize = 130f
        textAlign = Paint.Align.CENTER
        isSubpixelText = true
    }
    private val bounds = Rect()
    private val labels = Array(101) { it.toString() }

    fun draw(canvas: Canvas, width: Int, height: Int, level: Int, tint: Int, charging: Boolean,
             saver: Boolean, percent: Boolean) {
        val scale = minOf(width / 310f, height / 147f)
        val save = canvas.save()
        try {
            canvas.translate(width - scale * 310f, (height - scale * 147f) * .5f)
            canvas.scale(scale, scale)
            val color = when {
                charging -> 0xff34c759.toInt()
                saver -> 0xffffcc00.toInt()
                level <= 20 -> 0xffff3b30.toInt()
                else -> tint
            }
            val light = Color.luminance(tint) > .5f
            paint.color = tint
            paint.alpha = (Color.alpha(tint) * .48f).toInt()
            canvas.drawPath(cap, paint)
            canvas.drawPath(body, paint)
            val fill = canvas.save()
            canvas.clipRect(0f, 0f, 283f * level / 100f, 147f)
            paint.color = color
            canvas.drawPath(body, paint)
            canvas.restoreToCount(fill)

            val ink = if (charging || saver || light) Color.BLACK else Color.WHITE
            if (percent) {
                val label = labels[level]
                digits.color = ink
                digits.textScaleX = 1f
                digits.textScaleX = minOf(1f, (if (charging) 170f else 236f) / digits.measureText(label))
                digits.getTextBounds(label, 0, label.length, bounds)
                canvas.drawText(label, if (charging) 108f else 141.5f, 73.5f - bounds.exactCenterY(), digits)
            }
            if (charging) {
                canvas.translate(if (percent) 222f else 141.5f, 73.5f)
                paint.color = ink
                canvas.drawPath(bolt, paint)
            }
        } finally {
            canvas.restoreToCount(save)
        }
    }
}
