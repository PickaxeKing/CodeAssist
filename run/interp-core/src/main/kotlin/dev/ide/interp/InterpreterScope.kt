package dev.ide.interp

import dev.ide.lang.kotlin.interp.RTypeArg
import dev.ide.lang.kotlin.interp.SlotId

// What an interpreted body runs in, and how control leaves it: the scope of slots, `return`/`break`/`continue`, and
// the carriers for a thrown value that is not a JVM `Throwable`.

/** A boxed result so a handled intrinsic can legitimately return `null`/`Unit` (distinct from "not one"). */
internal class Handled(val value: Any?)

/**
 * A lexical scope. Slots are unique within a function, but a declaration inside a loop or lambda executes
 * many times — so each scope holds only its OWN bindings and chains to its [parent]. [read] walks outward
 * to find an enclosing binding; [define] introduces a binding in this scope (params, local `val`/`var`,
 * loop variable); [assign] updates the binding in whichever scope owns it (so a mutated outer `var` stays
 * visible). This per-scope isolation is what makes closures capture per-iteration values.
 *
 * Backed by two small parallel arrays scanned linearly rather than a `HashMap`: a scope almost always holds
 * a handful of slots (a function's params, a loop variable, a lambda's params), so a linear scan over 0–4
 * ints beats hashing, and the arrays are allocated lazily on first [define] — a body scope that introduces
 * no locals (a `while`/`for` body, an expression lambda) costs nothing. This is the per-render hot path:
 * the previous `HashMap` allocated a node table plus a node per entry for every scope, every recomposition.
 */
internal class Env(private val parent: Env? = null) {
    init {
        InterpProfile.count("env")
    }

    private var keys: IntArray? = null
    private var values: Array<Any?>? = null
    private var size = 0

    /** Reified type-parameter bindings of the function this Env frames (`T` → its concrete type token).
     *  Set once at [invokeFunction] via [defineReified]; looked up the parent chain so a lambda / catch
     *  body inside a reified function still resolves `T`. Null (the common case) when the function is
     *  non-generic. */
    private var reified: Map<String, RTypeArg>? = null

    fun defineReified(m: Map<String, RTypeArg>) {
        if (m.isNotEmpty()) reified = m
    }

    /** The concrete type bound to reified type parameter [name] in this frame or an enclosing one, or null. */
    fun reifiedType(name: String): RTypeArg? {
        var e: Env? = this
        while (e != null) {
            e.reified?.get(name)?.let { return it }
            e = e.parent
        }
        return null
    }

    fun read(slot: SlotId): Any? {
        val key = slot.value
        var e: Env? = this
        while (e != null) {
            val i = e.indexOf(key)
            if (i >= 0) return e.values!![i]
            e = e.parent
        }
        return null
    }

    fun define(slot: SlotId, value: Any?) {
        val key = slot.value
        val i = indexOf(key)
        if (i >= 0) {
            values!![i] = value; return
        } // redefine in this scope (shadow/overwrite)
        var ks = keys
        var vs = values
        if (ks == null) {
            ks = IntArray(INITIAL); vs = arrayOfNulls(INITIAL); keys = ks; values = vs
        } else if (size == ks.size) {
            ks = ks.copyOf(size * 2); vs = vs!!.copyOf(size * 2); keys = ks; values = vs
        }
        ks[size] = key
        vs!![size] = value
        size++
    }

    fun assign(slot: SlotId, value: Any?) {
        val key = slot.value
        var e: Env? = this
        while (e != null) {
            val i = e.indexOf(key)
            if (i >= 0) {
                e.values!![i] = value; return
            }
            e = e.parent
        }
        define(
            slot,
            value
        ) // not previously declared (shouldn't happen post-resolution) → bind here
    }

    /** Index of [key] in this scope's own slots, or -1. Linear scan — scopes are tiny. */
    private fun indexOf(key: Int): Int {
        val ks = keys ?: return -1
        for (i in 0 until size) if (ks[i] == key) return i
        return -1
    }

    private companion object {
        const val INITIAL = 4
    }
}

/** Non-local control transfer for `return`; no stack trace (it's control flow, not an error). */
/** [label] is the lambda a `return@label` targets; null means the enclosing FUNCTION's frame, which is
 *  what a bare `return` inside an inline lambda unwinds to (Kotlin's non-local return). */
internal class ReturnSignal(val value: Any?, val label: String? = null) :
    RuntimeException(null, null, false, false) {
    // Computed only if something actually prints it, so the hot `return` path still allocates nothing
    // beyond the signal. A leaked signal used to surface as a bare "ReturnSignal:" with no hint of where
    // it came from; naming the label is what makes it findable.
    override val message: String
        get() = if (label != null)
            "`return@$label` escaped its lambda — no enclosing lambda carries that label"
        else "`return` escaped its function"
}

/** Loop control transfers for `break`/`continue` — stackless singletons (no per-throw allocation in a hot
 *  loop), caught by the enclosing [RNode.While]/[RNode.ForEach]. The unlabeled jumps reuse the singletons;
 *  a labeled jump (`break@outer`) carries its target [label] so an inner loop rethrows it to the loop it
 *  names. Both cases are stackless (no fill-in of the trace). */
internal sealed class LoopSignal : RuntimeException(null, null, false, false) {
    abstract val label: String?
}

internal class BreakSignal : LoopSignal() {
    override val label: String? get() = null
}

internal class ContinueSignal : LoopSignal() {
    override val label: String? get() = null
}

internal class LabeledBreakSignal(override val label: String) : LoopSignal()

internal class LabeledContinueSignal(override val label: String) : LoopSignal()

/** True when a break/continue [signal] should be handled by a loop tagged [loopLabel]: an unlabeled jump
 *  always stops at its innermost enclosing loop; a labeled jump only at the loop whose label it names. */
internal fun handledHere(signal: LoopSignal, loopLabel: String?): Boolean =
    signal.label == null || signal.label == loopLabel

/** Carries a non-`Throwable` value thrown by interpreted `throw` (e.g. a source exception object), so a
 *  `try`/`catch` can still match and bind it. A real `Throwable` is thrown directly. */
internal class KotlinThrow(val value: Any?) : RuntimeException(null, null, false, false)

/**
 * Carrier for a failure that is NOT a real `Throwable`: an exception whose class is declared in the
 * interpreted program is an interpreted object, and `kotlin.Result.failure` only accepts a `Throwable`.
 * Wrapping keeps the Result genuine (so one that escapes into bridged library code is well-formed);
 * [unwrapFailure] takes the thrown object back out before any of it reaches the program.
 */
internal class InterpretedFailure(val thrown: Any?) : RuntimeException(null, null, false, false)

/** A thrown value as something `Result.failure` accepts. */
internal fun asFailure(thrown: Any?): Throwable = thrown as? Throwable ?: InterpretedFailure(thrown)

/** The inverse of [asFailure]: what the program threw. */
internal fun unwrapFailure(t: Throwable?): Any? = (t as? InterpretedFailure)?.thrown ?: t
