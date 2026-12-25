package dev.ide.interp

import dev.ide.lang.kotlin.interp.RNode

// Kotlin's operators on boxed values: the arithmetic, comparisons and conversions that are compiler intrinsics on
// primitives, so there is no JVM method the dispatcher could reflect into. Values in, a value out; nothing here
// knows about an interpreter instance.

internal const val OP_OTHER = 0
internal const val OP_PLUS = 1
internal const val OP_MINUS = 2
internal const val OP_TIMES = 3
internal const val OP_DIV = 4
internal const val OP_REM = 5
internal const val OP_LT = 6
internal const val OP_LE = 7
internal const val OP_GT = 8
internal const val OP_GE = 9
internal const val OP_EQ = 10
internal const val OP_NE = 11

internal val ARITHMETIC = setOf("plus", "minus", "times", "div", "rem")
internal val COMPARISON = setOf("lt", "le", "gt", "ge")
internal val BITWISE = setOf("and", "or", "xor", "shl", "shr", "ushr")

@Suppress("UNCHECKED_CAST")
internal fun compare(op: String, a: Any?, b: Any?): Boolean {
    val c = when {
        a is Number && b is Number -> a.toDouble().compareTo(b.toDouble())
        a is Comparable<*> && b != null -> (a as Comparable<Any?>).compareTo(b)
        else -> throw InterpreterException("cannot compare $a and $b")
    }
    return when (op) {
        "lt" -> c < 0; "le" -> c <= 0; "gt" -> c > 0; "ge" -> c >= 0
        else -> throw InterpreterException("unknown comparison `$op`")
    }
}

/** [call]'s operator as a number, from the cache on the node (see [RNode.Call.operatorCode]). */
internal fun operatorCode(call: RNode.Call, op: String): Int {
    var code = call.operatorCode
    if (code < 0) {
        code = when (op) {
            "plus" -> OP_PLUS; "minus" -> OP_MINUS; "times" -> OP_TIMES; "div" -> OP_DIV; "rem" -> OP_REM
            "lt" -> OP_LT; "le" -> OP_LE; "gt" -> OP_GT; "ge" -> OP_GE
            "eq" -> OP_EQ; "ne" -> OP_NE
            else -> OP_OTHER
        }
        call.operatorCode = code
    }
    return code
}

/**
 * `left <op> right` for the operand pairs where Kotlin's answer is plain arithmetic, or null to leave it to the
 * general path. Mixed Int/Long widens to Long and any Double widens to Double, as in Kotlin; `==` and `!=` are
 * only taken for two Ints or two Longs (a Double's boxed `equals` and Int-vs-Long are the general path's call).
 * Division by zero throws here exactly as it did through `applyI`/`applyL`.
 */
internal fun numericOperator(code: Int, a: Any?, b: Any?): Any? {
    if (a is Int && b is Int) return when (code) {
        OP_PLUS -> a + b; OP_MINUS -> a - b; OP_TIMES -> a * b; OP_DIV -> a / b; OP_REM -> a % b
        OP_LT -> a < b; OP_LE -> a <= b; OP_GT -> a > b; OP_GE -> a >= b
        OP_EQ -> a == b; OP_NE -> a != b
        else -> null
    }
    if ((a is Long || a is Int) && (b is Long || b is Int)) {
        val x = (a as Number).toLong()
        val y = (b as Number).toLong()
        return when (code) {
            OP_PLUS -> x + y; OP_MINUS -> x - y; OP_TIMES -> x * y; OP_DIV -> x / y; OP_REM -> x % y
            OP_LT -> x < y; OP_LE -> x <= y; OP_GT -> x > y; OP_GE -> x >= y
            OP_EQ -> if (a is Long && b is Long) x == y else null
            OP_NE -> if (a is Long && b is Long) x != y else null
            else -> null
        }
    }
    if (a is Double && b is Double) return when (code) {
        OP_PLUS -> a + b; OP_MINUS -> a - b; OP_TIMES -> a * b; OP_DIV -> a / b; OP_REM -> a % b
        OP_LT -> a < b; OP_LE -> a <= b; OP_GT -> a > b; OP_GE -> a >= b
        else -> null
    }
    return null
}

internal fun arithmetic(op: String, a: Any?, b: Any?): Any {
    if (a !is Number || b !is Number) throw InterpreterException("non-numeric operands for `$op`: $a, $b")
    return when {
        // Kotlin numeric promotion: Double > Float > Long > Int. Float MUST precede Long/Int — without its
        // case `0.82f * 100` fell to `applyI(0, 100)` = 0 (wrong value AND an Int, not a Float).
        a is Double || b is Double -> applyD(op, a.toDouble(), b.toDouble())
        a is Float || b is Float -> applyF(op, a.toFloat(), b.toFloat())
        a is Long || b is Long -> applyL(op, a.toLong(), b.toLong())
        else -> applyI(op, a.toInt(), b.toInt())
    }
}

internal fun applyI(op: String, x: Int, y: Int): Int = when (op) {
    "plus" -> x + y; "minus" -> x - y; "times" -> x * y; "div" -> x / y; "rem" -> x % y
    else -> throw InterpreterException("unknown operator `$op`")
}

internal fun applyL(op: String, x: Long, y: Long): Long = when (op) {
    "plus" -> x + y; "minus" -> x - y; "times" -> x * y; "div" -> x / y; "rem" -> x % y
    else -> throw InterpreterException("unknown operator `$op`")
}

internal fun applyD(op: String, x: Double, y: Double): Double = when (op) {
    "plus" -> x + y; "minus" -> x - y; "times" -> x * y; "div" -> x / y; "rem" -> x % y
    else -> throw InterpreterException("unknown operator `$op`")
}

