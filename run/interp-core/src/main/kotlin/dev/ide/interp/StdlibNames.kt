package dev.ide.interp

// The Kotlin names the interpreter recognises by hand: which facades and functions it models itself, and how Kotlin's
// type names map to the JVM's.

/** Where the `Result` readers are declared — the value class itself and its extension facade.
 *  The discriminator for [RESULT_ACCESSORS], whose names collide with collection operators. */
internal val RESULT_FACADES = setOf("kotlin.Result", "kotlin.ResultKt")

/** The `kotlin.Result` readers modeled beside `runCatching`. Every one is inline on a value class,
 *  so none has a JVM method the dispatcher could reach; a Result that is produced has to be read
 *  here too, or the call after `runCatching` fails instead of the call itself. */
internal val RESULT_ACCESSORS = setOf(
    "getOrNull", "getOrDefault", "getOrElse", "getOrThrow", "exceptionOrNull",
    "isSuccess", "isFailure", "fold", "recover", "onSuccess", "onFailure",
)

/**
 * Owners of the primitive-numeric arithmetic operators (`5 + 3`), computed as intrinsics — never a value-class
 * member, so the value-class operator probe skips them to keep hot arithmetic class-load-free.
 *
 * The resolver writes the SHORT name (`Int`, `Long`) on an operator callee, not the qualified one, so both spellings
 * are here: with only the qualified names that check never matched, and every `Int + Int` paid a class load attempt
 * (`invokeUnboxedValueClassMember`) before the arithmetic it is.
 */
internal val PRIMITIVE_NUMERIC_FQNS = setOf(
    "kotlin.Int", "kotlin.Long", "kotlin.Float", "kotlin.Double", "kotlin.Short", "kotlin.Byte",
    "kotlin.Char", "kotlin.UInt", "kotlin.ULong", "kotlin.UShort", "kotlin.UByte",
    "Int", "Long", "Float", "Double", "Short", "Byte", "Char", "UInt", "ULong", "UShort", "UByte",
)

internal val COMPONENT = Regex("component(\\d+)")

/** Common Kotlin type names → their JVM classes, for `is`/`catch` checks against reflectable values. */
internal val KOTLIN_TYPE_TO_JVM = mapOf(
    "kotlin.String" to "java.lang.String",
    "kotlin.CharSequence" to "java.lang.CharSequence",
    "kotlin.Int" to "java.lang.Integer",
    "kotlin.Long" to "java.lang.Long",
    "kotlin.Short" to "java.lang.Short",
    "kotlin.Byte" to "java.lang.Byte",
    "kotlin.Double" to "java.lang.Double",
    "kotlin.Float" to "java.lang.Float",
    "kotlin.Boolean" to "java.lang.Boolean",
    "kotlin.Char" to "java.lang.Character",
    "kotlin.Number" to "java.lang.Number",
    "kotlin.Any" to "java.lang.Object",
    "kotlin.Throwable" to "java.lang.Throwable",
    "kotlin.Exception" to "java.lang.Exception",
    "kotlin.RuntimeException" to "java.lang.RuntimeException",
    "kotlin.IllegalStateException" to "java.lang.IllegalStateException",
    "kotlin.IllegalArgumentException" to "java.lang.IllegalArgumentException",
    "kotlin.NullPointerException" to "java.lang.NullPointerException",
    "kotlin.collections.List" to "java.util.List",
    "kotlin.collections.Map" to "java.util.Map",
    "kotlin.collections.Set" to "java.util.Set",
)

/** The facades that declare the functions the interpreter models as intrinsics: the `@InlineOnly` scope
 *  functions (`repeat`/`let`/`run`/…) on `StandardKt`, the empty/blank predicates on the string
 *  (`StringsKt`) and collection (`CollectionsKt`) facades, and the coroutines `delay` on `DelayKt` (a
 *  suspend function with no reflectable synchronous form — modeled as an interruptible sleep under the
 *  coroutine [SuspendBridge]). */
internal val INLINE_INTRINSIC_FACADES = setOf(
    "kotlin.StandardKt", "kotlin.text.StringsKt", "kotlin.collections.CollectionsKt",
    "kotlin.io.ConsoleKt", // `print`/`println` are @InlineOnly: no JVM method, only an inlined System.out call
    "kotlin.collections.MapsKt", // MutableMap `+=`/`-=` (plusAssign/minusAssign) are @InlineOnly here
    // Arrays carry the SAME @InlineOnly HOFs (`find`/`sumOf`/`flatMapIndexed`/…) on their own facade; the
    // intrinsics dispatch by receiver shape ([forEachElement]/[elementListOrNull]), so an array receiver is
    // handled identically to a list. (NOT `SequencesKt`: a sequence can be lazy/infinite, and these
    // intrinsics force it eagerly — modeling that would need lazy-aware handling, so it's left to reflect.)
    "kotlin.collections.ArraysKt",
    // Comparator factories `compareBy`/`compareByDescending`/`thenBy`/`thenByDescending` (single-selector
    // forms) are @InlineOnly here — built into real `Comparator`s by the intrinsics.
    "kotlin.comparisons.ComparisonsKt",
    "kotlinx.coroutines.DelayKt",
    // The precondition family (`require`/`check`/`error`/`requireNotNull`/`checkNotNull`) — @InlineOnly
    // (they carry contracts), so no JVM method exists to reflect. `TODO` lives on `StandardKt` above.
    "kotlin.PreconditionsKt",
    // `kotlin.math.*` (sqrt/abs/pow/roundToInt/…) — @InlineOnly delegations to java.lang.Math.
    "kotlin.math.MathKt",
    // `Int/Long.floorDiv`/`mod`: @InlineOnly delegations to java.lang.Math.floorDiv/floorMod.
    "kotlin.NumbersKt",
    // `Set?.orEmpty()` lives on its own facade (String/List/Map/array `orEmpty` are on facades above).
    "kotlin.collections.SetsKt",
    // The `Char` classifier/converter family, and `Char.code` on its own facade.
    "kotlin.text.CharsKt", "kotlin.CharCodeKt",
    // `runCatching` and every `Result` reader. `Result` is a value class, so its accessors are inline
    // too and none of the family has a JVM method — see the `runCatching` intrinsic. The readers are
    // split across the extension facade and the class itself, so both are listed.
    "kotlin.ResultKt", "kotlin.Result",
)

