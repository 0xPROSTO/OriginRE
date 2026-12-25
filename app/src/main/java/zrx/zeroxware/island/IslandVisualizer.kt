package zrx.zeroxware.island

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.Choreographer
import android.view.View
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import zrx.zeroxware.core.ClassWatcher
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.SettingCache
import zrx.zeroxware.core.diagnosticMethod
import zrx.zeroxware.core.findField
import zrx.zeroxware.core.requireField

/**
 * Replaces vivo's looped five-bar keyframe wave in the collapsed Origin Island
 * (`com.vivo.island.widget.music.IslandMusicWaveView`) with a real-time spectrum equalizer
 * driven by [AudioSpectrum] and [EqualizerBars].
 *
 * Album-art colors still come from vivo's `prepareColors(int[])` / `setColors(int[])` and
 * crossfade over 250 ms. Capture and frame callbacks stop automatically when playback pauses,
 * the island hides or expands, or the screen turns off. Toggling [SETTING] switches between the
 * live visualizer and vivo's native wave without restarting SystemUI.
 */
object IslandVisualizer {
    const val SETTING = "zeroxware_island_visualizer"
    internal const val FEATURE = "IslandVisualizer"

    private const val BARS = 5
    private const val WAVE_VIEW = "com.vivo.island.widget.music.IslandMusicWaveView"
    private const val WAVE_ANIMATOR = "com.vivo.island.widget.music.WaveAnimator"
    private const val COLOR_TRANSITION_NS = 250_000_000L

    private val watching = AtomicBoolean(false)
    private val observing = AtomicBoolean(false)
    private val hookedTypes = Collections.newSetFromMap(WeakHashMap<Class<*>, Boolean>())
    private val views = WeakHashMap<View, ViewState>()
    @Volatile private var handles: Handles? = null

    private class Handles(
        val waveViewClass: Class<*>,
        val mColors: Field,
        val mPercentTransition: Field,
        val mPaint: Field,
        val mMusicLineWidth: Field,
        val mMusicLineWidthSpace: Field,
        val mMusicPaintWidth: Field,
        val mMusicTotalWidth: Field,
        val mWaveAnimator: Field,
        val mWaveEnable: Field,
        val mMusicStart: Field,
        val mWaveVisible: Field,
        val mScreenOff: Field,
        val startMusicRhythmAnim: Method,
        val animStop: Method?,
        val animColors: Field?,
        val animWaveView: Field?,
        val animTime: Field?,
        val animStart: Field?,
        val animEnd: Field?
    )

    private class ViewState(view: View) : Choreographer.FrameCallback {
        val ref = WeakReference(view)
        val eq = EqualizerBars(BARS)
        val bands = FloatArray(AudioSpectrum.BANDS)
        val colors = IntArray(BARS) { Color.WHITE }
        val lastColors = IntArray(BARS) { Color.WHITE }
        var hasColors = false
        var colorProgress = 1f
        var colorStartNs = 0L
        var wantPlay = false
        var visible = true
        var screenOff = false
        var frameScheduled = false
        var lastFrameNs = 0L

        override fun doFrame(frameTimeNanos: Long) {
            frameScheduled = false
            val view = ref.get() ?: run {
                updateCaptureState()
                return
            }
            if (!enabled()) {
                lastFrameNs = 0L
                updateCaptureState()
                return
            }
            if (!view.isAttachedToWindow || screenOff || !visible) {
                lastFrameNs = 0L
                eq.resetLevels()
                updateCaptureState()
                return
            }

            val dt = if (lastFrameNs == 0L) 1.0 / 60.0 else (frameTimeNanos - lastFrameNs) / 1e9
            lastFrameNs = frameTimeNanos

            if (colorProgress < 1f) {
                val elapsed = (frameTimeNanos - colorStartNs).coerceAtLeast(0L)
                colorProgress = (elapsed.toFloat() / COLOR_TRANSITION_NS).coerceIn(0f, 1f)
            }

            val playing = wantPlay
            val hasSpectrum = playing && AudioSpectrum.read(bands)
            val stillMoving = eq.tick(if (hasSpectrum) bands else null, playing, dt)
            view.invalidate()

            if (playing || stillMoving || colorProgress < 1f) {
                scheduleFrame()
            } else {
                lastFrameNs = 0L
            }
        }

