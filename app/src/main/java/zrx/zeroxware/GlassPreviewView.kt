package zrx.zeroxware

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import kotlin.math.roundToInt

/**
 * A live sample of the launcher's glass for the Glass settings: a busy backdrop (colour bands,
 * stripes and a word, so blur and refraction both show) under three icon plates that carry vivo's
 * own material. The plates get the calls the launcher makes for its glass icons — measured on the
 * X300 with [GlassStyleHook]'s samples — passed through the same [GlassStyleHook.Style] the hook
 * applies, so a slider here moves the glass the way it moves on the home screen.
 */
internal class GlassPreviewView(context: Context) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val plates = List(3) { View(context) }
    private var style = GlassStyleHook.Style(true, 0, 0f, 0f)
    /** False when this firmware's View has no vivo material: the plates fall back to a flat fill. */
    var supported = true
        private set

    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stripePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt(); strokeWidth = 3f * density }
    private val wordPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    init {
        setWillNotDraw(false)
        val size = (PLATE_DP * density).roundToInt()
        plates.forEachIndexed { index, plate ->
            addView(plate, LayoutParams(size, size, Gravity.CENTER_VERTICAL or Gravity.START))
            plate.tag = index
        }
    }

    fun setStyle(style: GlassStyleHook.Style) {
        this.style = style
        if (isAttachedToWindow) plates.forEach(::applyMaterial)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // Three plates spread evenly across the width.
        val size = plates.first().measuredWidth
        val gap = (width - 3 * size) / 4f
        plates.forEachIndexed { index, plate ->
            val x = (gap + index * (size + gap)).roundToInt()
            val y = (height - size) / 2
            plate.layout(x, y, x + size, y + size)
        }
        if (changed) plates.forEach(::applyMaterial)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post { plates.forEach(::applyMaterial) }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        bandPaint.shader = LinearGradient(0f, 0f, w, h, intArrayOf(0xFF3B2A8F.toInt(), 0xFFD9467A.toInt(), 0xFFF2A541.toInt(), 0xFF2BB3A3.toInt()), null, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, bandPaint)
        // Diagonal stripes: refraction bends them at the plates' edges.
        var x = -h
        while (x < w) {
            canvas.drawLine(x, h, x + h, 0f, stripePaint)
            x += 22f * density
        }
        wordPaint.textSize = h * 0.42f
        canvas.drawText("ZeroX", w / 2f, h / 2f + wordPaint.textSize * 0.36f, wordPaint)
    }

    private fun applyMaterial(plate: View) {
        if (plate.width <= 0) return
        val radius = plate.width * 0.26f
        val ok = runCatching {
            val f = Float::class.javaPrimitiveType!!
            val i = Int::class.javaPrimitiveType!!
            fun call(name: String, vararg args: Any) {
                val types = args.map { if (it is Float) f else i }.toTypedArray()
                View::class.java.getMethod(name, *types).invoke(plate, *args)
            }
            // Content type 1 samples this window's own drawing (the backdrop above); the launcher's 2
            // samples the wallpaper behind its window, which an app window covers.
            val applied = View::class.java.getMethod("setMaterial", i, i).invoke(plate, 0, 1) as? Boolean
            if (applied == false) HookDiagnostics.event("GlassPreviewView", "NOT_APPLIED", "setMaterial(0, 1)")
            View::class.java.getMethod("setMaterialDrawOnHwUnderlay", Boolean::class.javaPrimitiveType).invoke(plate, true)
            View::class.java.getMethod("setMaterialRegion", android.graphics.RectF::class.java, f)
                .invoke(plate, android.graphics.RectF(0f, 0f, plate.width.toFloat(), plate.height.toFloat()), radius)
            call("setGlassEffectCustomized", LENS_INTENSITY * style.refraction, LENS_RANGE * style.liquid)
            if (style.highlights) call("setGlassEffectInnerStrokeLight", -1, style.strokeAlpha(0.45f), 0f, 1f, 1f, style.strokeWidth(4), 0.4f)
            else call("setGlassEffectInnerStrokeLight", 0, 0f, 0f, 0f, 0f, 0, 0f)
            val masks = arrayOf<Any?>(
                0.02f * style.blur, 20f * style.saturation,
                0x00E1E5E2, 0.12205f, 0, 0x002F3230, 0.1f, 7, 0x00F8FBF9, 0.0245f, 0, 1f, 0
            )
            for (mask in 0 until 3) {
                val at = 2 + mask * 3
                masks[at] = style.color(masks[at] as Int)
                masks[at + 1] = style.opacity(masks[at + 1] as Float, masks[at + 2] as Int)
            }
            call("setMaterialCustomized", *masks.map { it!! }.toTypedArray())
            call("setMaterialCornerRadius", radius)
        }.isSuccess
        if (!ok) {
            supported = false
            plate.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = radius
                setColor(0x55FFFFFF)
            }
        }
        plate.invalidate()
    }

    private companion object {
        const val PLATE_DP = 64f
        /** vivo's lens for the launcher's glass: setGlassEffectCustomized(140, 60). */
        const val LENS_INTENSITY = 140f
        const val LENS_RANGE = 60f
    }
}
