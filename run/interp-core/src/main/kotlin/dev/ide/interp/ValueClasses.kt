package dev.ide.interp

import java.lang.reflect.Method
import java.lang.reflect.Modifier

// Value classes at the reflection boundary. The interpreter keeps them unboxed; library code sometimes wants or returns
// the box.

/**
 * An inline value class's synthetic static `box-impl(underlying)`, or null when [cls] is not one. Asked for
 * nearly every argument of every reflective call, and `getDeclaredMethods` hands back fresh `Method` copies each
 * time, so the answer is kept per class. Weak on the class: the common answer is "not a value class" (a wrapper,
 * a `String`, a generated peer), which holds nothing; a real value class's `Method` does keep its class
 * reachable, and those are host library classes that live as long as the process anyway.
 */
internal fun boxImplOf(cls: Class<*>): Method? = valueClassMethod(boxImplCache, cls) {
    cls.declaredMethods.firstOrNull { it.name == "box-impl" && Modifier.isStatic(it.modifiers) && it.parameterCount == 1 }
}

/** The instance `unbox-impl()` of an inline value class, or null. Cached like [boxImplOf]. */
internal fun unboxImplOf(cls: Class<*>): Method? = valueClassMethod(unboxImplCache, cls) {
    cls.declaredMethods.firstOrNull { it.name == "unbox-impl" && it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) }
}

private val NO_METHOD = Any()

private val boxImplCache = java.util.WeakHashMap<Class<*>, Any>()

private val unboxImplCache = java.util.WeakHashMap<Class<*>, Any>()

private inline fun valueClassMethod(cache: java.util.WeakHashMap<Class<*>, Any>, cls: Class<*>, find: () -> Method?): Method? {
    synchronized(cache) { cache[cls] }?.let { return it as? Method }
    val found = runCatching(find).getOrNull()
    synchronized(cache) { cache[cls] = found ?: NO_METHOD }
    return found
}

/** [t] as an inline VALUE CLASS (one with a static `box-impl`), unwrapping declaration-site `out` variance
 *  (`? extends Color`). Null for a raw/type-variable type or a non-value-class — no element boxing needed. */
internal fun valueClassOf(t: java.lang.reflect.Type?): Class<*>? {
    val c = when (t) {
        is Class<*> -> t
        is java.lang.reflect.WildcardType -> t.upperBounds.firstOrNull() as? Class<*>
        else -> null
    } ?: return null
    return if (boxImplOf(c) != null) c else null
}

/** The value-class RETURN type of a functional-interface parameter, read off its generic type
 *  (`Density.() -> IntOffset` erases to `Function1<Density, IntOffset>`, whose LAST type argument is the
 *  return) — so an interpreted lambda that returns a value class (`Modifier.offset { IntOffset(…) }`,
 *  `graphicsLayer` blocks, `drawBehind`) has its UNBOXED result (a `Long`) BOXED before the compiled callee
 *  casts it (`class java.lang.Long cannot be cast to …IntOffset` otherwise). Null when the return isn't a
 *  value class. The non-composable-lambda analog of the composable path's return boxing. */
internal fun lambdaReturnValueClass(genericType: java.lang.reflect.Type?): Class<*>? =
    (genericType as? java.lang.reflect.ParameterizedType)?.actualTypeArguments?.lastOrNull()?.let { valueClassOf(it) }

/** The underlying value inside a BOXED inline value-class instance, via its synthetic `unbox-impl()`.
 *  Null when [cls] carries no such method (so the caller keeps its existing path). */
internal fun unboxValueClass(cls: Class<*>, boxed: Any): Any? = runCatching {
    val unbox = unboxImplOf(cls) ?: return null
    runCatching { unbox.isAccessible = true }
    unbox.invoke(boxed)
}.getOrNull()

/** Bound on how deep a value class can nest another (`Color`→`ULong`→`long`) when unboxing to a primitive
 *  param — real chains are 1–2 deep; the cap just stops a pathological/cyclic case. */
private const val MAX_VALUE_CLASS_NESTING = 8

/** If [value] is a BOXED inline value class (its class has a static `box-impl`) and [paramType] wants the
 *  unboxed underlying (a primitive, or the underlying's type — NOT the value class itself, which
 *  [boxValueClassIfNeeded] already short-circuits), unbox via the instance `unbox-impl` until it fits
 *  [paramType]; else null. RECURSIVE because a value class can wrap another value class: `Color`'s underlying
 *  is `ULong` (itself a value class over `long`), so `colorResource(...)` reaching a mangled `long` param
 *  needs Color → ULong → long, not a single unbox. */
