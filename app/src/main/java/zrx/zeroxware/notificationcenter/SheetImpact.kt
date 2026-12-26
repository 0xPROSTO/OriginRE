package zrx.zeroxware.notificationcenter

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** Cracks run out from the contact point while loose pieces tumble back down over the sheet. */
internal class SheetImpact private constructor(private val density: Float) : Drawable() {
    companion object {
        private var running: ValueAnimator? = null
        val playing get() = running != null

        fun stop() {
            running?.cancel()
        }

        fun play(root: View) {
            stop()
            val burst = SheetImpact(root.resources.displayMetrics.density)
            burst.setBounds(0, 0, root.width, root.height)
            root.overlay.add(burst)
            val animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 760L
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

        private fun between(low: Float, high: Float) = low + Random.nextFloat() * (high - low)
    }

    private var time = 0f
    private val flash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(0f, 0f, 1f, intArrayOf(-1, 0xaacef6ff.toInt(), 0x0052baff),
            floatArrayOf(0f, 0.22f, 1f), Shader.TileMode.CLAMP)
    }
    private val face = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(-0.5f, -0.75f, 0.45f, 0.8f,
            intArrayOf(0xfff4ffff.toInt(), 0x636bafcf, 0x3492dafa, 0xe7edffff.toInt(), 0x75284362),
            floatArrayOf(0f, 0.34f, 0.52f, 0.55f, 1f), Shader.TileMode.CLAMP)
    }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val facet = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xffe6faff.toInt() }

    // Each band continues the same radial fractures. Only some neighbouring cracks join up.
    private val cracks = Array(6) { Path() }
    private val splinters = Array(cracks.size) { Path() }
    private val origin = between(-22f, 22f)

    init {
        val rays = 15
        val tips = Array(rays) { PointF() }
        val lengths = IntArray(rays) { Random.nextInt(3, 7) }
        val angles = FloatArray(rays) { (it + between(0.08f, 0.92f)) * Math.PI.toFloat() / rays }
        val radii = floatArrayOf(9f, 23f, 44f, 81f, 134f, 209f)
        for ((band, radius) in radii.withIndex()) {
            for (i in tips.indices) {
                if (band >= lengths[i]) continue
                val angle = angles[i] + between(-0.055f, 0.055f)
                val r = radius * between(0.8f, 1.18f)
                val next = PointF(r * cos(angle), -r * sin(angle))
                val last = tips[i]
                cracks[band].fracture(last, next)
                if (i > 0 && band < lengths[i - 1] && Random.nextFloat() < 0.9f - band * 0.15f) {
                    splinters[band].fracture(tips[i - 1], next)
                }
                if (band >= 2 && Random.nextBoolean()) {
                    val fork = angle + between(-0.26f, 0.26f)
                    splinters[band].fracture(last, PointF(r * cos(fork), -r * sin(fork)))
                }
                tips[i] = next
            }
        }
    }

    private fun Path.fracture(a: PointF, b: PointF) {
        val x = b.x - a.x
        val y = b.y - a.y
        moveTo(a.x, a.y)
        for (i in 1..3) {
            val t = (i + between(-0.32f, 0.32f)) * 0.25f
            val bend = between(-0.10f, 0.10f)
            lineTo(a.x + x * t - y * bend, a.y + y * t + x * bend)
        }
        lineTo(b.x, b.y)
    }

    private class Shard(index: Int) {
        val size = when (index) {
            in 0..7 -> between(12f, 22f)
            in 8..26 -> between(5f, 11f)
            else -> between(1.3f, 4.5f)
        }
        val start = between(-65f, 65f)
        val vx = start * 3f + between(-235f, 235f)
        val vy = between(380f, 1030f)
        val spin = between(-420f, 420f)
        val tilt = between(0f, 6.28f)
        val tumble = between(5f, 15f)
        val width = between(0.24f, 0.69f)
        val tip = between(-0.65f, 0.65f)
        val side = between(-0.26f, 0.68f)
        val outline = Path().apply {
            moveTo(tip, -1f)
            lineTo(1f, side)
            lineTo(between(-0.9f, 0.4f), 1f)
            lineTo(-1f, between(-0.5f, 0.75f))
            close()
        }
        val bevel = Path().apply {
            moveTo(tip, -1f)
            lineTo(1f, side)
            lineTo(0.48f, side + 0.08f)
            close()
        }
    }

    private val shards = Array(66, ::Shard)

    override fun draw(canvas: Canvas) {
        canvas.save()
        canvas.translate(bounds.exactCenterX(), bounds.bottom.toFloat())
        canvas.scale(density, density)
        canvas.translate(origin, -5f)
        val light = (1f - time * 6f).coerceAtLeast(0f)
        if (light > 0f) {
            canvas.save()
            canvas.scale(240f - light * 120f, 15f + light * 36f)
            flash.alpha = (240 * light * light).toInt()
            canvas.drawCircle(0f, 0f, 1f, flash)
            canvas.restore()
        }
        drawCracks(canvas)
        for (shard in shards) drawShard(canvas, shard)
        canvas.restore()
    }

    private fun drawCracks(canvas: Canvas) {
        for (band in cracks.indices) {
            if (time < band * 0.016f) break
            val fade = ((0.94f - band * 0.07f - time) * 2.4f).coerceIn(0f, 1f)
            if (fade == 0f) continue
            val width = 1.08f - 0.13f * band
            // A dark lip just under the reflected edge keeps the split visible on light wallpaper.
            edge.color = 0xff0a1f34.toInt()
            edge.alpha = (180 * fade).toInt()
            edge.strokeWidth = width + 0.65f
            canvas.translate(0.3f, 0.52f)
            canvas.drawPath(cracks[band], edge)
            canvas.translate(-0.3f, -0.52f)
            edge.color = 0xffe3faff.toInt()
            edge.alpha = (235 * fade).toInt()
            edge.strokeWidth = width
            canvas.drawPath(cracks[band], edge)
            edge.alpha = (172 * fade).toInt()
            edge.strokeWidth = width * 0.64f
            canvas.drawPath(splinters[band], edge)
        }
    }

    private fun drawShard(canvas: Canvas, shard: Shard) {
        val y = time * (1230f * time - shard.vy)
        if (y > shard.size + 5f) return
        val x = shard.start + shard.vx * time
        val turn = cos(shard.tilt + shard.tumble * time)
        val glint = 1f - abs(turn)
        val fade = ((1f - time) * 3f).coerceAtMost(1f)
        canvas.save()
        canvas.translate(x, y)
        canvas.rotate(shard.spin * time + shard.tilt * 57.3f)
        canvas.scale(shard.size * shard.width * turn, shard.size)
        face.alpha = ((146 + 109 * glint) * fade).toInt()
        canvas.drawPath(shard.outline, face)
        facet.alpha = ((70 + 180 * glint) * fade).toInt()
        canvas.drawPath(shard.bevel, facet)
        edge.color = 0xffefffff.toInt()
        edge.strokeWidth = 0.84f / shard.size
        edge.alpha = ((165 + 90 * glint) * fade).toInt()
        canvas.drawPath(shard.outline, edge)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
