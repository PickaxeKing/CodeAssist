package dev.ide.interp

import java.lang.reflect.Method
import java.lang.reflect.Modifier

// Which JVM method a Kotlin call means: name mangling, overload specificity and what a parameter accepts. Pure functions
// of a class and the argument values; the per-dispatcher cache sits in [ReflectiveDispatcher].

/** Whether a JVM method/field name corresponds to the Kotlin name [kotlinName]. Kotlin MANGLES the JVM name
 *  in two ways this must see through:
 *   - a member that takes/returns an inline value class (`Color`, `Dp`, `TextUnit`, …) → `name-<hash>`; the
 *     hash never contains `$`, so a `$` excludes the sibling synthetics that share the prefix
 *     (`getRed-<hash>$annotations` (returns void), `foo-<hash>$default`);
 *   - an `internal` member → `name$<module>` (Material3's `MotionScheme.Companion.expressive()` compiles to
 *     `expressive$material3`), optionally layered on the value-class form (`name-<hash>$<module>`).
 *  For the internal case the part before the module suffix must be the Kotlin name (or its value-class-mangled
 *  form) and the suffix must be a SINGLE segment that isn't a known compiler synthetic (`default`/`annotations`
 *  have their own handling and must not be read as a real member). */
internal fun mangledNameMatches(jvmName: String, kotlinName: String): Boolean {
    if (jvmName == kotlinName) return true
    if (firstLetterCaseVariant(jvmName, kotlinName)) return true
    if (jvmName.startsWith("$kotlinName-") && '$' !in jvmName) return true
    val dollar = jvmName.indexOf('$')
    if (dollar <= 0) return false
    val base = jvmName.substring(0, dollar)
    val suffix = jvmName.substring(dollar + 1)
    val baseMatches = base == kotlinName || base.startsWith("$kotlinName-")
    return baseMatches && '$' !in suffix && suffix !in NON_INTERNAL_DOLLAR_SUFFIXES
}

/**
 * Whether [a] and [b] are identical except for the CASE of their first letter (`ScaleToBounds`↔`scaleToBounds`).
 * Compose "factory functions that mimic a constructor" are conventionally PascalCase, and several were RENAMED
 * to camelCase across versions — androidx renamed `SharedTransitionScope.ResizeMode.ScaleToBounds()` to
 * `scaleToBounds()`. A parse-only preview lowers the SOURCE call name verbatim, so a project written against the
 * older API looks up `ScaleToBounds` while the runtime it dispatches against (the project's newer Compose, or the
 * IDE's bundled one) only declares `scaleToBounds`. Bridging names that differ ONLY in the first letter's case is
 * narrow enough that it can't collide with an unrelated member (the whole rest of the name must be equal), and it
 * is only ever consulted on [mangledNameMatches]'s FALLBACK path — reached only when the looked-up name is not a
 * declaration the class's `@Metadata` names, i.e. the exact name genuinely does not exist on the class.
 */
private fun firstLetterCaseVariant(a: String, b: String): Boolean =
    a.length == b.length && a.isNotEmpty() &&
        a[0] != b[0] && a[0].lowercaseChar() == b[0].lowercaseChar() &&
        a.regionMatches(1, b, 1, a.length - 1)

/** The `$`-suffixed synthetics [mangledNameMatches] must NOT treat as an `internal` module suffix — they are
 *  compiler-generated siblings of a real member (handled elsewhere), not the member itself. */
private val NON_INTERNAL_DOLLAR_SUFFIXES = setOf("default", "annotations")

/**
 * Find an instance method `name`/[argCount] declared on a **public** class or interface of [cls], so it is
 * invokable without `setAccessible` — a concrete impl like `java.util.Arrays$ArrayList` isn't open under the
 * JDK module system, but the `List`/`Iterator` interface method it overrides is. Returns null if none is
 * found on a public type (callers fall back to a force-accessible lookup). */
