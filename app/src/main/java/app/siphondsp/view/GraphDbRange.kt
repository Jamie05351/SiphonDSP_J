package app.siphondsp.view

/**
 * The dB axis of every frequency-response magnitude graph (the PEQ / Pre EQ graph with its band
 * views, and the crossover graph's MAG modes): a fixed window the user picks, never fitted to
 * the curves. Gridlines every [GRID_STEP_DB]; a curve outside the window is clipped at its edge.
 * Display only.
 */
enum class GraphDbRange(val topDb: Double, val bottomDb: Double) {
    PLUS_18_MINUS_18(18.0, -18.0),
    PLUS_12_MINUS_24(12.0, -24.0),
    PLUS_24_MINUS_24(24.0, -24.0),
    ;

    /** "+12 / −24 dB". */
    val label: String
        get() = "+${topDb.toInt()} / −${(-bottomDb).toInt()} dB"

    /** The gridline levels, top to bottom, every [GRID_STEP_DB] dB (both ends included). */
    val gridLines: DoubleArray
        get() {
            val count = ((topDb - bottomDb) / GRID_STEP_DB).toInt() + 1
            return DoubleArray(count) { topDb - it * GRID_STEP_DB }
        }

    /**
     * The top of this range's window slid to centre a curve spanning [lowDb]..[highDb]: the same
     * height and 6 dB gridlines, moved in whole [GRID_STEP_DB] steps, so the axis labels stay round
     * numbers. With +12 / -24 and a house curve from 0 to -22 dB, the window becomes +6 / -30.
     *
     * [previousTop] is the window on screen: it stays until the curve's centre is more than
     * [HOLD_DB] past the halfway point to the next step, so editing near a boundary (the house
     * curve follows the displayed curve's level) doesn't flick the axis back and forth.
     */
    fun centredTop(lowDb: Double, highDb: Double, previousTop: Double?): Double {
        val ideal = (lowDb + highDb) / 2 + (topDb - bottomDb) / 2
        if (previousTop != null && kotlin.math.abs(ideal - previousTop) <= GRID_STEP_DB / 2 + HOLD_DB) return previousTop
        // + 0.0 turns a -0.0 into 0.0, so the axis never labels "-0".
        return kotlin.math.round(ideal / GRID_STEP_DB) * GRID_STEP_DB + 0.0
    }

    companion object {
        const val GRID_STEP_DB = 6.0
        const val HOLD_DB = 1.5
        val DEFAULT = PLUS_12_MINUS_24

        /** The stored [name], or [DEFAULT] for none or an unknown one. */
        fun fromName(name: String?): GraphDbRange = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}
