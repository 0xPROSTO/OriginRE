package zrx.zeroxware.notificationcenter

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import kotlin.math.max

/**
 * The lock screen wallpaper ([SheetWallpaper]), still and full screen, a little dimmed for the
 * clock (the dim is in the bitmaps). Coming in it is a blurred copy first that then comes into
 * focus ([setSharp]).
 */
internal class SheetWall(context: Context) : View(context) {
    init { CoverSheet.keepColors(this) }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val src = Rect()
    private val dst = RectF()
    private var sharp = -1f

    /** The pictures are drawn one over the other at their own alpha: no layer for the view's. */
    override fun hasOverlappingRendering() = false

    fun setSharp(value: Float) {
        if (value == sharp) return
        sharp = value
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val wallpaper = SheetWallpaper.bitmap
        val blurred = SheetWallpaper.blurred
        if (wallpaper == null) {
            canvas.drawColor(0xFF181819.toInt())
            if (SheetWallpaper.loading) postInvalidateDelayed(100L)
            return
        }
        if (sharp < 1f && blurred != null) {
            draw(canvas, blurred, w, h, 255)
            if (sharp > 0f) draw(canvas, wallpaper, w, h, (255 * sharp).toInt())
        } else {
            draw(canvas, wallpaper, w, h, 255)
        }
    }

    /** Fills the screen, keeping the picture's proportions (vivo's crop starts at its left). */
    private fun draw(canvas: Canvas, picture: Bitmap, w: Float, h: Float, alpha: Int) {
        val scale = max(w / picture.width, h / picture.height)
        val sw = (w / scale).toInt()
        val sh = (h / scale).toInt()
        val top = ((picture.height - sh) / 2).coerceAtLeast(0)
        src.set(0, top, sw, top + sh)
        dst.set(0f, 0f, w, h)
        paint.alpha = alpha
        canvas.drawBitmap(picture, src, dst, paint)
    }
}