internal fun applyF(op: String, x: Float, y: Float): Float = when (op) {
    "plus" -> x + y; "minus" -> x - y; "times" -> x * y; "div" -> x / y; "rem" -> x % y
    else -> throw InterpreterException("unknown operator `$op`")
}

/** `a.plus(b)`-style named arithmetic on two numbers, in Kotlin's result type (the wider operand's).
 *  Null when either side isn't a number, so a user-defined `plus` still dispatches normally. */
internal fun numericNamedOperator(name: String, left: Any?, right: Any?): Handled? {
    if (left !is Number || right !is Number) return null
    // [arithmetic] is keyed by the operator's Kotlin NAME, which is exactly what these calls carry.
    return Handled(arithmetic(name, left, right))
}

/** Kotlin's bitwise infix operators (`and`/`or`/`xor`/`shl`/`shr`/`ushr`) — intrinsics on `Int`/`Long` with
 *  no invocable JVM method. Shifts keep the receiver's width and take an `Int` count; and/or/xor widen to
 *  `Long` if either operand is `Long`, else operate as `Int` (Byte/Short promote to Int, as in Kotlin). */
internal fun bitwiseBinary(op: String, a: Number, b: Number): Any = when (op) {
    "shl" -> if (a is Long) a shl b.toInt() else a.toInt() shl b.toInt()
    "shr" -> if (a is Long) a shr b.toInt() else a.toInt() shr b.toInt()
    "ushr" -> if (a is Long) a ushr b.toInt() else a.toInt() ushr b.toInt()
    "and" -> if (a is Long || b is Long) a.toLong() and b.toLong() else a.toInt() and b.toInt()
    "or" -> if (a is Long || b is Long) a.toLong() or b.toLong() else a.toInt() or b.toInt()
    "xor" -> if (a is Long || b is Long) a.toLong() xor b.toLong() else a.toInt() xor b.toInt()
    else -> throw InterpreterException("unknown bitwise operator `$op`")
}

/** `x.inv()` — bitwise complement, keeping the receiver's width (`Long` stays `Long`, else `Int`). */
internal fun bitwiseInv(a: Number): Any = if (a is Long) a.inv() else a.toInt().inv()

/** Kotlin's numeric-conversion members (`toInt`/`toFloat`/…). The boxed JVM type (`java.lang.Float`) has no
 *  such method — they're intrinsics on the primitive — so the reflective dispatcher can't find them; compute
 *  them here. Null when [name] isn't a conversion. */
internal fun numericConversion(n: Number, name: String): Handled? = when (name) {
    "toInt" -> Handled(n.toInt())
    "toLong" -> Handled(n.toLong())
    "toFloat" -> Handled(n.toFloat())
    "toDouble" -> Handled(n.toDouble())
    "toByte" -> Handled(n.toByte())
    "toShort" -> Handled(n.toShort())
    "toChar" -> Handled(n.toInt().toChar())
    else -> null
}

/** `floorDiv`/`mod` over the integral and floating operand pairs Kotlin declares (integral results widen to
 *  `Long` when either side is a `Long`; `mod` on `Float`/`Double` is the floored remainder). Null when the
 *  operands aren't a declared pair, so the honest dispatch boundary still fires. */
internal fun evalFloorDivMod(name: String, recv: Any?, other: Any?): Handled? {
    fun integral(v: Any?): Long? = when (v) { is Int -> v.toLong(); is Long -> v; is Short -> v.toLong(); is Byte -> v.toLong(); else -> null }
    val a = integral(recv)
    val b = integral(other)
    if (a != null && b != null) {
        val wide = recv is Long || other is Long
        val r = if (name == "floorDiv") Math.floorDiv(a, b) else Math.floorMod(a, b)
        return Handled(if (wide) r else r.toInt())
    }
    if (name == "mod") {
        if (recv is Double && (other is Double || other is Float)) {
            val o = (other as Number).toDouble(); return Handled(((recv % o) + o) % o)
        }
        if (recv is Float && other is Float) return Handled(((recv % other) + other) % other)
        if (recv is Float && other is Double) return Handled(((recv.toDouble() % other) + other) % other)
    }
    return null
}

/** Natural (`compareTo`) ordering with the stdlib's null-handling (`null` sorts first), for the comparator
 *  factories (`compareBy`/`compareByDescending`/…) — mirrors `kotlin.comparisons.compareValues`. */
internal fun naturalCompare(a: Any?, b: Any?): Int {
    if (a === b) return 0
    if (a == null) return -1
    if (b == null) return 1
    @Suppress("UNCHECKED_CAST")
    return (a as Comparable<Any?>).compareTo(b)
}

/** Sum boxed numbers preserving Kotlin's result type: Double if any is floating, else Long if any is Long,
 *  else Int — so `sumOf { intSelector }` yields an Int, matching the compiled program. */
internal fun numericSum(values: List<Any?>): Any {
    val nums = values.map { it as? Number ?: 0 }
    return when {
        nums.any { it is Double || it is Float } -> nums.sumOf { it.toDouble() }
        nums.any { it is Long } -> nums.sumOf { it.toLong() }
        else -> nums.sumOf { it.toInt() }
    }
}

/** The max (or min) of [values] by natural ordering — for `maxOf`/`minOf`'s selected Comparable results. */
@Suppress("UNCHECKED_CAST")
internal fun reduceByComparison(values: List<Any?>, wantMax: Boolean): Any? =
    values.reduce { a, b ->
        val cmp = (a as Comparable<Any?>).compareTo(b)
        if ((wantMax && cmp >= 0) || (!wantMax && cmp <= 0)) a else b
    }
