package zrx.zeroxware.island

import android.media.audiofx.Visualizer
import android.os.SystemClock
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import zrx.zeroxware.core.HookDiagnostics

/**
 * Live audio spectrum from Android's system output mix (`Visualizer(0)`).
 *
 * Runs on a single daemon thread only while a collapsed island view is visibly animating music;
 * after [LINGER_MS] of inactivity the [Visualizer] effect is disabled and released so AudioFlinger
 * can restore offload playback and deep sleep.
 *
 * On OriginOS, requesting `SCALING_MODE_AS_PLAYED` followed by vivo's vendor measurement command
 * `123` and `MEASUREMENT_MODE_NONE` switches the HAL visualizer into linear 16-bit signed PCM
 * (512 contiguous mono samples per 1024-byte capture, ~96 dB dynamic range down to very low volume).
 * The byte format is verified from live buffers so standard 8-bit unsigned PCM stays supported as
 * an automatic fallback on firmwares without vivo's 16-bit mode.
 */
internal object AudioSpectrum {
    const val BANDS = 40

    private const val MIN_HZ = 45.0
    private const val MAX_HZ = 14000.0
    /** +2 dB/octave tilt relative to 1 kHz: music carries less energy in treble than bass. */
    private const val TILT_DB = 2.0
    private const val POLL_MS = 16L
    /** AudioFlinger holds the last capture buffer for ~1 s on pause; zero after 80 ms of identical bytes. */
    private const val SILENCE_MS = 80L
    private const val LINGER_MS = 3000L
    private const val RETRY_MS = 2000L
    private const val VIVO_PCM16_MODE = 123
    private const val FORMAT_CONFIRM_FRAMES = 3
    private val LN2 = ln(2.0)

    private val active = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val wakeLock = ReentrantLock()
    private val wakeSignal = wakeLock.newCondition()
    private val bandsLock = Any()
    private val sharedBands = FloatArray(BANDS)

    /** Capture runs only while someone is watching, releasing the effect shortly after. */
    fun setActive(on: Boolean) {
        val prev = active.getAndSet(on)
        if (on && started.compareAndSet(false, true)) {
            Thread(::runLoop, "ZeroXWare-Spectrum").apply {
                isDaemon = true
                start()
            }
        }
        if (on != prev) {
            wakeLock.withLock { wakeSignal.signalAll() }
        }
    }

    /** Copies the current band powers (bass -> treble) into [out]. False when capture is unavailable. */
    fun read(out: FloatArray): Boolean {
        if (failed.get()) return false
        synchronized(bandsLock) { System.arraycopy(sharedBands, 0, out, 0, BANDS) }
        return true
    }

    private class Session(
        val visualizer: Visualizer,
        val captureSize: Int,
        val rateHz: Int
    ) {
        val raw = ByteArray(captureSize)
        val prevRaw = ByteArray(captureSize)
        val samples = FloatArray(captureSize)
        val analyzer16 = SpectrumAnalyzer(captureSize / 2, rateHz)
        val analyzer8 = SpectrumAnalyzer(captureSize, rateHz)
        var hasPrev = false
        var lastChangeMs = 0L
        /** Null until confirmed from live audio; assumes vivo 16-bit mode until proven 8-bit. */
        var confirmedPcm16: Boolean? = null
        var pcm16Votes = 0
        var pcm8Votes = 0
        var loggedLive = false
    }