internal fun publicMethod(cls: Class<*>, name: String, argCount: Int): Method? {
    val seen = HashSet<Class<*>>()
    val queue = ArrayDeque<Class<*>>()
    queue.add(cls)
    while (queue.isNotEmpty()) {
        val c = queue.removeFirst()
        if (!seen.add(c)) continue
        if (Modifier.isPublic(c.modifiers)) {
            c.declaredMethods.firstOrNull {
                it.name == name && it.parameterCount == argCount &&
                    Modifier.isPublic(it.modifiers) && !Modifier.isStatic(it.modifiers)
            }?.let { return it }
        }
        c.superclass?.let { queue.add(it) }
        c.interfaces.forEach { queue.add(it) }
    }
    return null
}

/** A same-arity method to attempt as a LAST RESORT when no overload accepts the args as-is (see
 *  [findMethodUncached]): [bindArgs]/coerceArg may still satisfy it (value-class (un)boxing). Prefers a
 *  public-declaring method; for an instance call re-resolves a non-public match to a public supertype so it
 *  is invokable under the JDK module system. Callers try this only AFTER the `$default` synthetic. */
internal fun findByArity(cls: Class<*>, name: String, args: List<Any?>, static: Boolean): Method? {
    val byArity = cls.methods.filter { m ->
        KotlinJvmNames.matches(cls, m.name, name) && !m.isVarArgs && m.parameterCount == args.size && (Modifier.isStatic(m.modifiers) == static)
    }
    val m = byArity.firstOrNull { Modifier.isPublic(it.declaringClass.modifiers) } ?: byArity.firstOrNull() ?: return null
    if (!static && !Modifier.isPublic(m.declaringClass.modifiers)) publicMethod(cls, m.name, m.parameterCount)?.let { return it }
    return m
}

internal fun findMethodUncached(cls: Class<*>, name: String, args: List<Any?>, static: Boolean): Method? {
    // Vararg methods are excluded here (`!isVarArgs`) and handled by [findVarargMethod]/[invokeVararg]:
    // their JVM arity counts the array as ONE param, so an exact-arity match would mis-bind the scalar args.
    val byArity = cls.methods.filter { m ->
        KotlinJvmNames.matches(cls, m.name, name) && !m.isVarArgs && m.parameterCount == args.size && (Modifier.isStatic(m.modifiers) == static)
    }
    // Among the accepting candidates, prefer one whose JVM name EXACTLY equals the looked-up name over a
    // `@JvmName` sibling that `@Metadata` records under the SAME Kotlin name. `CollectionsKt` emits both
    // `flatMap` (transform: (T)->Iterable) and `@JvmName("flatMapSequence") flatMap` (transform: (T)->Sequence)
    // — both Kotlin-named `flatMap`, so [KotlinJvmNames.matches] accepts both, and their ERASED params are
    // identical (Iterable, Function1). Without this the pick falls to JVM `getMethods()` order (a per-run
    // heisenbug); choosing `flatMapSequence` makes the lambda's `List` result get used as a `Sequence`
    // (ClassCastException). The resolver already selected the exact JVM name, so honor it when a literal match
    // ACCEPTS the args; fall back to the metadata/mangled match otherwise (a value-class `toString` has only
    // `toString-impl`, no literal `toString`, and an `internal` `f` only `f$module`).
    val acceptingAll = byArity.filter { paramsAccept(it.parameterTypes, args) }
    // An ARRAY parameter accepts a List argument only through the interpreter's List→array coercion (arrays
    // are modeled as Lists). That coercion must not compete with a direct match: `list + list` fits
    // `plus(Collection, Iterable)` directly and `plus(Collection, Object[])` only by coercion, and the
    // incomparable array overload knocked the Iterable one out of the most-specific ranking below: leaving
    // `plus(Collection, Object)`, the ELEMENT overload, which nested the second list as one element (JetNews
    // `PostsFeed.allPosts`). Keep the coercing overloads only when nothing matches directly.
    val direct = acceptingAll.filter { m ->
        m.parameterTypes.withIndex().none { (i, p) -> p.isArray && args.getOrNull(i) is List<*> }
    }.ifEmpty { acceptingAll }
    val accepting = direct.filter { it.name == name }.ifEmpty { direct }
    // Prefer the MOST SPECIFIC applicable overload (Java/Kotlin overload resolution) rather than whichever
    // getMethods() lists first — that order is JVM-dependent, so an ambiguous set would resolve differently
    // across runtimes. e.g. RangesKt.rangeTo(Float, Float) fits BOTH rangeTo(float, float) ->
    // ClosedFloatingPointRange and the generic rangeTo(Comparable, Comparable) -> ClosedRange; the float
    // overload must win (else 0f..50f is typed as its ClosedRange supertype and a Slider valueRange gets the
    // wrong type). "Most specific" = every (boxed) parameter is a subtype of the others'; ties/incomparable
    // sets fall back to the accepting order.
    val ranked = accepting.filter { cand -> accepting.all { notLessSpecific(cand.parameterTypes, it.parameterTypes) } }
        // No parameter-type-only most-specific overload (incomparable applicable overloads — e.g.
        // `Intent.putExtra(String, CharSequence)` vs `(String, Serializable)` for a value that is both):
        // break the tie by the ARGUMENTS' runtime types rather than JVM getMethods() order.
        .ifEmpty { mostSpecificForArgs(accepting, args) }
        .ifEmpty { accepting }
    // Return null when NO same-arity overload actually accepts the args (ranked is empty iff accepting is):
    // invoking a non-accepting overload only throws an argument-type mismatch, and it hides the real target —
    // a DEFAULTED overload reached via its `$default` synthetic (`Color(Float, Float, Float)` -> the 5-param
    // Float `Color$default`, when a same-arity `Color(Int, Int, Int)` exists but can't take Floats). Returning
    // null lets [invokeStatic]/[invoke] fall through to that synthetic path instead of crashing.
    val chosen = ranked.firstOrNull { Modifier.isPublic(it.declaringClass.modifiers) }
        ?: ranked.firstOrNull()
        ?: return null
    // The match may be declared on a NON-public type that `getMethods()` surfaced as the only override —
    // e.g. `java.util.Arrays$ArrayList.get` (the result of `listOf(…)`): not invokable under the JDK module
    // system even with setAccessible. Re-resolve to the same instance method on a PUBLIC supertype/interface
    // (`List.get`), which IS invokable (virtual dispatch reaches the real impl). `listOf(…)[i]` → `List.get`.
    if (!static && !Modifier.isPublic(chosen.declaringClass.modifiers)) {
        publicMethod(cls, chosen.name, chosen.parameterCount)?.let { return it }
    }
    return chosen
}

