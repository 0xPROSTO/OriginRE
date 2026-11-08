package zrx.zeroxware

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The expanded Origin Island card of the flashlight, drawn after the iPhone's: the torch at the
 * bottom throws a soft beam upwards, a solid arc marks how far the light reaches (its strength),
 * a dotted arc the full reach, and a small sun sits past the arc's end. Dragging up and down sets
 * the strength through Camera2, sideways the width of the beam; the X300's torch has no beam
 * control, so the width is only drawn. Tapping the torch turns it off.
 */
class FlashlightIslandControlView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val callbackHandler = Handler(Looper.getMainLooper())
    private val cameraId = flashCameraId(context)
    private val maximum = maximumStrength(context).coerceAtLeast(1)
    private var strength = Settings.Global.getInt(context.contentResolver, SETTING_STRENGTH, maximum).coerceIn(1, maximum)
    private var enabled = Settings.Global.getInt(context.contentResolver, SETTING_ENABLED, 0) == 1
    /** How far the light reaches, 0..1; follows the finger while dragging and settles on [strength]. */
    private var reach = fraction(strength)
    /** Half the beam's angle, in degrees. */
    private var beam = Settings.Global.getInt(context.contentResolver, SETTING_BEAM, DEFAULT_BEAM).toFloat().coerceIn(MIN_BEAM, MAX_BEAM)
    /** The beam fades in as the card opens. */
    private var shown = 0f
    private var glow: Bitmap? = null
    private var glowDirty = true
    private var settle: ValueAnimator? = null
    private var appear: ValueAnimator? = null

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 1.7f * density
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val glyph = Path()
    private val glyphBounds = RectF()

    private var callbackRegistered = false
    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(id: String, active: Boolean) {
            if (id != cameraId) return
            enabled = active
            if (active && Build.VERSION.SDK_INT >= 33) {
                strength = runCatching { cameraManager.getTorchStrengthLevel(id) }.getOrDefault(strength).coerceIn(1, maximum)
                if (!dragging) reach = fraction(strength)
            }
            glowDirty = true
            describe()
            invalidate()
        }
    }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var downReach = 0f
    private var downBeam = 0f
    private var dragging = false

    init {
        isClickable = true
        isFocusable = true
        describe()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!callbackRegistered) {
            runCatching { cameraManager.registerTorchCallback(torchCallback, callbackHandler); callbackRegistered = true }
                .onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", "register torch callback", it) }
        }
        appear?.cancel()
        appear = ValueAnimator.ofFloat(shown, 1f).apply {
            duration = APPEAR_MS
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener {
                shown = it.animatedValue as Float
                glowDirty = true
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        if (callbackRegistered) runCatching { cameraManager.unregisterTorchCallback(torchCallback) }
        callbackRegistered = false
        appear?.cancel()
        settle?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = resolveSize((CARD_WIDTH_DP * density).roundToInt(), widthMeasureSpec)
        setMeasuredDimension(width, resolveSize((width * CARD_RATIO).roundToInt(), heightMeasureSpec))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        glow = null
        glowDirty = true
    }

    // Geometry, all from the card's size: the beam starts a little above the torch's head.
    private val originX get() = width / 2f
    private val originY get() = height * ORIGIN_Y
    private val fullReach get() = width * FULL_REACH
    private val radius get() = width * MIN_REACH + (fullReach - width * MIN_REACH) * reach

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val light = if (enabled) shown else 0f
        if (light > 0f) {
            if (glowDirty || glow == null) renderGlow()
            glow?.let { canvas.drawBitmap(it, null, RectF(0f, 0f, width.toFloat(), it.height / GLOW_SCALE), glowPaint) }
        }
        val arcs = if (enabled) shown else OFF_ARCS
        drawDots(canvas, arcs)
        val r = radius
        arcPaint.color = ARC
        arcPaint.alpha = (255 * arcs).roundToInt()
        canvas.drawArc(RectF(originX - r, originY - r, originX + r, originY + r), -90f - beam, 2 * beam, false, arcPaint)
        if (enabled) drawSun(canvas, r, shown)
        drawTorch(canvas)
    }

    /** The full reach: dots spaced evenly along the arc, as wide as the beam. */
    private fun drawDots(canvas: Canvas, alpha: Float) {
        val r = fullReach
        val sweep = Math.toRadians(2.0 * beam).toFloat()
        val count = (r * sweep / (DOT_SPACING_DP * density)).roundToInt().coerceAtLeast(2)
        dotPaint.color = DOTS
        dotPaint.alpha = ((DOTS ushr 24) * alpha).roundToInt()
        for (k in 0..count) {
            val angle = Math.toRadians((-beam + 2 * beam * k / count).toDouble())
            canvas.drawCircle(originX + r * sin(angle).toFloat(), originY - r * cos(angle).toFloat(), DOT_RADIUS_DP * density, dotPaint)
        }
    }

    /** A small sun just past the right end of the strength arc. */
    private fun drawSun(canvas: Canvas, r: Float, alpha: Float) {
        val angle = Math.toRadians((beam + SUN_ANGLE).toDouble())
        val distance = r + SUN_OFFSET_DP * density
        val cx = originX + distance * sin(angle).toFloat()
        val cy = originY - distance * cos(angle).toFloat()
        arcPaint.color = ARC
        arcPaint.alpha = (255 * alpha).roundToInt()
        val stroke = arcPaint.strokeWidth
        arcPaint.strokeWidth = 1.2f * density
        canvas.drawCircle(cx, cy, 2.7f * density, arcPaint)
        arcPaint.strokeWidth = stroke
        dotPaint.color = ARC
        dotPaint.alpha = (255 * alpha).roundToInt()
        for (k in 0 until 8) {
            val ray = Math.toRadians(k * 45.0)
            canvas.drawCircle(
                cx + 5f * density * cos(ray).toFloat(), cy + 5f * density * sin(ray).toFloat(), 0.75f * density, dotPaint
            )
        }
    }

    /**
     * The torch: a flat-topped head that narrows into a long handle, with its switch cut out of
     * the handle; light while on, grey while off.
     */
    private fun drawTorch(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val head = w * TORCH_HEAD
        val handle = w * TORCH_HANDLE
        val top = h * TORCH_TOP
        val bottom = h * TORCH_BOTTOM
        val neck = top + (bottom - top) * TORCH_NECK
        val shoulder = top + (neck - top) * 0.38f
        val cx = w / 2f
        val corner = head * 0.14f
        glyph.reset()
        glyph.moveTo(cx - head / 2 + corner, top)
        glyph.lineTo(cx + head / 2 - corner, top)
        glyph.quadTo(cx + head / 2, top, cx + head / 2, top + corner)
        glyph.lineTo(cx + head / 2, shoulder)
        glyph.lineTo(cx + handle / 2, neck)
        val end = handle * 0.36f
        glyph.lineTo(cx + handle / 2, bottom - end)
        glyph.quadTo(cx + handle / 2, bottom, cx + handle / 2 - end, bottom)
        glyph.lineTo(cx - handle / 2 + end, bottom)
        glyph.quadTo(cx - handle / 2, bottom, cx - handle / 2, bottom - end)
        glyph.lineTo(cx - handle / 2, neck)
        glyph.lineTo(cx - head / 2, shoulder)
        glyph.lineTo(cx - head / 2, top + corner)
        glyph.quadTo(cx - head / 2, top, cx - head / 2 + corner, top)
        glyph.close()
        // The switch, cut out of the handle.
        val switchTop = neck + (bottom - neck) * 0.2f
        val switchWidth = handle * 0.3f
        glyph.addRoundRect(
            RectF(cx - switchWidth / 2, switchTop, cx + switchWidth / 2, switchTop + (bottom - neck) * 0.22f),
            switchWidth / 2, switchWidth / 2, Path.Direction.CCW
        )
        glyph.fillType = Path.FillType.EVEN_ODD
        glyph.computeBounds(glyphBounds, true)
        glyphPaint.color = if (enabled) TORCH_ON else TORCH_OFF
        canvas.drawPath(glyph, glyphPaint)
    }

    /**
     * The beam, rendered per pixel at a reduced size: a bright core at the torch's head, the light
     * spread up to the strength arc, a faint haze out to the full reach and a dim glow around it
     * all. Its sides are soft over [BEAM_SOFTNESS] degrees.
     */
    private fun renderGlow() {
        glowDirty = false
        val w = (width * GLOW_SCALE).roundToInt().coerceAtLeast(1)
        // The whole card: the haze reaches below the torch, and an edge would show.
        val h = (height * GLOW_SCALE).roundToInt().coerceAtLeast(1)
        val bitmap = glow?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { glow = it }
        val pixels = IntArray(w * h)
        val ox = originX * GLOW_SCALE
        val oy = originY * GLOW_SCALE
        val r = radius * GLOW_SCALE
        val full = fullReach * GLOW_SCALE
        val card = width * GLOW_SCALE
        val power = shown * (0.62f + 0.38f * reach)
        for (y in 0 until h) for (x in 0 until w) {
            val dx = x + 0.5f - ox
            val dy = oy - (y + 0.5f)
            val distance = hypot(dx, dy)
            val angle = Math.toDegrees(atan2(abs(dx), dy).toDouble()).toFloat()
            val inside = smooth(beam + BEAM_SOFTNESS, beam - BEAM_SOFTNESS, angle)
            val beamLight = inside * (
                0.95f * exp(-distance / (0.3f * r)) +
                    0.6f * (1f - smooth(0.45f * r, 1.2f * r, distance)) +
                    0.16f * (1f - smooth(r, full * 1.1f, distance))
                )
            val core = exp(-(distance / (0.07f * card)).let { it * it })
            val haze = 0.13f * exp(-(distance / (0.6f * card)).let { it * it })
            val bright = (beamLight + core) * power
            val dim = haze * power
            val alpha = (bright + dim).coerceIn(0f, 1f)
            if (alpha <= 0.002f) continue
            // White at the head, lavender further out; the haze is a dusky violet.
            val t = smooth(0f, 1.1f, distance / r)
            val share = bright / (bright + dim)
            val red = share * lerp(255f, 178f, t) + (1 - share) * 92f
            val green = share * lerp(255f, 172f, t) + (1 - share) * 86f
            val blue = share * 255f + (1 - share) * 160f
            pixels[y * w + x] = ((alpha * 255f).roundToInt() shl 24) or (red.roundToInt() shl 16) or (green.roundToInt() shl 8) or blue.roundToInt()
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                settle?.cancel()
                downX = event.x
                downY = event.y
                downReach = reach
                downBeam = beam
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && hypot(event.x - downX, event.y - downY) > touchSlop) dragging = true
                if (dragging) {
                    beam = (downBeam + (event.x - downX) / width * BEAM_PER_WIDTH).coerceIn(MIN_BEAM, MAX_BEAM)
                    reach = (downReach + (downY - event.y) / (height * REACH_PER_HEIGHT)).coerceIn(0f, 1f)
                    val level = level(reach)
                    if (level != strength || !enabled) {
                        strength = level
                        enabled = true
                        applyTorch()
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    glowDirty = true
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (dragging) {
                    dragging = false
                    Settings.Global.putInt(context.contentResolver, SETTING_BEAM, beam.roundToInt())
                    settleReach()
                } else if (event.actionMasked == MotionEvent.ACTION_UP && touchesTorch(event.x, event.y)) {
                    enabled = !enabled
                    applyTorch()
                    performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun touchesTorch(x: Float, y: Float): Boolean {
        val slop = 14f * density
        return x >= glyphBounds.left - slop && x <= glyphBounds.right + slop && y >= glyphBounds.top - slop && y <= glyphBounds.bottom + slop
    }

    /** The arc eases onto the strength the torch was left at. */
    private fun settleReach() {
        settle?.cancel()
        settle = ValueAnimator.ofFloat(reach, fraction(strength)).apply {
            duration = SETTLE_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                reach = it.animatedValue as Float
                glowDirty = true
                invalidate()
            }
            start()
        }
    }

    private fun fraction(level: Int) = if (maximum > 1) (level - 1f) / (maximum - 1) else 1f

    private fun level(reach: Float) = (1 + reach * (maximum - 1)).roundToInt().coerceIn(1, maximum)

    private fun describe() {
        contentDescription = if (enabled) "Фонарик, яркость $strength из $maximum" else "Фонарик выключен"
    }

    private fun applyTorch() {
        val id = cameraId ?: return
        runCatching {
            if (!enabled) {
                cameraManager.setTorchMode(id, false)
            } else if (Build.VERSION.SDK_INT >= 33 && maximum > 1) {
                cameraManager.turnOnTorchWithStrengthLevel(id, strength)
            } else {
                cameraManager.setTorchMode(id, true)
            }
            Settings.Global.putInt(context.contentResolver, SETTING_ENABLED, if (enabled) 1 else 0)
            Settings.Global.putInt(context.contentResolver, SETTING_STRENGTH, strength)
            glowDirty = true
            describe()
            invalidate()
            if (enabled && Build.VERSION.SDK_INT >= 33 && maximum > 1) {
                val actual = cameraManager.getTorchStrengthLevel(id)
                HookDiagnostics.event(TAG, if (actual == strength) "APPLIED" else "NOT_APPLIED",
                    "strength requested=$strength actual=$actual maximum=$maximum")
            } else HookDiagnostics.applied(TAG, "torch requested=$enabled")
        }.onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", "apply torch", it) }
    }

    companion object {
        private const val TAG = "FlashlightIslandControlView"
        const val SETTING_ENABLED = "zeroxware_flashlight_enabled"
        const val SETTING_STRENGTH = "zeroxware_flashlight_strength"
        /** Half the beam's angle in degrees; drawn only. */
        const val SETTING_BEAM = "zeroxware_flashlight_beam"

        /** Card size; on the iPhone it is about seven tenths of the screen wide and 1.42 times as tall. */
        private const val CARD_WIDTH_DP = 232f
        private const val CARD_RATIO = 1.42f
        // Measured on the iPhone's card, as shares of its width or height.
        private const val ORIGIN_Y = 0.615f
        private const val FULL_REACH = 0.43f
        private const val MIN_REACH = 0.1f
        private const val TORCH_TOP = 0.668f
        private const val TORCH_BOTTOM = 0.845f
        private const val TORCH_HEAD = 0.112f
        private const val TORCH_HANDLE = 0.068f
        /** Where the head meets the handle, as a share of the torch's height. */
        private const val TORCH_NECK = 0.27f
        private const val SUN_ANGLE = 15f
        private const val SUN_OFFSET_DP = 4f
        private const val DOT_SPACING_DP = 6.5f
        private const val DOT_RADIUS_DP = 1.05f

        private const val DEFAULT_BEAM = 46
        private const val MIN_BEAM = 24f
        private const val MAX_BEAM = 64f
        private const val BEAM_SOFTNESS = 9f
        /** Degrees of beam per card width dragged sideways. */
        private const val BEAM_PER_WIDTH = 70f
        /** Share of the card's height dragged up for the full strength range. */
        private const val REACH_PER_HEIGHT = 0.45f
        private const val GLOW_SCALE = 1f / 3f
        /** Arcs stay faintly visible while the torch is off. */
        private const val OFF_ARCS = 0.3f
        private const val APPEAR_MS = 420L
        private const val SETTLE_MS = 160L

        private const val ARC = 0xFFE2E0F7.toInt()
        private const val DOTS = 0xB3FFFFFF.toInt()
        private const val TORCH_ON = 0xFFDCDAF6.toInt()
        private const val TORCH_OFF = 0xFF8E8E93.toInt()

        private fun smooth(edge0: Float, edge1: Float, x: Float): Float {
            val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
            return t * t * (3 - 2 * t)
        }

        private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

        fun flashCameraId(context: Context): String? {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            return runCatching {
                manager.cameraIdList.firstOrNull { id ->
                    val characteristics = manager.getCameraCharacteristics(id)
                    characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                        characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                }
            }.getOrNull()
        }

        /**
         * The brightest torch level that is still brighter than the one below it. The X300's HAL
         * reports six levels, but only 1–4 are torch currents (60, 111, 156, 195 mA per LED in the
         * aw36515 kernel log); 5 stays at 195 mA and 6 drops to 130 mA. vivo's own flashlight
         * panel offers the same four gears (`MoveGearLevel.GEAR_ONE`..`GEAR_MAX`) whenever
         * `persist.vendor.camera.vivo_torch` is set, so the levels above are left out there.
         */
        fun maximumStrength(context: Context): Int {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = flashCameraId(context) ?: return 1
            if (Build.VERSION.SDK_INT < 33) return 1
            val reported = runCatching {
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1
            }.getOrDefault(1)
            return if (vivoTorchGears()) reported.coerceAtMost(VIVO_TORCH_GEARS) else reported
        }

        private const val VIVO_TORCH_GEARS = 4

        private fun vivoTorchGears(): Boolean = runCatching {
            Class.forName("android.os.SystemProperties")
                .getMethod("getInt", String::class.java, Int::class.javaPrimitiveType)
                .invoke(null, "persist.vendor.camera.vivo_torch", 0) as Int > 0
        }.getOrDefault(false)
    }
}