    private fun runLoop() {
        var session: Session? = null
        var lastActiveMs = SystemClock.elapsedRealtime()
        val scratch = FloatArray(BANDS)

        while (true) {
            val now = SystemClock.elapsedRealtime()
            if (active.get()) {
                lastActiveMs = now
            } else {
                clearBands()
                val remaining = LINGER_MS - (now - lastActiveMs)
                if (remaining <= 0L) {
                    close(session)
                    session = null
                    wakeLock.withLock {
                        while (!active.get()) runCatching { wakeSignal.await() }
                    }
                    lastActiveMs = SystemClock.elapsedRealtime()
                } else {
                    wakeLock.withLock {
                        if (!active.get()) runCatching { wakeSignal.await(remaining, TimeUnit.MILLISECONDS) }
                    }
                }
                continue
            }

            if (session == null) {
                session = open()
                val isFailed = session == null
                failed.set(isFailed)
                if (isFailed) {
                    wakeLock.withLock {
                        if (active.get()) runCatching { wakeSignal.await(RETRY_MS, TimeUnit.MILLISECONDS) }
                    }
                    continue
                }
            }

            val s = session
            val status = runCatching { s.visualizer.getWaveForm(s.raw) }.getOrDefault(Visualizer.ERROR)
            if (status != Visualizer.SUCCESS) {
                HookDiagnostics.event(IslandVisualizer.FEATURE, "NOT_APPLIED", "getWaveForm failed status=$status")
                close(s)
                session = null
                wakeLock.withLock {
                    if (active.get()) runCatching { wakeSignal.await(200L, TimeUnit.MILLISECONDS) }
                }
                continue
            }

            val sampleNow = SystemClock.elapsedRealtime()
            val constant = isConstant(s.raw)
            val changed = !s.hasPrev || !s.raw.contentEquals(s.prevRaw)
            if (changed) {
                System.arraycopy(s.raw, 0, s.prevRaw, 0, s.raw.size)
                s.hasPrev = true
                if (!constant) s.lastChangeMs = sampleNow
            }

            if (constant || sampleNow - s.lastChangeMs > SILENCE_MS) {
                clearBands()
            } else if (changed) {
                val pcm16 = detectFormat(s)
                if (pcm16) {
                    val count = s.captureSize / 2
                    for (i in 0 until count) {
                        val lo = s.raw[i * 2].toInt() and 0xFF
                        val hi = s.raw[i * 2 + 1].toInt()
                        val pcm = (hi shl 8) or lo
                        s.samples[i] = pcm / 32768f
                    }
                    s.analyzer16.analyze(s.samples, scratch)
                } else {
                    val count = s.captureSize
                    for (i in 0 until count) {
                        s.samples[i] = ((s.raw[i].toInt() and 0xFF) - 128) / 128f
                    }
                    s.analyzer8.analyze(s.samples, scratch)
                }
                publishBands(scratch)
                if (!s.loggedLive && s.confirmedPcm16 != null) {
                    s.loggedLive = true
                    var peakBand = 0.0
                    for (v in scratch) if (v > peakBand) peakBand = v.toDouble()
                    val peakDb = 10.0 * log10(peakBand + 1e-14)
                    HookDiagnostics.applied(
                        IslandVisualizer.FEATURE,
                        String.format(
                            Locale.US,
                            "live spectrum format=%s rate=%dHz peak=%.1fdB",
                            if (pcm16) "pcm16" else "pcm8",
                            s.rateHz,
                            peakDb
                        )
                    )
                }
            }

            wakeLock.withLock {
                if (active.get()) runCatching { wakeSignal.await(POLL_MS, TimeUnit.MILLISECONDS) }
            }
        }
    }

    private fun open(): Session? = runCatching {
        val vis = Visualizer(0)
        try {
            vis.enabled = false
            val range = Visualizer.getCaptureSizeRange()
            val size = range[1].coerceAtLeast(range[0])
            vis.captureSize = size
            val rateHz = (vis.samplingRate / 1000).takeIf { it in 8000..192000 } ?: 48000
            vis.scalingMode = Visualizer.SCALING_MODE_AS_PLAYED
            runCatching { vis.setMeasurementMode(VIVO_PCM16_MODE) }
            runCatching { vis.setMeasurementMode(Visualizer.MEASUREMENT_MODE_NONE) }
            val enableStatus = vis.setEnabled(true)
            if (enableStatus != Visualizer.SUCCESS) {
                throw IllegalStateException("Visualizer.setEnabled(true) returned $enableStatus")
            }
            HookDiagnostics.event(IslandVisualizer.FEATURE, "APPLIED", "visualizer opened size=$size rate=${rateHz}Hz")
            Session(vis, size, rateHz)
        } catch (t: Throwable) {
            runCatching { vis.enabled = false }
            runCatching { vis.release() }
            throw t
        }
    }.onFailure {
        HookDiagnostics.event(IslandVisualizer.FEATURE, "NOT_APPLIED", "visualizer open failed: ${it.message}", it)
    }.getOrNull()

    private fun close(session: Session?) {
        clearBands()
        if (session == null) return
        runCatching { session.visualizer.enabled = false }
        runCatching { session.visualizer.release() }
        HookDiagnostics.event(IslandVisualizer.FEATURE, "APPLIED", "visualizer released")
    }

    private fun publishBands(src: FloatArray) {
        synchronized(bandsLock) { System.arraycopy(src, 0, sharedBands, 0, BANDS) }
    }

    private fun clearBands() {
        synchronized(bandsLock) { sharedBands.fill(0f) }
    }

    /** True when every byte is identical (0x00 in 16-bit silence, or 0x80 after AudioFlinger's silence timeout). */
    private fun isConstant(buf: ByteArray): Boolean {
        if (buf.isEmpty()) return true
        val first = buf[0]
        for (i in 1 until buf.size) {
            if (buf[i] != first) return false
        }
        return true
    }

