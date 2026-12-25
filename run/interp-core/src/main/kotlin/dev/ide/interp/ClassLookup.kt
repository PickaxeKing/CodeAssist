package dev.ide.interp

// From a Kotlin class name to the JVM class: mapped names, nested names, and every class loader a preview can see.

/** Load [fqn] across the loaders that might hold the project/runtime libraries — [preferred] first (the
 *  project library [ClassLoader] when previewing on device, whose parent is the IDE app loader so it also
 *  resolves the bundled runtime), then the thread-context loader, the interpreter's own, and the system
 *  loader. [initialize] controls whether static initializers run (needed before reading an `INSTANCE`/
 *  `Companion` field). Null if none can load it. */
internal fun loadClassAcross(fqn: String, initialize: Boolean, preferred: ClassLoader? = null): Class<*>? {
    // A project-specific loader keeps the uncached path: its classes must not be pinned by a process-wide cache.
    if (preferred != null && preferred !== OWN_LOADER) return loadClassAcrossUncached(fqn, initialize, preferred)
    val cache = classLookups(Thread.currentThread().contextClassLoader).let { if (initialize) it.initialized else it.plain }
    val hit = cache[fqn]
    if (hit != null && (hit.cls != null || System.nanoTime() - hit.at < CLASS_MISS_TTL_NANOS)) return hit.cls
    return loadClassAcrossUncached(fqn, initialize, preferred).also { cache[fqn] = ClassLookup(it, System.nanoTime()) }
}

/**
 * Remembered [loadClassAcross] answers for the host loader chain. The interpreter asks for the same names on
 * every pass, and a name that does not load costs one `ClassNotFoundException` (a filled-in stack trace) per
 * loader per candidate: measured at about half of all allocation while a preview recomposes. A hit is kept for
 * good (a loaded class is stable); a MISS only for [CLASS_MISS_TTL_NANOS], because a class can become loadable
 * later (the project's dependencies still attaching), so a miss is re-asked at most once per interval.
 */
private class ClassLookup(val cls: Class<*>?, val at: Long)

private class ClassLookups {
    val plain = java.util.concurrent.ConcurrentHashMap<String, ClassLookup>()
    val initialized = java.util.concurrent.ConcurrentHashMap<String, ClassLookup>()
}

/** Per context loader (it is one of the loaders tried, so it is part of the answer). In the hosts that loader
 *  lives as long as the process; the cached classes keep it reachable, which is fine for exactly that reason. */
private val lookupsByContext = java.util.WeakHashMap<ClassLoader, ClassLookups>()

private val lookupsNoContext = ClassLookups()

private val OWN_LOADER: ClassLoader? = ReflectiveDispatcher::class.java.classLoader

private const val CLASS_MISS_TTL_NANOS = 2_000_000_000L

private fun classLookups(context: ClassLoader?): ClassLookups =
    if (context == null) lookupsNoContext
    else synchronized(lookupsByContext) { lookupsByContext.getOrPut(context) { ClassLookups() } }

private fun loadClassAcrossUncached(fqn: String, initialize: Boolean, preferred: ClassLoader?): Class<*>? {
    val loaders = listOfNotNull(
        preferred,
        Thread.currentThread().contextClassLoader,
        ReflectiveDispatcher::class.java.classLoader,
        ClassLoader.getSystemClassLoader(),
    ).distinct()
    // A dotted FQN can name a NESTED class: the resolver collapses `Build.VERSION` into the single reference
    // `android.os.Build.VERSION`, but the JVM binary name is `android.os.Build$VERSION` (`$`, not `.`, at a
    // class-nesting boundary). Try the plain name first, then variants with trailing class-boundary dots
    // rewritten to `$`, so a nested static holder (`Build.VERSION.SDK_INT`) resolves the same on device as off.
    for (candidate in nestedNameCandidates(fqn)) {
        loaders.firstNotNullOfOrNull { l -> runCatching { Class.forName(candidate, initialize, l) }.getOrNull() }
            ?.let { return it }
    }
    return null
}

/** [fqn] itself, then variants with each trailing `.` whose preceding segment is a class name (starts
 *  UPPER-case; package segments are lower-case) rewritten to `$`, cumulatively right-to-left — so
 *  `a.b.Outer.Inner` yields `a.b.Outer.Inner`, `a.b.Outer$Inner`. Stops at the first package segment, so a
 *  plain top-level FQN (`java.util.ArrayList`) adds no extra candidates. */