internal fun unboxToUnderlying(value: Any, paramType: Class<*>): Any? {
    var current: Any = value
    repeat(MAX_VALUE_CLASS_NESTING) {
        val cls = current.javaClass
        if (boxImplOf(cls) == null) return null
        val unbox = unboxImplOf(cls) ?: return null
        runCatching { unbox.isAccessible = true }
        current = runCatching { unbox.invoke(current) }.getOrNull() ?: return null
        if (wrap(paramType).isInstance(current)) return current
    }
    return null
}

internal fun boxValueClassIfNeeded(value: Any?, paramType: Class<*>): Any? {
    // The last test is a primitive parameter fed its own wrapper (every unboxed `Dp`/`Color`/`Float`): nothing
    // to box or unbox.
    if (value == null || paramType.isInstance(value) || wrap(paramType).isInstance(value)) return value
    // Inverse of boxing: a BOXED value-class instance (a `Dp`, `Color`, `TextUnit`, …) reaching a parameter
    // typed as its UNBOXED underlying — a mangled `offset-<hash>(…, float, float)` wants the `Dp`'s float, not
    // the boxed `Dp`. The interpreter normally keeps value classes unboxed, but some library calls hand one
    // back boxed; unbox it here so the reflective invoke doesn't fail with "argument N has type float, got Dp".
    unboxToUnderlying(value, paramType)?.let { return it }
    if (paramType.isPrimitive) return value
    val box = boxImplOf(paramType)?.takeIf { wrap(it.parameterTypes[0]).isInstance(value) } ?: return value
    runCatching { box.isAccessible = true }
    return box.invoke(null, value)
}

/** Box an inline value-class component of a [Pair] the interpreter kept UNBOXED. `0f to Color(0xFF000000)`
 *  builds `Pair(0f, <Long>)` (Color unboxed to Long), but a `Pair<Float, Color>` param is read back with
 *  `pair.second as Color` (`Brush.linearGradient(colorStops = arrayOf(stop to color))`) — a raw Long there
 *  ClassCastExceptions deep in the callee. [pairType] is the parameter's `Pair<A, B>` generic type; each
 *  component is boxed only when its type argument is a value class. Returns [value] unchanged when it isn't
 *  a Pair, the type isn't a resolvable `Pair<A, B>`, or no component needs boxing. */
internal fun boxPairIfNeeded(value: Any?, pairType: java.lang.reflect.Type?): Any? {
    if (value !is Pair<*, *>) return value
    val args = (pairType as? java.lang.reflect.ParameterizedType)
        ?.takeIf { it.rawType == Pair::class.java }?.actualTypeArguments ?: return value
    if (args.size != 2) return value
    val first = valueClassOf(args[0])?.let { boxValueClassIfNeeded(value.first, it) } ?: value.first
    val second = valueClassOf(args[1])?.let { boxValueClassIfNeeded(value.second, it) } ?: value.second
    return if (first === value.first && second === value.second) value else Pair(first, second)
}

/** Materialize [value] into a real Java array of [componentType] (boxing value-class elements; a primitive
 *  component takes the element's unboxed form, a null primitive element its zero). */
internal fun toRealArray(value: Collection<*>, componentType: Class<*>): Any {
    val arr = java.lang.reflect.Array.newInstance(componentType, value.size)
    value.forEachIndexed { i, e ->
        val elem = if (componentType.isPrimitive && e == null) zeroValue(componentType) else boxValueClassIfNeeded(e, componentType)
        java.lang.reflect.Array.set(arr, i, elem)
    }
    return arr
}

/** Whether [paramType] is an inline value class whose underlying type accepts [value] — so an unboxed
 *  value-class value fits a boxed value-class parameter (it'll be boxed by [boxValueClassIfNeeded]). */
internal fun acceptsValueClassUnderlying(paramType: Class<*>, value: Any?): Boolean {
    val box = boxImplOf(paramType) ?: return false
    return wrap(box.parameterTypes[0]).isInstance(value)
}

/** The inverse of [acceptsValueClassUnderlying]: whether [value] is a BOXED inline value-class instance
 *  (a `Color`, `Dp`, … — as a library call returning `Object`/a generic `T` hands one back, e.g. a
 *  `State<Color>.value` read) whose unboxed underlying fits [paramType] — a mangled primitive param
 *  (`background-<hash>(…, long, …)` wants the `Color`'s `long`) or the underlying reference type. Delegates
 *  to [unboxToUnderlying] so this fit check exactly matches what [boxValueClassIfNeeded]/[coerceArg] perform
 *  at bind time (no false accept: a non-value-class or an unfit arg yields null there); recursive value-class
 *  nesting (`Color`→`ULong`→`long`) is handled by that helper. */
internal fun acceptsBoxedValueClassUnboxed(paramType: Class<*>, value: Any?): Boolean =
    value != null && value !is InterpretedLambda && unboxToUnderlying(value, paramType) != null