internal fun findVarargMethodUncached(cls: Class<*>, name: String, args: List<Any?>, static: Boolean): Method? {
    val candidates = cls.methods.filter { m ->
        m.isVarArgs && KotlinJvmNames.matches(cls, m.name, name) && Modifier.isStatic(m.modifiers) == static &&
            m.parameterCount >= 1 && args.size >= m.parameterCount - 1 &&
            leadingParamsAccept(m.parameterTypes, args, m.parameterCount - 1)
    }
    return candidates.firstOrNull { Modifier.isPublic(it.declaringClass.modifiers) } ?: candidates.firstOrNull()
}

internal fun leadingParamsAccept(params: Array<Class<*>>, args: List<Any?>, count: Int): Boolean =
    (0 until count).all { i -> paramAccepts(params[i], args[i]) }

/** Whether each argument fits the (possibly primitive) parameter type — null fits any reference type, an
 *  interpreted lambda fits any functional interface, and an unboxed inline-value-class value fits a boxed
 *  value-class param (`bindArgs` boxes it via `box-impl` at invoke time). */
internal fun paramsAccept(params: Array<Class<*>>, args: List<Any?>): Boolean =
    params.size == args.size && params.indices.all { i -> paramAccepts(params[i], args[i]) }

/** Whether argument [a] fits parameter type [p]. A `Collection` also fits an ARRAY parameter — the
 *  interpreter models Kotlin arrays (`arrayOf`/`Array(n){}`/`vararg`) as Lists, so an array-typed stdlib
 *  receiver/parameter (`ArraysKt.map(Object[], …)`) accepts one; [coerceArg] materializes the real array. */
internal fun paramAccepts(p: Class<*>, a: Any?): Boolean = when (a) {
    null -> !p.isPrimitive
    is InterpretedLambda -> p.isInterface || p == Any::class.java
    else -> wrap(p).isInstance(a) || acceptsValueClassUnderlying(p, a) || acceptsBoxedValueClassUnboxed(p, a) ||
        (isIntegerValue(a) && isIntegerType(p)) ||
        (isFloatingValue(a) && isFloatingType(p)) ||
        (p.isArray && a is Collection<*> && collectionFitsArray(a, p.componentType))
}

