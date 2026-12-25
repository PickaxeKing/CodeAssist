package dev.ide.interp

// The `@InlineOnly` standard-library members the interpreter computes itself, as far as they need only the values:
// the ones that take a lambda or evaluate an argument stay in [Interpreter].

/** The zero element a size-only primitive-array constructor fills with (`IntArray(3)` → three `0`s). */
internal fun primitiveArrayZero(ctor: String): Any = when (ctor) {
    "LongArray" -> 0L
    "DoubleArray" -> 0.0
    "FloatArray" -> 0f
    "ShortArray" -> 0.toShort()
    "ByteArray" -> 0.toByte()
    "CharArray" -> '\u0000'
    "BooleanArray" -> false
    else -> 0 // IntArray
}

/** Any array-like value (List/Collection, real Java array of objects or primitives) flattened to a List;
 *  a single non-collection value becomes a one-element list, null an empty one. */
internal fun toElementList(v: Any?): List<Any?> = when (v) {
    null -> emptyList()
    is List<*> -> v
    is Collection<*> -> v.toList()
    is Array<*> -> v.toList()
    is IntArray -> v.toList()
    is LongArray -> v.toList()
    is DoubleArray -> v.toList()
    is FloatArray -> v.toList()
    is ShortArray -> v.toList()
    is ByteArray -> v.toList()
    is CharArray -> v.toList()
    is BooleanArray -> v.toList()
    else -> listOf(v)
}

/** Iterate any `forEach`-able receiver (collection / sequence / object or primitive array / map entries) —
 *  the element supply for the `forEach`/`forEachIndexed` intrinsics. */
internal fun forEachElement(recv: Any?, block: (Any?) -> Unit) {
    when (recv) {
        null -> {}
        is Iterable<*> -> recv.forEach(block)
        is Sequence<*> -> recv.forEach(block)
        is Map<*, *> -> recv.entries.forEach(block)
        is Array<*> -> recv.forEach(block)
        is CharSequence -> recv.forEach { block(it) } // `String`/CharSequence iterate their Chars
        is IntArray -> recv.forEach { block(it) }
        is LongArray -> recv.forEach { block(it) }
        is DoubleArray -> recv.forEach { block(it) }
        is FloatArray -> recv.forEach { block(it) }
        is ShortArray -> recv.forEach { block(it) }
        is ByteArray -> recv.forEach { block(it) }
        is CharArray -> recv.forEach { block(it) }
        is BooleanArray -> recv.forEach { block(it) }
        else -> throw InterpreterException("`forEach` receiver is not iterable (${recv::class.simpleName})")
    }
}

/** The elements of an iterable-like receiver (Iterable/Sequence/Map-entries/Array/primitive array/CharSequence)
 *  as a List, or null when [recv] isn't one — so an aggregate intrinsic (`sumOf`/`maxOf`/…) that can't handle
 *  the receiver falls through to reflection rather than guessing. Mirrors [forEachElement]'s element supply. */
internal fun elementListOrNull(recv: Any?): List<Any?>? {
    if (recv == null) return null
    return when (recv) {
        is Iterable<*>, is Sequence<*>, is Map<*, *>, is CharSequence,
        is Array<*>, is IntArray, is LongArray, is DoubleArray, is FloatArray,
        is ShortArray, is ByteArray, is CharArray, is BooleanArray -> {
            val out = ArrayList<Any?>(); forEachElement(recv) { out.add(it) }; out
        }
        else -> null
    }
}

/** In-place `plusAssign`/`minusAssign` on a mutable collection/map — the @InlineOnly `+=`/`-=` operators inline
 *  to add/remove/put, so they're applied here by the runtime shape of [value]: a Collection/Iterable/Array/
 *  Sequence adds/removes ALL its elements (a map key set for `-=`), anything else is a single element (a `Pair`
 *  or a whole `Map` for a map's `+=`, a key for its `-=`). */
@Suppress("UNCHECKED_CAST")
internal fun collectionAssignOp(op: String, recv: Any?, value: Any?) {
    val plus = op == "plusAssign"
    when (recv) {
        is MutableMap<*, *> -> {
            val m = recv as MutableMap<Any?, Any?>
            if (plus) when (value) {
                is Map<*, *> -> m.putAll(value as Map<Any?, Any?>)
                is Pair<*, *> -> m[value.first] = value.second
                is Iterable<*> -> value.forEach {
                    (it as? Pair<*, *>)?.let { p ->
                        m[p.first] = p.second
                    }
                }

                is Array<*> -> value.forEach {
                    (it as? Pair<*, *>)?.let { p ->
                        m[p.first] = p.second
                    }
                }

                is Sequence<*> -> value.forEach {
                    (it as? Pair<*, *>)?.let { p ->
                        m[p.first] = p.second
                    }
                }

                else -> throw InterpreterException("`+=` on a Map needs a Pair/Map, got ${value?.javaClass?.name}")
            } else when (value) { // minusAssign removes by key(s)
                is Iterable<*> -> value.forEach { m.remove(it) }
                is Array<*> -> value.forEach { m.remove(it) }
                is Sequence<*> -> value.forEach { m.remove(it) }
                else -> m.remove(value)
            }
        }

        is MutableCollection<*> -> {
            val c = recv as MutableCollection<Any?>
            val elements: Collection<Any?>? = when (value) {
                is Collection<*> -> value
                is Iterable<*> -> value.toList()
                is Array<*> -> value.toList()
                is Sequence<*> -> value.toList()
                else -> null
            }
            if (plus) {
                if (elements != null) c.addAll(elements) else c.add(value)
            } else {
                if (elements != null) c.removeAll(elements.toSet()) else c.remove(value)
            }
        }

        else -> throw InterpreterException("`${if (plus) "+=" else "-="}` on a non-mutable collection ${recv?.javaClass?.name}")
    }
}

