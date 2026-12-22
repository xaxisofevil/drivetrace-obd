package com.ericbarone.drivetrace.obd

enum class Position(val spoken: String, val key: String, val short: String) {
    FRONT_LEFT("front left", "front_left", "FL"),
    FRONT_RIGHT("front right", "front_right", "FR"),
    REAR_RIGHT("rear right", "rear_right", "RR"),
    REAR_LEFT("rear left", "rear_left", "RL"),
}

/** Where each tire goes in a rotation: from -> to. */
enum class RotationPattern(val label: String, private val moves: Map<Position, Position>) {
    // FWD standard: fronts straight back, rears forward and across.
    FORWARD_CROSS(
        "Forward cross (fronts straight back, rears cross forward)",
        mapOf(
            Position.FRONT_LEFT to Position.REAR_LEFT, Position.FRONT_RIGHT to Position.REAR_RIGHT,
            Position.REAR_LEFT to Position.FRONT_RIGHT, Position.REAR_RIGHT to Position.FRONT_LEFT,
        ),
    ),
    REARWARD_CROSS(
        "Rearward cross (rears straight forward, fronts cross back)",
        mapOf(
            Position.FRONT_LEFT to Position.REAR_RIGHT, Position.FRONT_RIGHT to Position.REAR_LEFT,
            Position.REAR_LEFT to Position.FRONT_LEFT, Position.REAR_RIGHT to Position.FRONT_RIGHT,
        ),
    ),
    X_PATTERN(
        "X pattern (every tire crosses)",
        mapOf(
            Position.FRONT_LEFT to Position.REAR_RIGHT, Position.FRONT_RIGHT to Position.REAR_LEFT,
            Position.REAR_LEFT to Position.FRONT_RIGHT, Position.REAR_RIGHT to Position.FRONT_LEFT,
        ),
    ),
    FRONT_TO_BACK(
        "Front to back (no crossing)",
        mapOf(
            Position.FRONT_LEFT to Position.REAR_LEFT, Position.FRONT_RIGHT to Position.REAR_RIGHT,
            Position.REAR_LEFT to Position.FRONT_LEFT, Position.REAR_RIGHT to Position.FRONT_RIGHT,
        ),
    ),
    SIDE_TO_SIDE(
        "Side to side",
        mapOf(
            Position.FRONT_LEFT to Position.FRONT_RIGHT, Position.FRONT_RIGHT to Position.FRONT_LEFT,
            Position.REAR_LEFT to Position.REAR_RIGHT, Position.REAR_RIGHT to Position.REAR_LEFT,
        ),
    );

    fun destination(from: Position): Position = moves.getValue(from)
}

/**
 * Which corner each module slot is, and which physical tire (numbered 1 to 4) sits at each corner.
 *
 * [followsSensor] covers the two ways a module can report. false: the module reports by corner (it
 * relearns after a rotation), so slot i is always [slotPosition]`[i]` and a rotation only changes which
 * tire is there. true: the module reports by sensor (it does not relearn), so slot i is always tire
 * i+1 and a rotation changes which corner that slot is. Which one this car does is found by checking
 * a gauge against the card after a rotation.
 */
data class TireLayout(
    val slotPosition: List<Position>,
    val tireAt: Map<Position, Int>,
    val followsSensor: Boolean,
    val verified: Boolean,
) {
    fun positionOf(slot: Tire): Position =
        if (followsSensor) tireAt.entries.first { it.value == slot.ordinal + 1 }.key else slotPosition[slot.ordinal]

    fun tireNumber(slot: Tire): Int =
        if (followsSensor) slot.ordinal + 1 else tireAt.getValue(slotPosition[slot.ordinal])

    /** The layout after the tires are moved by [pattern]. The module's own mapping is unchanged. */
    fun rotated(pattern: RotationPattern): TireLayout =
        copy(tireAt = tireAt.entries.associate { (pos, n) -> pattern.destination(pos) to n })

    fun encode(): String =
        slotPosition.joinToString(",") { it.name } + ";" +
            Position.values().joinToString(",") { "${it.name}=${tireAt.getValue(it)}" } + ";$followsSensor;$verified"

    companion object {
        /**
         * Slots in DID order are rear right, front right, rear left, front left. Inferred from a
         * gauge and a deflation test: slot 4 dropped when the front left was let out, slots 2 and 4
         * run hotter than 1 and 3 (fronts on a front-drive car), and slots 1 and 3 match the rear
         * right and rear left gauge readings. Slot 2 as front right follows by elimination. Tire
         * numbers start out equal to slot numbers.
         */
        val DEFAULT = TireLayout(
            slotPosition = listOf(Position.REAR_RIGHT, Position.FRONT_RIGHT, Position.REAR_LEFT, Position.FRONT_LEFT),
            tireAt = mapOf(Position.REAR_RIGHT to 1, Position.FRONT_RIGHT to 2, Position.REAR_LEFT to 3, Position.FRONT_LEFT to 4),
            followsSensor = false,
            verified = false,
        )

        fun parse(text: String?): TireLayout = runCatching {
            val p = text!!.split(';')
            val layout = TireLayout(
                slotPosition = p[0].split(',').map { Position.valueOf(it) },
                tireAt = p[1].split(',').associate { kv -> kv.substringBefore('=').let { Position.valueOf(it) } to kv.substringAfter('=').toInt() },
                followsSensor = p[2].toBoolean(),
                verified = p[3].toBoolean(),
            )
            check(layout.slotPosition.size == 4 && layout.slotPosition.toSet().size == 4)
            check(layout.tireAt.keys.size == 4 && layout.tireAt.values.toSet() == setOf(1, 2, 3, 4))
            layout
        }.getOrDefault(DEFAULT)
    }
}

/** Result of matching a gauge's four readings to the module's four slots. */
data class GaugeFit(
    val slotPosition: List<Position>,
    val psiPerCount: Double,
    val residual: Double,
    /** True when the next best assignment fits almost as well, so the match is a coin flip. */
    val ambiguous: Boolean,
)

object TireCalibration {
    /**
     * Matches [counts] (the module's raw count per slot) to [gauge] (psi per corner), taking the slot
     * order and scale that fit best. Both must come from the same moment, with the tires in the
     * same state (a gauge reading just after a drive against the module's reading from the end of
     * that drive). Needs the four pressures to differ by a couple of psi to tell tires apart.
     */
    fun fit(counts: Map<Tire, Int>, gauge: Map<Position, Double>): GaugeFit? {
        val slots = Tire.values().toList()
        val corners = Position.values().toList()
        if (counts.size != 4 || gauge.size != 4 || counts.values.any { it <= 0 }) return null
        var best: Triple<List<Position>, Double, Double>? = null
        var second = Double.MAX_VALUE
        for (perm in permutations(corners)) {
            val c = slots.indices.map { counts.getValue(slots[it]).toDouble() }
            val g = slots.indices.map { gauge.getValue(perm[it]) }
            val k = c.indices.sumOf { c[it] * g[it] } / c.sumOf { it * it }
            val residual = c.indices.sumOf { (g[it] - k * c[it]).let { d -> d * d } }
            if (best == null || residual < best.third) {
                if (best != null) second = minOf(second, best.third)
                best = Triple(perm, k, residual)
            } else {
                second = minOf(second, residual)
            }
        }
        val b = best ?: return null
        return GaugeFit(b.first, b.second, b.third, ambiguous = second < b.third * 2.0 + 0.5)
    }

    private fun <T> permutations(items: List<T>): List<List<T>> =
        if (items.size <= 1) listOf(items)
        else items.flatMap { head -> permutations(items - head).map { listOf(head) + it } }
}
