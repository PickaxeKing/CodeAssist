package dev.ide.interp

import java.lang.reflect.Method

// Kotlin's default arguments on the JVM: finding the `name$default` synthetic or the marker constructor, and telling its
// real parameters from the mask and marker behind them.

/** The trailing marker parameter of every Kotlin default-args synthetic constructor — distinguishes it
 *  from the real constructor (which shares the leading parameters) when scanning `declaredConstructors`. */
internal const val DEFAULT_CONSTRUCTOR_MARKER = "kotlin.jvm.internal.DefaultConstructorMarker"

/** The trailing parameter of a SUSPEND function (and of its default-args synthetic, AFTER the
 *  mask+marker) — how the gesture detectors (`detectDragGestures`/…) are told apart from a plain
 *  defaulted function whose synthetic ends at the marker. */
internal val CONTINUATION_CLASS: Class<*> = kotlin.coroutines.Continuation::class.java

/**
 * Whether the call supplied FEWER arguments than the resolved overload declares — so it omitted trailing
 * defaulted parameters that [reorderNamedArgs] left no [OmittedArg] hole for.
 *
 * That trim is what makes `Modifier.padding(start = 16.dp)` arrive as a single `Dp`, indistinguishable from
 * `Modifier.padding(16.dp)`; the exact-arity reflective lookup then binds the ONE-param `padding(all)`
 * overload and every direction gets padded. When this is true the exact-arity match is a DIFFERENT overload,
 * so the `$default` synthetic — pinned to the resolved parameter count — is tried first, with the
 * exact-arity match kept as the fallback for a version-skewed runtime whose method really is that short.
 *
 * [declaredParams] is the resolved overload's declared VALUE-parameter count (-1 when unknown, or when the
 * callee is `vararg`/`suspend` and its supplied-arg count legitimately differs); [args] leads with
 * [receiverCount] receivers, which are not among those value parameters.
 */
internal fun omitsTrailingDefaults(declaredParams: Int, args: List<Any?>, receiverCount: Int): Boolean =
    declaredParams >= 0 && args.none { it === OmittedArg } && declaredParams + receiverCount > args.size

/** The resolved overload's real-parameter count as its `$default` synthetic declares it — the value
 *  parameters plus the [receiverCount] receivers that precede them in the JVM signature. -1 (unknown) when
 *  [declaredParams] is. */
internal fun declaredRealParams(declaredParams: Int, receiverCount: Int): Int =
    if (declaredParams < 0) -1 else declaredParams + receiverCount

internal fun isDefaultSynthetic(cls: Class<*>, jvmName: String, kotlinName: String): Boolean =
    jvmName.endsWith("\$default") && KotlinJvmNames.matches(cls, jvmName.removeSuffix("\$default"), kotlinName)

/** A `$default` synthetic's REAL (pre-mask) parameter count — its receivers and value parameters. For a
 *  suspend function that is the `Continuation`'s index (the masks follow it); otherwise the parameters
 *  before the mask words and the trailing marker. */
internal fun syntheticRealParamCount(m: Method): Int {
    val params = m.parameterTypes
    val contSlot = params.indexOfFirst { CONTINUATION_CLASS.isAssignableFrom(it) }
    return if (contSlot >= 0) contSlot else defaultSyntheticRealParamCount(params.size)
}

/** The real value-param count of a `$default` synthetic with [pc] total params. Its shape is
 *  `(realParams…, int mask × ceil(realParams/32), Object marker)`, so with >32 defaulted params there is more
 *  than one mask word and the count is NOT simply `pc - 2`. Solve for the realParams that makes the mask-word
 *  count consistent (unambiguous — `pc` maps to exactly one valid split). */
internal fun defaultSyntheticRealParamCount(pc: Int): Int {
    var mc = 1
    while (mc <= 8) { // up to 256 defaulted params — far beyond anything real
        val r = pc - mc - 1
        if (r >= 1 && (r + 31) / 32 == mc) return r
        mc++
    }
    return pc - 2
}

/** Specificity score for a `$default` synthetic against [realArgs] (higher = more specific): +1 per arg
 *  slot where the arg is a collection AND the param is an ARRAY whose component every element fits. A raw
 *  `Collection`/`List` param scores 0 there (erasure hides its element type), so a vararg overload wins the
 *  tie over a same-arity `List` overload for a homogeneous array-shaped arg. */
internal fun defaultSyntheticSpecificity(m: Method, realArgs: List<Any?>): Int {
    val params = m.parameterTypes
    var score = 0
    for (i in realArgs.indices) {
        val a = realArgs[i]
        val p = params.getOrNull(i) ?: continue
        if (a is Collection<*> && p.isArray && a.all { it == null || wrap(p.componentType).isInstance(it) }) score++
    }
    return score
}

/** The synthetic is `(realParams…, int mask × ceil(n/32), Object marker)` — or, for a SUSPEND function,
 *  `(realParams…, Continuation, int mask×k, Object marker)` with the continuation between the reals and the
 *  mask ([realArgs] carries it as their last element, appended by [dispatchSuspend]); [realArgs] must fit
 *  the first `n` reals. */