        fun scheduleFrame() {
            if (frameScheduled) return
            frameScheduled = true
            Choreographer.getInstance().postFrameCallback(this)
        }

        fun cancelFrame() {
            if (!frameScheduled) return
            frameScheduled = false
            lastFrameNs = 0L
            Choreographer.getInstance().removeFrameCallback(this)
        }
    }

    fun install(loader: ClassLoader?) {
        if (!watching.compareAndSet(false, true)) return
        ClassWatcher.watch(WAVE_VIEW, loader) { type ->
            HookDiagnostics.guarded(FEATURE, "wave view") { hook(type) }
        }
    }

    private fun enabled(): Boolean = SettingCache.on(SETTING)

    private fun ensureObserver() {
        if (observing.get()) return
        if (SettingCache.onChange(SETTING) { onSettingChanged() }) {
            observing.set(true)
        }
    }

    private fun hook(waveType: Class<*>) {
        if (!synchronized(hookedTypes) { hookedTypes.add(waveType) }) return
        ensureObserver()

        val animType = runCatching { Class.forName(WAVE_ANIMATOR, false, waveType.classLoader) }.getOrNull()
        val h = Handles(
            waveViewClass = waveType,
            mColors = waveType.requireField("mColors"),
            mPercentTransition = waveType.requireField("mPercentTransition"),
            mPaint = waveType.requireField("mPaint"),
            mMusicLineWidth = waveType.requireField("mMusicLineWidth"),
            mMusicLineWidthSpace = waveType.requireField("mMusicLineWidthSpace"),
            mMusicPaintWidth = waveType.requireField("mMusicPaintWidth"),
            mMusicTotalWidth = waveType.requireField("mMusicTotalWidth"),
            mWaveAnimator = waveType.requireField("mWaveAnimator"),
            mWaveEnable = waveType.requireField("mWaveEnable"),
            mMusicStart = waveType.requireField("mMusicStart"),
            mWaveVisible = waveType.requireField("mWaveVisible"),
            mScreenOff = waveType.requireField("mScreenOff"),
            startMusicRhythmAnim = waveType.diagnosticMethod("startMusicRhythmAnim", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true },
            animStop = animType?.let { runCatching { it.getDeclaredMethod("stop", Boolean::class.javaPrimitiveType).apply { isAccessible = true } }.getOrNull() },
            animColors = animType?.findField("mColors"),
            animWaveView = animType?.findField("mWaveView"),
            animTime = animType?.findField("mTimeAnimator"),
            animStart = animType?.findField("mStartAnimator"),
            animEnd = animType?.findField("mStopAnimator")
        )
        handles = h

        HookBridge.hookMethod(
            waveType.diagnosticMethod("prepareColors", IntArray::class.java),
            object : DiagnosticHook(owner = FEATURE) {
                override fun afterSafe(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    val colors = param.args[0] as? IntArray ?: return
                    applyColors(view, stateFor(view, h), colors, animate = true)
                }
            }
        )

        HookBridge.hookMethod(
            waveType.diagnosticMethod("setColors", IntArray::class.java),
            object : DiagnosticHook(owner = FEATURE) {
                override fun afterSafe(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    val colors = param.args[0] as? IntArray ?: return
                    applyColors(view, stateFor(view, h), colors, animate = true)
                }
            }
        )

        HookBridge.hookMethod(h.startMusicRhythmAnim, object : DiagnosticHook(owner = FEATURE) {
            override fun beforeSafe(param: MethodHookParam) {
                val view = param.thisObject as? View ?: return
                ensureObserver()
                val start = param.args[0] as? Boolean ?: false
                val state = stateFor(view, h)
                state.wantPlay = start
                state.visible = runCatching { h.mWaveVisible.getBoolean(view) }.getOrDefault(state.visible)
                state.screenOff = runCatching { h.mScreenOff.getBoolean(view) }.getOrDefault(state.screenOff)
                if (!enabled()) return

                h.mMusicStart.setBoolean(view, start)
                stopVivoAnimator(view, h)
                syncView(view, state)
                param.result = null
            }
        })

        HookBridge.hookMethod(
            waveType.diagnosticMethod("onScreenStatusChanged", Boolean::class.javaPrimitiveType),
            object : DiagnosticHook(owner = FEATURE) {
                override fun afterSafe(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    val screenOff = param.args[0] as? Boolean ?: false
                    val state = stateFor(view, h)
                    state.screenOff = screenOff
                    if (!enabled()) return
                    if (screenOff) stopVivoAnimator(view, h)
                    syncView(view, state)
                }
            }
        )

        HookBridge.hookMethod(
            waveType.diagnosticMethod("onVisibilityChanged", View::class.java, Int::class.javaPrimitiveType),
            object : DiagnosticHook(owner = FEATURE) {
                override fun afterSafe(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    val state = stateFor(view, h)
                    state.visible = runCatching { h.mWaveVisible.getBoolean(view) }.getOrDefault(param.args[1] == View.VISIBLE)
                    if (!enabled()) return
                    syncView(view, state)
                }
            }
        )

        HookBridge.hookMethod(
            waveType.diagnosticMethod("onAttachedToWindow"),
            object : DiagnosticHook(owner = FEATURE) {
                override fun afterSafe(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    ensureObserver()
                    val state = stateFor(view, h)
                    syncFieldsFromView(view, state, h)
                    if (!enabled()) return
                    stopVivoAnimator(view, h)
                    syncView(view, state)
                }
            }
        )

        HookBridge.hookMethod(
            waveType.diagnosticMethod("onDetachedFromWindow"),
            object : DiagnosticHook(owner = FEATURE) {
                override fun afterSafe(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    val state = views[view] ?: return
                    state.wantPlay = false
                    state.cancelFrame()
                    state.eq.resetLevels()
                    updateCaptureState()
                }
            }
        )

        HookBridge.hookMethod(
            waveType.diagnosticMethod("onDraw", Canvas::class.java),
            object : DiagnosticHook(owner = FEATURE) {
                override fun beforeSafe(param: MethodHookParam) {
                    if (!enabled()) return
                    val view = param.thisObject as? View ?: return
                    val canvas = param.args[0] as? Canvas ?: return
                    val state = stateFor(view, h)
                    if (drawBars(view, state, canvas, h)) {
                        param.result = null
                    }
                }
            }
        )

        if (animType != null && synchronized(hookedTypes) { hookedTypes.add(animType) }) {
            hookWaveAnimator(animType, h)
        }
        HookDiagnostics.event(FEATURE, "REGISTERED", "live visualizer on ${waveType.name}")
    }