/** java.lang.String.format for the @InlineOnly `format` intrinsics: an optional leading Locale in [argv]
 *  selects the locale-aware overload; otherwise the args are the format arguments. */
internal fun doStringFormat(fmt: String, argv: List<Any?>): Handled {
    val loc = argv.firstOrNull() as? java.util.Locale
    val fa = (if (loc != null) argv.drop(1) else argv).toTypedArray()
    return Handled(if (loc != null) String.format(loc, fmt, *fa) else String.format(fmt, *fa))
}

/** Compute an `@InlineOnly` empty/blank predicate (`isNotBlank`/`isNotEmpty`/`isNullOrBlank`/
 *  `isNullOrEmpty`) on the evaluated [recv]; returns null when [recv]'s runtime type doesn't match any
 *  overload (so the honest dispatch boundary still fires rather than a wrong answer). */
internal fun evalEmptyBlankPredicate(name: String, recv: Any?): Handled? = when (name) {
    "isNullOrBlank" -> Handled((recv as? CharSequence).isNullOrBlank())
    "isNullOrEmpty" -> when (recv) {
        null -> Handled(true)
        is CharSequence -> Handled(recv.isEmpty())
        is Collection<*> -> Handled(recv.isEmpty())
        is Map<*, *> -> Handled(recv.isEmpty())
        else -> null
    }

    "isNotBlank" -> (recv as? CharSequence)?.let { Handled(it.isNotBlank()) }
    "isNotEmpty" -> when (recv) {
        is CharSequence -> Handled(recv.isNotEmpty())
        is Collection<*> -> Handled(recv.isNotEmpty())
        is Map<*, *> -> Handled(recv.isNotEmpty())
        else -> null
    }

    "isBlank" -> (recv as? CharSequence)?.let { Handled(it.isBlank()) }
    "isEmpty" -> when (recv) {
        is CharSequence -> Handled(recv.isEmpty())
        is Collection<*> -> Handled(recv.isEmpty())
        is Map<*, *> -> Handled(recv.isEmpty())
        else -> null
    }

    else -> null
}

/** An `@InlineOnly` extension PROPERTY computed directly on its receiver. Null for anything not modeled,
 *  so the reflective facade read (and then the honest boundary) still runs. Type-preserving, as Kotlin is:
 *  `Int.sign` is an `Int`, `Double.sign` a `Double`. */
internal fun inlineExtensionProperty(name: String, receiver: Any?): Handled? = when (name) {
    "code" -> (receiver as? Char)?.let { Handled(it.code) }
    "sign" -> when (receiver) {
        is Int -> Handled(if (receiver > 0) 1 else if (receiver < 0) -1 else 0)
        is Long -> Handled(if (receiver > 0L) 1 else if (receiver < 0L) -1 else 0)
        is Float -> Handled(Math.signum(receiver))
        is Double -> Handled(Math.signum(receiver))
        else -> null
    }
    "absoluteValue" -> when (receiver) {
        is Int -> Handled(Math.abs(receiver))
        is Long -> Handled(Math.abs(receiver))
        is Float -> Handled(Math.abs(receiver))
        is Double -> Handled(Math.abs(receiver))
        else -> null
    }
    "lastIndex" -> when (receiver) {
        is CharSequence -> Handled(receiver.length - 1)
        is List<*> -> Handled(receiver.size - 1)
        else -> null
    }
    "indices" -> when (receiver) {
        is CharSequence -> Handled(receiver.indices)
        is Collection<*> -> Handled(0 until receiver.size)
        else -> null
    }
    else -> null
}

/** An `@InlineOnly` `Char` classifier/converter on [c]. Null for a name this doesn't model, so the honest
 *  dispatch boundary still fires. `code`/`digitToInt` return Int; the classifiers return Boolean; the
 *  case converters return Char. */
internal fun evalCharIntrinsic(name: String, c: Char): Handled? = when (name) {
    "code" -> Handled(c.code)
    "isDigit" -> Handled(c.isDigit())
    "isLetter" -> Handled(c.isLetter())
    "isLetterOrDigit" -> Handled(c.isLetterOrDigit())
    "isWhitespace" -> Handled(c.isWhitespace())
    "isUpperCase" -> Handled(c.isUpperCase())
    "isLowerCase" -> Handled(c.isLowerCase())
    "uppercaseChar" -> Handled(c.uppercaseChar())
    "lowercaseChar" -> Handled(c.lowercaseChar())
    "titlecaseChar" -> Handled(c.titlecaseChar())
    "uppercase" -> Handled(c.uppercase())
    "lowercase" -> Handled(c.lowercase())
    "digitToInt" -> Handled(c.digitToInt())
    "isDefined" -> Handled(c.isDefined())
    "isISOControl" -> Handled(c.isISOControl())
    else -> null
}
