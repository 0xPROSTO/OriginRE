package zrx.zeroxware.notificationcenter

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.random.Random

/** A flash against the bottom edge, followed by hot gas and sparks falling back under gravity. */
internal class SheetImpact private constructor(private val density: Float) : Drawable() {
    companion object {
        private var running: ValueAnimator? = null

        fun stop() {
            running?.cancel()
        }

        fun play(root: View) {
            stop()
            val burst = SheetImpact(root.resources.displayMetrics.density)
            burst.setBounds(0, 0, root.width, root.height)
            root.overlay.add(burst)
            val animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 540L
                interpolator = LinearInterpolator()
                addUpdateListener {
                    burst.time = it.animatedFraction
                    burst.invalidateSelf()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        root.overlay.remove(burst)
                        running = null
                    }
                })
            }
            running = animator
            animator.start()
        }
    }

    private var time = 0f
    private val fire = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            0f, 0f, 1f,
            intArrayOf(0xffffffe3.toInt(), 0xffffce46.toInt(), 0xdfff6515.toInt(), 0x00ff3200),
            floatArrayOf(0f, 0.26f, 0.53f, 1f), Shader.TileMode.CLAMP
        )
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private class Spark {
        val x = Random.nextFloat() * 88f - 44f
        val vx = x * 3f + Random.nextFloat() * 380f - 190f
        val vy = 160f + Random.nextFloat() * 380f
        val size = 0.8f + Random.nextFloat() * 1.8f
        val life = 0.44f + Random.nextFloat() * 0.56f
    }

    private val sparks = Array(56) { Spark() }

    override fun draw(canvas: Canvas) {
        canvas.save()
        canvas.translate(bounds.exactCenterX(), bounds.bottom.toFloat())
        canvas.scale(density, density)
        val half = bounds.width() / (2f * density)
        val heat = (1f - time * 1.9f).coerceAtLeast(0f)
        if (heat > 0f) {
            val spread = 1f - heat * heat
            glow(canvas, 0f, 0f, half * (0.65f + spread), 30f + 92f * spread, heat)
            for (i in -3..3) {
                val rise = if (i % 2 == 0) 58f else 34f
                glow(canvas, i * (12f + spread * 26f), -rise * spread, 22f + spread * 37f,
                    18f + spread * rise, heat * heat)
            }
            stroke.color = 0xffffedaa.toInt()
            stroke.alpha = (215 * heat * heat).toInt()
            stroke.strokeWidth = 0.5f + 3f * heat
            val radius = half * (0.15f + spread)
            canvas.drawOval(-radius, -radius * 0.36f, radius, radius * 0.36f, stroke)
        }

        // Positions and the short trail behind each ember use the same ballistic path, in dp.
        for (spark in sparks) {
            if (time >= spark.life) continue
            val tail = (time - 0.045f * (1f - time)).coerceAtLeast(0f)
            val x = spark.x + spark.vx * time
            val y = time * (490f * time - spark.vy)
            val tx = spark.x + spark.vx * tail
            val ty = tail * (490f * tail - spark.vy)
            val fade = 1f - time / spark.life
            stroke.color = 0xffff681c.toInt()
            stroke.alpha = (180 * fade).toInt()
            stroke.strokeWidth = spark.size * 2.4f
            canvas.drawLine(tx, ty, x, y, stroke)
            stroke.color = 0xfffff4b0.toInt()
            stroke.alpha = (255 * (fade * 2f).coerceAtMost(1f)).toInt()
            stroke.strokeWidth = spark.size
            canvas.drawLine(tx, ty, x, y, stroke)
        }
        canvas.restore()
    }

    private fun glow(canvas: Canvas, x: Float, y: Float, rx: Float, ry: Float, opacity: Float) {
        canvas.save()
        canvas.translate(x, y)
        canvas.scale(rx, ry)
        fire.alpha = (255 * opacity).toInt()
        canvas.drawCircle(0f, 0f, 1f, fire)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
