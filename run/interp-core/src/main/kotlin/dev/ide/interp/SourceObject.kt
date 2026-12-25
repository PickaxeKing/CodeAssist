package dev.ide.interp

import dev.ide.lang.kotlin.interp.ResolvedClass

/**
 * A project-source instance the interpreter materializes from a [ResolvedClass] — source types aren't compiled
 * at preview/run time, so there is no bytecode to reflect. Properties live in [fields] (constructor `val`/`var`
 * params + body properties); [enumName]/[enumOrdinal] are set for an enum entry.
 *
 * `equals`/`hashCode`/`toString` honor data-class semantics so the value behaves the same whether compared by
 * the interpreter (`==` lowers to these) or by host code it is handed to. A non-data class keeps identity
 * semantics, and an enum entry prints its name.
 */
class SourceObject(val cls: ResolvedClass, val fields: MutableMap<String, Any?> = LinkedHashMap()) {
    var enumName: String? = null
    var enumOrdinal: Int = -1

    /** Invokes a member by `name` with `args` and returns the result — set by the interpreter at construction so
     *  the reflective dispatcher can wrap this object in a JVM interface [java.lang.reflect.Proxy] when it's
     *  passed to library code that expects the interface it implements (`object : Comparator` handed to
     *  `sortedWith`, `object : NestedScrollConnection` to `Modifier.nestedScroll`). Null until construction sets it. */
    @JvmField
    var proxyInvoker: ((String, List<Any?>) -> Any?)? = null

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SourceObject || other.cls.fqn != cls.fqn) return false
        // An enum ENTRY is identified by its class + name, not by the instance: the Compose preview re-creates
        // the interpreter across recompositions while a top-level `val` (JetNews's `post3`) keeps entries minted by
        // an earlier one, so `when (markup.type) { MarkupType.Link -> … }` compared two instances of the same
        // entry: by identity they differ, the `when` fell through to Unit, and the paragraph body vanished
        // ("kotlin.Unit cannot be cast to AnnotatedString$Range").
        if (enumName != null || other.enumName != null) return enumName != null && enumName == other.enumName
        if (!cls.isData) return false
        return cls.componentNames.all { fields[it] == other.fields[it] }
    }

    override fun hashCode(): Int = when {
        enumName != null -> cls.fqn.hashCode() * 31 + enumName.hashCode()
        !cls.isData -> System.identityHashCode(this)
        else -> cls.componentNames.fold(0) { acc, n -> acc * 31 + (fields[n]?.hashCode() ?: 0) }
    }

    override fun toString(): String = when {
        enumName != null -> enumName!!
        cls.isData -> "${cls.simpleName}(" + cls.componentNames.joinToString(", ") { "$it=${fields[it]}" } + ")"
        else -> "${cls.simpleName}@" + Integer.toHexString(System.identityHashCode(this))
    }
}
