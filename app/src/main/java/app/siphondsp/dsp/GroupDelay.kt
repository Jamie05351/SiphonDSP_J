package app.siphondsp.dsp

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.round

/**
 * Group delay for the Convolver page's graph, from a sampled phase response. Display maths only:
 * nothing here touches the audio.
 *
 * Group delay is −dφ/dω. It's taken from the phase difference between neighbouring points,
 * wrapped to ±π, so the phase needn't be unwrapped first. A large delay (a measurement's time of
 * flight) would still alias on sparse points, so a bulk delay is estimated over 1–5 kHz, where the
 * points are close together, and taken out before the differences are wrapped.
 */
object GroupDelay {

    /** Group delay in ms between neighbouring points, at their geometric-mean frequency, with a weight. */
    class Raw(val frequencies: DoubleArray, val ms: DoubleArray, val weights: DoubleArray)

    /**
     * From [phaseRad] (wrapped or not) at ascending [frequencies]. [db] weights each point by its
     * power, so a null (where the phase is meaningless) barely counts when smoothing.
     */
    fun fromPhase(frequencies: DoubleArray, phaseRad: DoubleArray, db: DoubleArray? = null): Raw {
        require(frequencies.size == phaseRad.size && (db == null || db.size == phaseRad.size))
        val n = (frequencies.size - 1).coerceAtLeast(0)
        val mids = DoubleArray(n) { kotlin.math.sqrt(frequencies[it] * frequencies[it + 1]) }
        val weights = DoubleArray(n) {
            if (db == null) 1.0 else minOf(10.0.pow(db[it] / 10), 10.0.pow(db[it + 1] / 10))
        }
        fun differences(bulkSeconds: Double) = DoubleArray(n) {
            val f0 = frequencies[it]
            val f1 = frequencies[it + 1]
            // The bulk delay's own phase is −2π f τ: adding it back leaves only what's left over.
            val d = wrap((phaseRad[it + 1] + 2 * PI * f1 * bulkSeconds) - (phaseRad[it] + 2 * PI * f0 * bulkSeconds))
            (bulkSeconds - d / (2 * PI * (f1 - f0))) * 1000.0
        }
        var bulk = 0.0
        repeat(2) { bulk = (medianIn(mids, differences(bulk), BulkLowHz, BulkHighHz) ?: (bulk * 1000.0)) / 1000.0 }
        return Raw(mids, differences(bulk), weights)
    }

    /**
     * [raw] smoothed to 1/[fraction] octave and placed on [grid]: the power-weighted mean of the
     * points within half that band either side of each grid frequency. NaN where the band has no
     * points, or only ones more than [floorDb] below the loudest (a stopband: no delay to speak of).
     */
    fun smooth(raw: Raw, grid: DoubleArray, fraction: Double = 6.0, floorDb: Double = -40.0): DoubleArray {
        val half = 2.0.pow(1.0 / (2 * fraction))
        val floor = (raw.weights.maxOrNull() ?: 0.0) * 10.0.pow(floorDb / 10)
        val out = DoubleArray(grid.size) { Double.NaN }
        var start = 0
        for (g in grid.indices) {
            val lo = grid[g] / half
            val hi = grid[g] * half
            while (start < raw.frequencies.size && raw.frequencies[start] < lo) start++
            var sum = 0.0
            var weight = 0.0
            var loudest = 0.0
            var i = start
            while (i < raw.frequencies.size && raw.frequencies[i] <= hi) {
                val w = raw.weights[i]
                if (raw.ms[i].isFinite() && w > 0) {
                    sum += raw.ms[i] * w
                    weight += w
                    loudest = maxOf(loudest, w)
                }
                i++
            }
            if (weight > 0 && loudest >= floor) out[g] = sum / weight
        }
        return out
    }

    /** [ms] moved so its median over 1–5 kHz sits at 0 ms (unchanged if there's nothing there). */
    fun normalise(grid: DoubleArray, ms: DoubleArray): DoubleArray {
        val offset = medianIn(grid, ms, NormaliseLowHz, NormaliseHighHz) ?: return ms
        return DoubleArray(ms.size) { ms[it] - offset }
    }

    private fun medianIn(frequencies: DoubleArray, values: DoubleArray, lowHz: Double, highHz: Double): Double? {
        val inside = frequencies.indices.filter { frequencies[it] in lowHz..highHz && values[it].isFinite() }
            .map { values[it] }.sorted()
        if (inside.isEmpty()) return null
        val m = inside.size / 2
        return if (inside.size % 2 == 1) inside[m] else (inside[m - 1] + inside[m]) / 2
    }

    private fun wrap(x: Double) = x - 2 * PI * round(x / (2 * PI))

    private const val BulkLowHz = 1_000.0
    private const val BulkHighHz = 5_000.0
    const val NormaliseLowHz = 1_000.0
    const val NormaliseHighHz = 5_000.0
}
