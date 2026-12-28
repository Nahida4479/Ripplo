package io.github.nahida4479.ripplo.mesh

internal class PowerRules(
    private val mode: String,
    private val screenOn: Boolean,
    private val foreground: Boolean,
    private val charging: Boolean,
    private val level: Int,
) {
    companion object {
        const val ALWAYS = "always"
        const val BALANCED = "balanced"
        const val SAVER = "saver"
        const val LOW_BATTERY = 20
        const val DIRECT_WINDOW_MS = 40L * 1000L
        const val ADV_FAST = 2
        const val ADV_MEDIUM = 1
        const val ADV_SLOW = 0
        private const val DIRECT_ALONE_MS = 5L * 60L * 1000L
        private const val DIRECT_NEIGHBORS_MS = 15L * 60L * 1000L
        private const val LONELY_STEP_MS = 10L * 60L * 1000L
    }

    fun effective(): String = when {
        mode == ALWAYS -> ALWAYS
        !charging && level < LOW_BATTERY -> SAVER
        else -> mode
    }

    fun active(): Boolean = charging || (screenOn && foreground)

    fun full(): Boolean = effective() == ALWAYS || active()

    fun relayAllowed(): Boolean = effective() != SAVER || screenOn || charging

    fun radioAllowed(name: String, wanted: Boolean): Boolean = when {
        full() || wanted -> true
        name == "wifi-aware" || name == "nearby" -> false
        name == "wifi-direct" -> effective() == BALANCED
        else -> true
    }

    fun advertiseLevel(): Int = when {
        full() -> ADV_FAST
        effective() == BALANCED -> ADV_MEDIUM
        else -> ADV_SLOW
    }

    fun lonelyScanGapMs(): Long = if (full()) 20000L else 300000L

    fun lonelyAdvertiseGapMs(): Long = if (full()) 120000L else 600000L

    fun directWindowStart(now: Long, hasNeighbors: Boolean): Long? {
        val into = now % (if (hasNeighbors) DIRECT_NEIGHBORS_MS else DIRECT_ALONE_MS)
        return if (into < DIRECT_WINDOW_MS) now - into else null
    }

    fun pingEveryTicks(): Int = if (full()) 1 else 2

    fun probeTicks(hasNeighbors: Boolean, lonelyMs: Long): Int {
        val base = when (effective()) {
            ALWAYS -> return 3
            BALANCED -> if (active()) (if (hasNeighbors) 12 else 6) else (if (hasNeighbors) 72 else 48)
            else -> if (active()) (if (hasNeighbors) 24 else 12) else return 0
        }
        val steps = if (hasNeighbors || lonelyMs <= 0L) 0 else minOf(2, (lonelyMs / LONELY_STEP_MS).toInt())
        return base shl steps
    }

    fun loraRetryMs(misses: Int): Long {
        val (base, cap) = when (effective()) {
            ALWAYS -> Pair(20000L, 2L * 60L * 1000L)
            BALANCED -> if (active()) Pair(45000L, 10L * 60L * 1000L) else Pair(2L * 60L * 1000L, 15L * 60L * 1000L)
            else -> if (active()) Pair(2L * 60L * 1000L, 15L * 60L * 1000L) else Pair(10L * 60L * 1000L, 30L * 60L * 1000L)
        }
        val steps = minOf(maxOf(misses - 1, 0), 5)
        return minOf(base shl steps, cap)
    }

    fun lonelyTicks(): Int = when {
        effective() == ALWAYS -> 6
        active() -> 12
        else -> 0
    }
}
