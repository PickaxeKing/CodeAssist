package dev.ide.interp

import dev.ide.lang.kotlin.interp.RArg
import dev.ide.lang.kotlin.interp.ResolvedCallable

/**
 * Sentinel marking a parameter slot the call left to its default — produced by [reorderNamedArgs] when a
 * named argument omits a defaulted parameter (so the supplied args no longer fill the leading slots). The
 * binding paths treat it as "not provided" and let the callee substitute its own default (via the Kotlin
 * `$default` synthetic, or Compose's `$default` bitmask).
 */
object OmittedArg

/**
 * Reorder evaluated [args] (in source order, 1:1 with [rawArgs]) into the callee's declared parameter order
 * when the call uses NAMED arguments, returning a dense list of size [paramNames].size with [OmittedArg] in
 * every slot no argument targets. A trailing lambda still binds to the LAST parameter (Kotlin's
 * trailing-lambda rule). Returns [args] unchanged when the parameter names aren't known, an argument can't be
 * mapped, or the call is purely positional with nothing to remap — so the positional fast paths stay
 * untouched, and a second call on an already-reordered list (size ≠ [rawArgs].size) is a no-op.
 *
 * A purely POSITIONAL call is also reordered when it ends in a syntactic trailing lambda that must SKIP
 * defaulted parameters to reach the last one: `Theme { content }` for `fun Theme(dark: Boolean = …, content:
 * () -> Unit)` binds the lambda to `content` and defaults `dark` — not the lambda to `dark` (which would leave
 * the required `content` null). Only when fewer args than parameters are supplied; a fully-supplied positional
 * call already lines up 1:1, so it stays on the untouched fast path.
 */
fun reorderNamedArgs(paramNames: List<String>, rawArgs: List<RArg>, args: List<Any?>): List<Any?> {
    if (paramNames.isEmpty() || args.size != rawArgs.size) return args
    val hasNamed = rawArgs.any { it.name != null }
    val trailingLambdaSkipsDefaults = rawArgs.lastOrNull()?.trailingLambda == true && args.size < paramNames.size
    if (!hasNamed && !trailingLambdaSkipsDefaults) return args
    val n = paramNames.size
    val nameToIndex = HashMap<String, Int>(n * 2)
    paramNames.forEachIndexed { i, nm -> nameToIndex.putIfAbsent(nm, i) }
    val slots = MutableList<Any?>(n) { OmittedArg }
    // Only a SYNTACTIC trailing lambda (`{ }` outside the parens) binds to the last parameter. A lambda inside
    // the parens — `onCheckedChange = { }` (named) or a positional `f(x, { })` — is a normal value argument
    // that binds by name/position, NOT to the last parameter.
    val trailingLambda = rawArgs.lastOrNull()?.trailingLambda == true
    for (i in args.indices) {
        val target = when {
            rawArgs[i].name != null -> nameToIndex[rawArgs[i].name] ?: return args
            trailingLambda && i == args.lastIndex -> n - 1
            // A positional argument binds to its ARGUMENT INDEX — Kotlin's rule, including a positional placed
            // AFTER a named one (`Icon(imageVector = X, "")` binds `""` to parameter 1, contentDescription).
            // A running "next positional" counter would instead reuse slot 0 (already filled by the named
            // `imageVector`), dropping the image → the wrong overload is selected → a null painter at render.
            else -> i
        }
        if (target !in 0 until n) return args
        slots[target] = args[i]
    }
    // Trailing omitted slots need no placeholder — they're simply not supplied and the callee's `$default`
    // machinery fills them. Keep only through the last supplied arg (interior gaps stay as [OmittedArg]); this
    // also keeps the supplied-arg count low, so a runtime method with a different default count still binds.
    val lastSupplied = slots.indexOfLast { it !== OmittedArg }
    return if (lastSupplied == n - 1) slots else slots.subList(0, lastSupplied + 1).toList()
}

/**
 * Which of [args] (in the order the dispatcher will pass them) target a `@Composable` function-type parameter
 * of [callee] — so a lambda there must be invoked with a threaded `Composer`. Aligned positionally to the
 * callee's value parameters, with the Kotlin trailing-lambda rule applied: a lambda in the LAST argument slot
 * binds to the last value parameter, so `items(xs) { … }` (whose composable `itemContent` is the final param
 * after defaulted ones) is detected even though the source args don't line up with declaration order.
 * [leadingReceiver] marks a prepended extension receiver that isn't a declared value parameter.
 */
fun composableParamFlags(callee: ResolvedCallable, args: List<Any?>, leadingReceiver: Boolean = false): List<Boolean> {
    val params = (callee as? ResolvedCallable.Library)?.paramTypes ?: return List(args.size) { false }
    val offset = if (leadingReceiver) 1 else 0
    // After named-arg reordering the args sit at their declared positions, so the trailing-lambda remap (a
    // heuristic for purely positional calls) is off — arg i aligns to value param i - offset directly.
    val ordered = args.any { it === OmittedArg }
    return List(args.size) { i ->
        if (i < offset) return@List false
        val pt = if (!ordered && i == args.lastIndex && args[i] is InterpretedLambda)
            params.lastOrNull() else params.getOrNull(i - offset)
        pt?.isComposable == true
    }
}
