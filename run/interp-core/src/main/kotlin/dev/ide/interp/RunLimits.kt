package dev.ide.interp

/**
 * The bounds on a runaway program (see `Interpreter.guardLoop` and `Interpreter.call`): how many iterations and
 * how long one loop may run, how long a whole pass may take, and how deep interpreted calls may nest.
 *
 * [PREVIEW] is generous enough that a real preview's loops never trip it and tight enough that a runaway loop
 * cannot hang the app past an ANR, since a preview interprets on the UI thread.
 */
class RunLimits(
    val loopIterations: Int,
    val loopNanos: Long,
    val passNanos: Long,
    val callDepth: Int,
) {
    companion object {
        /** A preview on the app's UI thread: 1M iterations or 3 s per loop, 4 s per pass (under Android's 5 s ANR). */
        val PREVIEW = RunLimits(loopIterations = 1_000_000, loopNanos = 3_000_000_000L, passNanos = 4_000_000_000L, callDepth = 500)
    }
}