/** `CharSequence` members served by `Interpreter.evalStringIntrinsic`. */
internal val STRING_INTRINSICS =
    setOf("substring", "toCharArray", "toDouble", "toFloat", "replaceFirstChar")

/** The named spellings of the arithmetic operators, which primitives carry no JVM method for. */
internal val NAMED_ARITHMETIC = setOf("plus", "minus", "times", "div", "rem")

/** `@InlineOnly` `Char` members modeled by [evalCharIntrinsic]. `code` is a PROPERTY at the source level but lowers to
 *  a zero-arg extension call, so it sits in the same table. */
internal val CHAR_INTRINSICS = setOf(
    "code", "isDigit", "isLetter", "isLetterOrDigit", "isWhitespace", "isUpperCase", "isLowerCase",
    "uppercaseChar", "lowercaseChar", "titlecaseChar", "uppercase", "lowercase", "digitToInt",
    "isDefined", "isISOControl",
)

/** Intrinsic names admitted whatever facade they resolved on (see the gate in `Interpreter.evalInlineIntrinsic`): they
 *  exist on receivers whose owner is not an `…Kt` facade at all. */
internal val NAME_KEYED_INTRINSICS: Set<String> =
    STRING_INTRINSICS + NAMED_ARITHMETIC + CHAR_INTRINSICS + setOf("minOrNull", "maxOrNull")

/** The `@InlineOnly` empty/blank predicates, dispatched by name in [evalEmptyBlankPredicate]. */
internal val EMPTY_BLANK_PREDICATES =
    setOf("isBlank", "isEmpty", "isNotBlank", "isNotEmpty", "isNullOrBlank", "isNullOrEmpty")

/** `kotlin.math` single-argument functions modeled over [java.lang.Math] (all compute in `Double`).
 *  `round` rounds ties toward POSITIVE INFINITY, which is `kotlin.math.round`'s contract — NOT
 *  [Math.rint], whose ties-to-even made `round(2.5)` answer 2.0. `Double.roundToInt/Long` (ties
 *  up) are handled separately. `abs`/`min`/`max` are type-preserving and also handled separately. */
internal val MATH_UNARY: Map<String, (Double) -> Double> = mapOf(
    "sqrt" to Math::sqrt, "cbrt" to Math::cbrt,
    "floor" to Math::floor, "ceil" to Math::ceil, "round" to { x -> Math.floor(x + 0.5) },
    "sin" to Math::sin, "cos" to Math::cos, "tan" to Math::tan,
    "asin" to Math::asin, "acos" to Math::acos, "atan" to Math::atan,
    "sinh" to Math::sinh, "cosh" to Math::cosh, "tanh" to Math::tanh,
    "exp" to Math::exp, "expm1" to Math::expm1,
    "ln" to Math::log, "log10" to Math::log10, "ln1p" to Math::log1p,
    "log2" to { x -> Math.log(x) / LN2 }, "sign" to Math::signum,
)

private val LN2 = Math.log(2.0)

/** `arrayOf`/`intArrayOf`/… vararg factories + `emptyArray` — compiler intrinsics with no JVM method,
 *  built by [arrayConstructionIntrinsic]. `arrayOfNulls` is handled separately (it takes a size). */
internal val ARRAY_OF_FUNCTIONS = setOf(
    "arrayOf", "emptyArray", "intArrayOf", "longArrayOf", "doubleArrayOf", "floatArrayOf",
    "shortArrayOf", "byteArrayOf", "charArrayOf", "booleanArrayOf",
)

/** `Array(size){init}` and the primitive `IntArray(size)[{init}]` factories (capitalized → lowered as
 *  constructor calls to `kotlin.Array`/`kotlin.IntArray`, which aren't real invocable constructors). */
internal val ARRAY_CONSTRUCTORS = setOf(
    "Array", "IntArray", "LongArray", "DoubleArray", "FloatArray",
    "ShortArray", "ByteArray", "CharArray", "BooleanArray",
)

/** `Collection.toTypedArray()` / `Iterable.toIntArray()` / … — return the elements as a List. */
internal val TO_ARRAY_FUNCTIONS = setOf(
    "toTypedArray", "toIntArray", "toLongArray", "toDoubleArray", "toFloatArray",
    "toShortArray", "toByteArray", "toCharArray", "toBooleanArray",
)