    private fun hookWaveAnimator(animType: Class<*>, h: Handles) {
        val start = runCatching { animType.getDeclaredMethod("start") }.getOrNull()
        if (start != null) {
            HookBridge.hookMethod(start, object : DiagnosticHook(owner = FEATURE) {
                override fun beforeSafe(param: MethodHookParam) {
                    if (enabled() && belongsToWaveView(param.thisObject, h)) {
                        param.result = null
                    }
                }
            })
        }
        val pause = runCatching {
            animType.getDeclaredMethod("pause", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        }.getOrNull()
        if (pause != null) {
            HookBridge.hookMethod(pause, object : DiagnosticHook(owner = FEATURE) {
                override fun beforeSafe(param: MethodHookParam) {
                    val pausing = param.args[0] as? Boolean ?: return
                    if (!pausing && enabled() && belongsToWaveView(param.thisObject, h)) {
                        param.result = null
                    }
                }
            })
        }
    }

    private fun belongsToWaveView(animator: Any?, h: Handles): Boolean {
        if (animator == null) return false
        val field = h.animWaveView ?: return true
        val target = runCatching { field.get(animator) }.getOrNull() ?: return true
        return h.waveViewClass.isInstance(target)
    }

    private fun stateFor(view: View, h: Handles): ViewState {
        views[view]?.let { return it }
        val created = ViewState(view)
        views[view] = created
        syncFieldsFromView(view, created, h)
        return created
    }

    private fun syncFieldsFromView(view: View, state: ViewState, h: Handles) {
        state.visible = runCatching { h.mWaveVisible.getBoolean(view) }.getOrDefault(view.visibility == View.VISIBLE)
        state.screenOff = runCatching { h.mScreenOff.getBoolean(view) }.getOrDefault(false)
        val waveEnable = runCatching { h.mWaveEnable.getBoolean(view) }.getOrDefault(false)
        val musicStart = runCatching { h.mMusicStart.getBoolean(view) }.getOrDefault(false)
        state.wantPlay = state.visible && (waveEnable || musicStart)
        if (!state.hasColors) {
            val existing = readColorsFromView(view, h)
            if (existing != null) applyColors(view, state, existing, animate = false)
        }
    }

    private fun readColorsFromView(view: View, h: Handles): IntArray? {
        val animator = runCatching { h.mWaveAnimator.get(view) }.getOrNull()
        val pending = if (animator != null && h.animColors != null) {
            runCatching { h.animColors.get(animator) as? IntArray }.getOrNull()
        } else null
        if (pending != null && pending.size >= BARS) return pending
        val current = runCatching { h.mColors.get(view) as? IntArray }.getOrNull()
        if (current != null && current.size >= BARS) return current
        return null
    }

    private fun applyColors(view: View, state: ViewState, incoming: IntArray, animate: Boolean) {
        if (incoming.size < BARS) return
        if (!state.hasColors || !animate) {
            for (i in 0 until BARS) {
                state.lastColors[i] = incoming[i]
                state.colors[i] = incoming[i]
            }
            state.colorProgress = 1f
            state.hasColors = true
            if (enabled()) view.invalidate()
            return
        }
        var same = true
        for (i in 0 until BARS) {
            if (state.colors[i] != incoming[i]) {
                same = false
                break
            }
        }
        if (same) return
        for (i in 0 until BARS) {
            state.lastColors[i] = if (state.colorProgress >= 1f) {
                state.colors[i]
            } else {
                lerpArgb(state.lastColors[i], state.colors[i], state.colorProgress)
            }
            state.colors[i] = incoming[i]
        }
        state.colorStartNs = System.nanoTime()
        state.colorProgress = 0f
        if (enabled() && view.isAttachedToWindow && state.visible && !state.screenOff) {
            state.scheduleFrame()
            view.invalidate()
        }
    }

    private fun syncView(view: View, state: ViewState) {
        val canDraw = view.isAttachedToWindow && state.visible && !state.screenOff
        val active = enabled() && canDraw && state.wantPlay
        if (active) {
            state.scheduleFrame()
        } else if (!canDraw) {
            state.cancelFrame()
            state.eq.resetLevels()
        } else if (!state.eq.isAtRest() || state.colorProgress < 1f) {
            state.scheduleFrame()
        } else {
            state.cancelFrame()
            view.invalidate()
        }
        updateCaptureState()
    }

    private fun updateCaptureState() {
        var any = false
        if (enabled()) {
            for ((view, state) in views) {
                if (view.isAttachedToWindow && state.visible && !state.screenOff && state.wantPlay) {
                    any = true
                    break
                }
            }
        }
        AudioSpectrum.setActive(any)
    }

    private fun onSettingChanged() {
        val h = handles ?: return
        val on = enabled()
        HookDiagnostics.applied(FEATURE, "live toggle=${if (on) "on" else "off"}")
        for ((view, state) in views.toMap()) {
            if (on) {
                syncFieldsFromView(view, state, h)
                readColorsFromView(view, h)?.let { applyColors(view, state, it, animate = false) }
                stopVivoAnimator(view, h)
                syncView(view, state)
                view.invalidate()
            } else {
                state.cancelFrame()
                state.eq.resetLevels()
                runCatching { h.mPercentTransition.setFloat(view, 1f) }
                if (view.isAttachedToWindow && !state.screenOff) {
                    val visible = runCatching { h.mWaveVisible.getBoolean(view) }.getOrDefault(false)
                    val waveEnable = runCatching { h.mWaveEnable.getBoolean(view) }.getOrDefault(false)
                    if (visible && waveEnable) {
                        runCatching { h.startMusicRhythmAnim.invoke(view, true) }
                    }
                }
                view.invalidate()
            }
        }
        updateCaptureState()
    }

    private fun stopVivoAnimator(view: View, h: Handles) {
        val animator = runCatching { h.mWaveAnimator.get(view) }.getOrNull() ?: return
        runCatching { (h.animStart?.get(animator) as? ValueAnimator)?.cancel() }
        runCatching { (h.animEnd?.get(animator) as? ValueAnimator)?.cancel() }
        runCatching { (h.animTime?.get(animator) as? ValueAnimator)?.cancel() }
        runCatching { h.animStop?.invoke(animator, false) }
    }

    private fun drawBars(view: View, state: ViewState, canvas: Canvas, h: Handles): Boolean {
        val paint = h.mPaint.get(view) as? Paint ?: return false
        val paintWidth = h.mMusicPaintWidth.getInt(view)
        val lineWidth = h.mMusicLineWidth.getInt(view)
        val step = h.mMusicLineWidthSpace.getInt(view)
        val totalWidth = h.mMusicTotalWidth.getInt(view)
        val height = view.height
        if (paintWidth <= 0 || step <= 0 || height <= 0) return false

        if (!state.hasColors) {
            readColorsFromView(view, h)?.let { applyColors(view, state, it, animate = false) }
        }

        val centerY = height * 0.5f
        val startX = lineWidth * 0.5f
        val maxHalf = minOf((height - paintWidth) * 0.45f, totalWidth * 0.40f).coerceAtLeast(1f)
        val progress = state.colorProgress

        for (i in 0 until BARS) {
            val baseColor = if (progress >= 1f) {
                state.colors[i]
            } else {
                lerpArgb(state.lastColors[i], state.colors[i], progress)
            }
            val level = state.eq.level(i)
            val alpha = (Color.alpha(baseColor) * (0.55f + 0.45f * level)).toInt().coerceIn(0, 255)
            paint.color = (baseColor and 0x00FFFFFF) or (alpha shl 24)
            // Keep a minimal non-zero length so StrokeCap.ROUND always renders a crisp dot at rest.
            val half = maxOf(0.01f, level * maxHalf)
            val x = startX + i * step
            canvas.drawLine(x, centerY + half, x, centerY - half, paint)
        }
        return true
    }

    private fun lerpArgb(from: Int, to: Int, t: Float): Int {
        val a = ((from ushr 24) + (((to ushr 24) - (from ushr 24)) * t).toInt()).coerceIn(0, 255)
        val r = (((from ushr 16) and 0xFF) + ((((to ushr 16) and 0xFF) - ((from ushr 16) and 0xFF)) * t).toInt()).coerceIn(0, 255)
        val g = (((from ushr 8) and 0xFF) + ((((to ushr 8) and 0xFF) - ((from ushr 8) and 0xFF)) * t).toInt()).coerceIn(0, 255)
        val b = ((from and 0xFF) + (((to and 0xFF) - (from and 0xFF)) * t).toInt()).coerceIn(0, 255)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }
}