internal fun fitsDefaultSynthetic(m: Method, realArgs: List<Any?>): Boolean {
    val params = m.parameterTypes
    val contSlot = params.indexOfFirst { CONTINUATION_CLASS.isAssignableFrom(it) }
    val suspend = contSlot >= 0
    val valueArgs = if (suspend) realArgs.dropLast(1) else realArgs // exclude the appended continuation
    val n: Int
    val maskSlot: Int // index of the first mask int (after the reals, or after the continuation for suspend)
    if (suspend) {
        n = contSlot; maskSlot = contSlot + 1
        if (params.size < maskSlot + 2) return false // need at least one mask int + the marker
    } else {
        if (params.size < valueArgs.size + 2) return false
        n = defaultSyntheticRealParamCount(params.size); maskSlot = n
    }
    if (params[maskSlot] != Int::class.javaPrimitiveType || params[params.size - 1].isPrimitive) return false
    val k = valueArgs.size
    val ordered = valueArgs.any { it === OmittedArg }
    val trailingLambda = !ordered && valueArgs.lastOrNull() is InterpretedLambda
    for (i in 0 until k) {
        val a = valueArgs[i]
        if (a === OmittedArg) continue // an omitted slot fits any param (the synthetic supplies its default)
        val slot = if (trailingLambda && i == k - 1) n - 1 else i
        if (slot !in 0 until n) return false
        // Same acceptance as the exact-arity path — including a boxed value-class arg for a mangled
        // unboxed-underlying param (`Modifier.background(color)`, whose `shape` is defaulted so the call
        // routes here): the bind unboxes it via [coerceArg], so the fit check must admit it.
        if (!paramAccepts(params[slot], a)) return false
    }
    return true
}

/** The fitting synthetic default-args constructor for [realArgs], paired with its `int` mask count. Prefers
 *  the one whose real-param count equals the resolved overload's [declaredParamCount] (with the matching
 *  mask width `ceil(n/32)`); falls back to the smallest single-mask synthetic that fits when the resolver
 *  didn't carry an exact count (covers any class with ≤32 value parameters). */
internal fun findDefaultConstructor(cls: Class<*>, realArgs: List<Any?>, declaredParamCount: Int): Pair<java.lang.reflect.Constructor<*>, Int>? {
    if (declaredParamCount >= 1) {
        val masks = (declaredParamCount + 31) / 32
        cls.declaredConstructors.firstOrNull {
            defaultConstructorRealParams(it.parameterTypes, masks) == declaredParamCount && fitsRealParams(it.parameterTypes, declaredParamCount, realArgs)
        }?.let { return it to masks }
    }
    return cls.declaredConstructors
        .filter { val n = defaultConstructorRealParams(it.parameterTypes, 1); n >= 0 && fitsRealParams(it.parameterTypes, n, realArgs) }
        .minByOrNull { it.parameterCount }
        ?.let { it to 1 }
}

/** The real (value) parameter count of a Kotlin default-args synthetic constructor whose JVM shape is
 *  `(realParams…, int×[maskCount], DefaultConstructorMarker)` — i.e. `params.size - maskCount - 1` — or -1
 *  when [params] isn't that shape for [maskCount] (no trailing marker, or the mask slots aren't `int`). */
internal fun defaultConstructorRealParams(params: Array<Class<*>>, maskCount: Int): Int {
    val n = params.size - maskCount - 1
    if (n < 0 || params.last().name != DEFAULT_CONSTRUCTOR_MARKER) return -1
    if ((0 until maskCount).any { params[n + it] != Int::class.javaPrimitiveType }) return -1
    return n
}

/** Whether [realArgs] (already in declaration order, with [OmittedArg] holes) fit the first [n] real params
 *  of a synthetic — like [paramsAccept] but only over the leading reals, with an omitted slot fitting any
 *  param (the synthetic supplies that parameter's default). */
internal fun fitsRealParams(params: Array<Class<*>>, n: Int, realArgs: List<Any?>): Boolean {
    if (realArgs.size > n) return false
    for (i in realArgs.indices) {
        val a = realArgs[i]
        if (a === OmittedArg) continue
        val p = params[i]
        val ok = when (a) {
            is InterpretedLambda -> p.isInterface || p == Any::class.java
            null -> !p.isPrimitive
            // A boxed value-class param (`SpanStyle.fontStyle: FontStyle?`) also accepts the unboxed
            // underlying value the interpreter produced, and (the inverse) a mangled unboxed-underlying param
            // accepts a BOXED value-class arg — [boxValueClassIfNeeded]/[coerceArg] (un)box it at invoke time.
            else -> wrap(p).isInstance(a) || acceptsValueClassUnderlying(p, a) || acceptsBoxedValueClassUnboxed(p, a)
        }
        if (!ok) return false
    }
    return true
}

/** The generic parameter types of the REAL method behind a `<name>$default` synthetic [syn] (whose own
 *  signature is erased — no `List<Color>`), aligned to the synthetic's [n] real slots. The real method is
 *  either STATIC (its params line up 1:1 with the synthetic's slots — a top-level/extension callable) or an
 *  INSTANCE method (its `$this` receiver is the synthetic's FIRST slot but implicit in the real method, so
 *  its params line up with slots 1..n-1). Try both, matching by name + identical erased param types; align
 *  the found method's generics to synthetic slots (a receiver slot keeps its raw type). Null when neither
 *  matches (a rarer shape, e.g. a member extension) — the caller then boxes only scalars. */
internal fun realMethodGenericParams(cls: Class<*>, syn: Method, n: Int): Array<java.lang.reflect.Type>? {
    val realName = syn.name.removeSuffix("\$default")
    val synParams = syn.parameterTypes
    for (offset in intArrayOf(0, 1)) {
        val realCount = n - offset
        if (realCount < 0) continue
        val real = cls.methods.firstOrNull { r ->
            r.name == realName && !r.name.endsWith("\$default") && r.parameterCount == realCount &&
                (0 until realCount).all { r.parameterTypes[it] == synParams[it + offset] }
        } ?: continue
        val g = real.genericParameterTypes
        return Array(n) { s -> if (s < offset) synParams[s] else g.getOrElse(s - offset) { synParams[s] } }
    }
    return null
}
