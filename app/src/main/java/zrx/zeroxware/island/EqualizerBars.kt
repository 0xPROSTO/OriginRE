package zrx.zeroxware.island

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max

/**
 * Adaptive five-bar equalizer driven by the live spectrum: bass in the center bar, higher
 * frequencies alternating outwards (`2, 3, 1, 4, 0` for five bars).
 *
 * Each bar tracks its own slowly moving dB baseline so both quiet and mastered tracks at any
 * system volume swing naturally, while bands sitting more than [SPREAD_DB] below the loudest
 * baseline stay proportionally low. Zero allocations per [tick].
 */
internal class EqualizerBars(val bars: Int = 5) {
    private val levels = DoubleArray(bars)
    private val targets = DoubleArray(bars)
    private val db = DoubleArray(bars)
    private val base = DoubleArray(bars) { FLOOR_DB }
    /** Band slice index displayed by each visual bar (left -> right). */
    private val rank = IntArray(bars)

    init {
        val center = (bars - 1) / 2
        for (k in 0 until bars) {
            val slot = if (k % 2 == 1) center + (k + 1) / 2 else center - k / 2
            rank[slot] = k
        }
    }

    /** Current normalized height (`0f..1f`) of visual bar [index]. */
    fun level(index: Int): Float = levels[index].toFloat()

    /** True once every bar has settled back to rest. */
    fun isAtRest(): Boolean {
        for (i in 0 until bars) {
            if (levels[i] > REST_EPS) return false
        }
        return true
    }

    /** Snaps visual levels back to rest while keeping the learned dB baselines intact. */
    fun resetLevels() {
        levels.fill(0.0)
        targets.fill(0.0)
    }

    /**
     * Advances one frame by [dtSec] seconds. Returns true while bars are still animating
     * (either actively driven or decaying to rest).
     */
    fun tick(spectrum: FloatArray?, playing: Boolean, dtSec: Double): Boolean {
        val dt = dtSec.coerceIn(0.001, 0.1)
        if (!playing || spectrum == null) {
            targets.fill(0.0)
        } else {
            measure(spectrum, dt)
        }
        val rise = 1.0 - exp(-dt / ATTACK_SEC)
        val fall = 1.0 - exp(-dt / RELEASE_SEC)
        var active = false
        for (i in 0 until bars) {
            val k = if (targets[i] > levels[i]) rise else fall
            var next = levels[i] + (targets[i] - levels[i]) * k
            if (!playing && next <= REST_EPS) next = 0.0
            if (next > REST_EPS || abs(next - levels[i]) > 0.001) active = true
            levels[i] = next
        }
        return playing || active
    }

    private fun measure(spectrum: FloatArray, dt: Double) {
        val n = spectrum.size
        val headroom = RANGE_DB * (1.0 - CENTER)
        var top = FLOOR_DB
        for (i in 0 until bars) {
            val slice = rank[i]
            val from = slice * n / bars
            val to = max((slice + 1) * n / bars, from + 1)
            var power = 0.0
            for (j in from until to) power += spectrum[j].toDouble()
            val curDb = 10.0 * log10(power / (to - from) + 1e-14)
            db[i] = curDb
            // Silence leaves the baseline alone, so gaps between tracks do not drag gain to the floor.
            if (curDb > FLOOR_DB) {
                val tau = if (curDb > base[i]) RISE_SEC else SINK_SEC
                val moved = base[i] + (curDb - base[i]) * (1.0 - exp(-dt / tau))
                base[i] = max(moved, curDb - headroom)
            }
            if (base[i] > top) top = base[i]
        }
        val floor = top - SPREAD_DB
        for (i in 0 until bars) {
            val ref = max(base[i], floor)
            targets[i] = (CENTER + (db[i] - ref) / RANGE_DB).coerceIn(0.0, 1.0)
        }
    }

    companion object {
        private const val ATTACK_SEC = 0.03
        private const val RELEASE_SEC = 0.17
        private const val RANGE_DB = 10.0
        private const val CENTER = 0.5
        private const val RISE_SEC = 0.8
        private const val SINK_SEC = 2.5
        private const val SPREAD_DB = 12.0
        private const val FLOOR_DB = -125.0
        private const val REST_EPS = 0.002
    }
}