    /**
     * Distinguishes vivo's little-endian 16-bit signed PCM from standard 8-bit unsigned PCM.
     * In 16-bit LE PCM, even bytes (LSB) jump rapidly across 0..255 while odd bytes (signed MSB) move smoothly;
     * in 8-bit unsigned PCM, even and odd bytes are adjacent samples centered at 0x80, so signed odd bytes
     * wrap violently between +127 and -128 while unsigned even/odd step sizes match.
     */
    private fun detectFormat(session: Session): Boolean {
        session.confirmedPcm16?.let { return it }
        val buf = session.raw
        val pairs = buf.size / 2
        var diffEven = 0L
        var diffOddSigned = 0L
        var diffOddUnsigned = 0L
        for (i in 0 until pairs - 1) {
            val e0 = buf[i * 2].toInt() and 0xFF
            val o0s = buf[i * 2 + 1].toInt()
            val o0u = o0s and 0xFF
            val e1 = buf[(i + 1) * 2].toInt() and 0xFF
            val o1s = buf[(i + 1) * 2 + 1].toInt()
            val o1u = o1s and 0xFF
            diffEven += abs(e1 - e0)
            diffOddSigned += abs(o1s - o0s)
            diffOddUnsigned += abs(o1u - o0u)
        }
        if (diffEven > 256L && diffEven > diffOddSigned * 2L) {
            session.pcm16Votes++
            session.pcm8Votes = 0
            if (session.pcm16Votes >= FORMAT_CONFIRM_FRAMES) session.confirmedPcm16 = true
            return true
        }
        if (diffOddUnsigned > 256L && diffEven <= diffOddSigned * 2L && diffOddUnsigned * 2L >= diffEven) {
            session.pcm8Votes++
            session.pcm16Votes = 0
            if (session.pcm8Votes >= FORMAT_CONFIRM_FRAMES) session.confirmedPcm16 = false
            return false
        }
        return true
    }

    /**
     * Turns one contiguous mono capture window into [BANDS] log-spaced powers with a Hann window
     * and zero-padded radix-2 FFT. Zero heap allocations per [analyze] call.
     */
    internal class SpectrumAnalyzer(private val sampleCount: Int, rateHz: Int) {
        private val fftSize = maxOf(1024, sampleCount)
        private val window = DoubleArray(sampleCount) { i ->
            0.5 - 0.5 * cos(2.0 * PI * i / (sampleCount - 1))
        }
        private val re = DoubleArray(fftSize)
        private val im = DoubleArray(fftSize)
        private val power = DoubleArray(fftSize / 2)
        private val edges = DoubleArray(BANDS + 1)
        private val tilt = DoubleArray(BANDS)
        // Hann coherent gain (16 / N^2) scaled by sampleCount / fftSize so zero-padding keeps band power scale invariant.
        private val norm = (16.0 / (sampleCount.toDouble() * sampleCount.toDouble())) *
            (sampleCount.toDouble() / fftSize.toDouble())

        init {
            val rate = rateHz.toDouble()
            val top = min(MAX_HZ, rate * 0.45)
            for (b in 0..BANDS) {
                edges[b] = MIN_HZ * (top / MIN_HZ).pow(b.toDouble() / BANDS) * fftSize / rate
            }
            for (b in 0 until BANDS) {
                val center = sqrt(edges[b] * edges[b + 1]) * rate / fftSize
                tilt[b] = 10.0.pow(TILT_DB * (ln(center / 1000.0) / LN2) / 10.0)
            }
        }

        fun analyze(samples: FloatArray, outBands: FloatArray) {
            var mean = 0.0
            for (i in 0 until sampleCount) mean += samples[i]
            mean /= sampleCount
            for (i in 0 until sampleCount) {
                re[i] = (samples[i] - mean) * window[i]
                im[i] = 0.0
            }
            for (i in sampleCount until fftSize) {
                re[i] = 0.0
                im[i] = 0.0
            }
            fft(re, im)
            for (k in power.indices) {
                val rk = re[k]
                val ik = im[k]
                power[k] = (rk * rk + ik * ik) * norm
            }
            val lastBin = power.size - 1
            for (b in 0 until BANDS) {
                // Bin k covers [k - 0.5, k + 0.5): weight each by its overlap with the band, skipping DC bin 0.
                val lo = edges[b]
                val hi = edges[b + 1]
                val first = maxOf(1, (lo + 0.5).toInt())
                val last = minOf((hi + 0.5).toInt(), lastBin)
                var sum = 0.0
                for (k in first..last) {
                    val overlap = min(hi, k + 0.5) - max(lo, k - 0.5)
                    if (overlap > 0.0) sum += overlap * power[k]
                }
                outBands[b] = (sum * tilt[b]).toFloat()
            }
        }
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val angle = -2.0 * PI / len
            val stepR = cos(angle)
            val stepI = sin(angle)
            var i = 0
            while (i < n) {
                var wr = 1.0
                var wi = 0.0
                for (k in 0 until half) {
                    val a = i + k
                    val b = a + half
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                    val next = wr * stepR - wi * stepI
                    wi = wr * stepI + wi * stepR
                    wr = next
                }
                i += len
            }
            len = len shl 1
        }
    }
}