/** Whether a Collection can materialize into an array of [componentType]: every element must fit the
 *  (boxed) component type. This keeps the array-from-Collection acceptance from matching the WRONG stdlib
 *  overload — a `List<Item>` fits `map(Object[], …)` but not `map(int[], …)`, while `intArrayOf(1,2,3)`'s
 *  `List<Int>` fits both `int[]` and `Object[]` (either yields the same result). */
internal fun collectionFitsArray(c: Collection<*>, componentType: Class<*>): Boolean =
    c.all { it == null || wrap(componentType).isInstance(it) || acceptsValueClassUnderlying(componentType, it) }

/** Whether method params [a] are not-less-specific than [b] (each boxed param of a is assignable to the
 *  corresponding boxed param of b) — the "more specific" relation from Java overload resolution, used to
 *  pick the tightest applicable overload deterministically (not by JVM getMethods() order). */
internal fun notLessSpecific(a: Array<Class<*>>, b: Array<Class<*>>): Boolean =
    a.size == b.size && a.indices.all { wrap(b[it]).isAssignableFrom(wrap(a[it])) }

/** Break a tie among applicable overloads that have NO parameter-type-only most-specific member (their
 *  parameter types are pairwise incomparable) by the ARGUMENTS' runtime types: keep the candidates whose
 *  parameters are the closest supertypes of the actual args (minimal total hierarchy distance). Deterministic
 *  where `getMethods()` order is not — e.g. a `StringBuilder` (both `CharSequence` and `Serializable`) fed to
 *  `putExtra(String, CharSequence)` vs `(String, Serializable)` picks the nearer `CharSequence`. Null and
 *  interpreted-lambda args carry no comparable runtime type, so they don't influence the score. */
internal fun mostSpecificForArgs(candidates: List<Method>, args: List<Any?>): List<Method> {
    if (candidates.size < 2) return candidates
    fun distance(from: Class<*>, to: Class<*>): Int {
        val target = wrap(to)
        if (!target.isAssignableFrom(wrap(from))) return Int.MAX_VALUE / 4
        val seen = HashSet<Class<*>>()
        val queue = ArrayDeque<Pair<Class<*>, Int>>().apply { add(wrap(from) to 0) }
        while (queue.isNotEmpty()) {
            val (c, d) = queue.removeFirst()
            if (c == target) return d
            if (!seen.add(c)) continue
            c.superclass?.let { queue.add(it to d + 1) }
            c.interfaces.forEach { queue.add(it to d + 1) }
        }
        return Int.MAX_VALUE / 4
    }
    fun score(m: Method): Long = args.indices.sumOf { i ->
        val a = args[i]
        if (a == null || a is InterpretedLambda) 0L else distance(a.javaClass, m.parameterTypes[i]).toLong()
    }
    val scored = candidates.map { it to score(it) }
    val min = scored.minOf { it.second }
    return scored.filter { it.second == min }.map { it.first }
}

/** A stable key for [args] by runtime type — enough to pick the same overload, distinguishing null,
 *  omitted (default), an interpreted lambda, and each concrete class. */
internal fun argShape(args: List<Any?>): String {
    InterpProfile.count("argShape")
    return buildString {
        for (a in args) {
            when {
                a == null -> append('∅')
                a === OmittedArg -> append('_')
                a is InterpretedLambda -> append('λ')
                else -> append(a.javaClass.name)
            }
            append(';')
        }
    }
}

/** A one-line summary appended to a dispatch-failure message: the supplied ARG runtime types, and what the
 *  class actually offers for [name] — how many same-named methods, and the `$default` synthetics with their
 *  parameter shapes (scanning declared AND public methods). Turns an environment-specific "no method"/"no
 *  static" — a preview that renders on desktop but fails only on device — into a self-diagnosing report:
 *  `0 $default synthetic(s)` means the defaulted-arg synthetic was stripped/absent in that build, while an
 *  unexpected arg type points at a wrong receiver/argument upstream. Only computed on the (cold) throw path. */