private fun nestedNameCandidates(fqn: String): List<String> {
    val dots = fqn.indices.filter { fqn[it] == '.' }
    if (dots.isEmpty()) return listOf(fqn)
    val out = ArrayList<String>(4).apply { add(fqn) }
    val chars = fqn.toCharArray()
    for (i in dots.indices.reversed()) {
        val pos = dots[i]
        val segStart = if (i == 0) 0 else dots[i - 1] + 1
        if (segStart < pos && chars[segStart].isUpperCase()) {
            chars[pos] = '$'
            out.add(String(chars))
        } else break
    }
    return out
}

/** Map a Kotlin classifier FQN to its JVM class for reflection; `…Kt` facades are already JVM names. */
/**
 * The JVM class name for a Kotlin type name. A mapped type (`kotlin.collections.MutableList`) becomes its
 * `java.util` counterpart; anything else is passed through.
 *
 * A SIMPLE name is also resolved against the same table under the two packages Kotlin's default imports
 * cover. The lowering can hand over a bare `MutableList` — the receiver type of `buildList { add(x) }` /
 * `mutableListOf(1).apply { add(2) }` comes from a generic signature, where it has no package — and that
 * reached the loader verbatim as "cannot load class `MutableList`".
 */
internal fun jvmName(fqn: String): String {
    KOTLIN_TO_JVM[fqn]?.let { return it }
    if ('.' in fqn) return fqn
    return KOTLIN_TO_JVM["kotlin.collections.$fqn"] ?: KOTLIN_TO_JVM["kotlin.$fqn"] ?: fqn
}

// The common Kotlin↔JVM mapped types (enough for constructors/operators on mapped classes).
private val KOTLIN_TO_JVM = mapOf(
    "kotlin.String" to "java.lang.String",
    "kotlin.CharSequence" to "java.lang.CharSequence",
    "kotlin.Any" to "java.lang.Object",
    "kotlin.Throwable" to "java.lang.Throwable",
    "kotlin.Comparable" to "java.lang.Comparable",
    "kotlin.Number" to "java.lang.Number",
    "kotlin.collections.List" to "java.util.List",
    "kotlin.collections.MutableList" to "java.util.ArrayList",
    "kotlin.collections.Map" to "java.util.Map",
    "kotlin.collections.MutableMap" to "java.util.LinkedHashMap",
    "kotlin.collections.Set" to "java.util.Set",
    // The concrete-collection typealiases (`kotlin/collections/TypeAliases.kt`) → their java.util impls,
    // so a `HashMap<K,V>()` / `ArrayList<T>()` constructor call loads a real class instead of the aliasFQN.
    "kotlin.collections.ArrayList" to "java.util.ArrayList",
    "kotlin.collections.HashMap" to "java.util.HashMap",
    "kotlin.collections.LinkedHashMap" to "java.util.LinkedHashMap",
    "kotlin.collections.HashSet" to "java.util.HashSet",
    "kotlin.collections.LinkedHashSet" to "java.util.LinkedHashSet",
    "kotlin.text.StringBuilder" to "java.lang.StringBuilder",
    // Common exception aliases (Kotlin declares these as typealiases to the java.lang types), so a
    // `throw IllegalArgumentException(...)` constructs the real JVM exception.
    "kotlin.Exception" to "java.lang.Exception",
    "kotlin.RuntimeException" to "java.lang.RuntimeException",
    "kotlin.Error" to "java.lang.Error",
    "kotlin.IllegalArgumentException" to "java.lang.IllegalArgumentException",
    "kotlin.IllegalStateException" to "java.lang.IllegalStateException",
    "kotlin.IndexOutOfBoundsException" to "java.lang.IndexOutOfBoundsException",
    "kotlin.UnsupportedOperationException" to "java.lang.UnsupportedOperationException",
    "kotlin.NullPointerException" to "java.lang.NullPointerException",
    "kotlin.NumberFormatException" to "java.lang.NumberFormatException",
    "kotlin.ArithmeticException" to "java.lang.ArithmeticException",
    "kotlin.ClassCastException" to "java.lang.ClassCastException",
    "kotlin.NoSuchElementException" to "java.util.NoSuchElementException",
)
