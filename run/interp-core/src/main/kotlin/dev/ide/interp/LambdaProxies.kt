package dev.ide.interp

import java.lang.reflect.Modifier

// An interpreted lambda or object seen from the JVM as the functional interface it stands for.

/** The single abstract (non-static, non-default) method of a functional interface: `invoke` for a Kotlin
 *  function type, the declared name for a `fun interface`/Java SAM (`MeasurePolicy.measure`, `Runnable.run`).
 *  Null when [iface] declares no such method (not a functional interface). */
fun samMethod(iface: Class<*>): java.lang.reflect.Method? = iface.methods.firstOrNull {
    Modifier.isAbstract(it.modifiers) && !it.isDefault && !Modifier.isStatic(it.modifiers)
}

/**
 * The [java.lang.reflect.InvocationHandler] of a proxy standing for an interpreted lambda. It names the [lambda]
 * so two proxies of the SAME lambda can recognise each other (see [lambdaProxyEquals]).
 */
class LambdaProxyHandler(
    val lambda: InterpretedLambda,
    private val body: (proxy: Any, method: java.lang.reflect.Method, args: Array<out Any?>?) -> Any?,
) : java.lang.reflect.InvocationHandler {
    override fun invoke(proxy: Any, method: java.lang.reflect.Method, args: Array<out Any?>?): Any? = body(proxy, method, args)
}

/**
 * `equals` for a lambda proxy: itself, or another proxy of the same interpreted [lambda]. The second half is what
 * Kotlin's own SAM wrappers do, and what `addListener(l)` / `removeListener(l)` needs: each call wraps `l` in a
 * fresh proxy, and a list-backed registry finds the first only through `equals`. (Comparing the argument to the
 * raw lambda, as this once did, is never true: the argument is always a proxy.)
 */
fun lambdaProxyEquals(proxy: Any, lambda: InterpretedLambda, other: Any?): Boolean {
    if (other === proxy) return true
    if (other == null || !java.lang.reflect.Proxy.isProxyClass(other.javaClass)) return false
    return (java.lang.reflect.Proxy.getInvocationHandler(other) as? LambdaProxyHandler)?.lambda === lambda
}

/** The method NAMES an interpreted [obj] provides (its own class's members) — the set a [ClassProxyFactory]
 *  overrides in the generated subclass; a name absent here keeps the real superclass method. */
internal fun overriddenMethodNames(obj: SourceObject): Set<String> =
    obj.cls.methods.keys.mapTo(HashSet()) { it.substringBeforeLast('/') }