internal fun dispatchFailureDetail(cls: Class<*>, name: String, args: List<Any?>): String {
    val argTypes = args.joinToString(", ") { a ->
        when { a == null -> "null"; a === OmittedArg -> "_"; else -> a.javaClass.name }
    }
    val all = runCatching { (cls.methods.asSequence() + cls.declaredMethods.asSequence()).distinct().toList() }.getOrDefault(emptyList())
    val named = all.count { runCatching { KotlinJvmNames.matches(cls, it.name, name) }.getOrDefault(false) }
    val synthetics = all.filter {
        Modifier.isStatic(it.modifiers) && it.name.endsWith("\$default") &&
            runCatching { isDefaultSynthetic(cls, it.name, name) }.getOrDefault(false)
    }
    val synShapes = synthetics.joinToString("; ") { it.parameterTypes.joinToString(",") { p -> p.simpleName } }
    return " [args: [$argTypes]; $named `$name` method(s); ${synthetics.size} \$default synthetic(s)" +
        (if (synShapes.isNotEmpty()) " ($synShapes)" else "") + "]"
}

internal fun wrap(c: Class<*>): Class<*> = when (c) {
    Int::class.javaPrimitiveType -> Integer::class.java
    Long::class.javaPrimitiveType -> java.lang.Long::class.java
    Double::class.javaPrimitiveType -> java.lang.Double::class.java
    Float::class.javaPrimitiveType -> java.lang.Float::class.java
    Boolean::class.javaPrimitiveType -> java.lang.Boolean::class.java
    Char::class.javaPrimitiveType -> Character::class.java
    Byte::class.javaPrimitiveType -> java.lang.Byte::class.java
    Short::class.javaPrimitiveType -> java.lang.Short::class.java
    else -> c
}

/** An INTEGER primitive or its wrapper (Byte/Short/Int/Long). Kotlin adapts an integer LITERAL to the
 *  expected integer type (`SharingStarted.WhileSubscribed(5000)` where the param is `Long`), but the
 *  parse-only lowerer types the literal as `Int`; [paramAccepts] admits an integer value for such a param
 *  and [coerceArg]/[coerceNumber] converts it, since JVM reflection won't widen Integer→long. Deliberately
 *  integer-only: Kotlin does NOT implicitly convert between integer and floating-point types (a `Float`
 *  arg must NOT satisfy an `Int` param — that would mis-pick `f(Int,Int,Int)` over `f(Float,…)`). An
 *  exact-type overload still wins ([mostSpecificForArgs] scores it nearer), so this only ADDS an integer
 *  arg where no exact overload accepts it. */
internal fun isIntegerType(p: Class<*>): Boolean = when (p) {
    Int::class.javaPrimitiveType, Integer::class.java,
    Long::class.javaPrimitiveType, java.lang.Long::class.java,
    Short::class.javaPrimitiveType, java.lang.Short::class.java,
    Byte::class.javaPrimitiveType, java.lang.Byte::class.java -> true
    else -> false
}

internal fun isIntegerValue(a: Any?): Boolean = a is Int || a is Long || a is Short || a is Byte

internal fun isFloatingType(p: Class<*>): Boolean = when (p) {
    Float::class.javaPrimitiveType, java.lang.Float::class.java,
    Double::class.javaPrimitiveType, java.lang.Double::class.java -> true
    else -> false
}

internal fun isFloatingValue(a: Any?): Boolean = a is Float || a is Double

internal fun coerceNumber(n: Number, p: Class<*>): Any = when (wrap(p)) {
    java.lang.Long::class.java -> n.toLong()
    Integer::class.java -> n.toInt()
    java.lang.Short::class.java -> n.toShort()
    java.lang.Byte::class.java -> n.toByte()
    java.lang.Float::class.java -> n.toFloat()
    java.lang.Double::class.java -> n.toDouble()
    else -> n
}

internal fun zeroValue(type: Class<*>): Any? = when (type) {
    Int::class.javaPrimitiveType -> 0
    Long::class.javaPrimitiveType -> 0L
    Short::class.javaPrimitiveType -> 0.toShort()
    Byte::class.javaPrimitiveType -> 0.toByte()
    Char::class.javaPrimitiveType -> ' '
    Double::class.javaPrimitiveType -> 0.0
    Float::class.javaPrimitiveType -> 0f
    Boolean::class.javaPrimitiveType -> false
    else -> null
}
