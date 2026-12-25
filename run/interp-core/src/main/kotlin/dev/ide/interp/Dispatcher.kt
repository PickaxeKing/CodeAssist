package dev.ide.interp

import dev.ide.lang.kotlin.interp.DispatchKind
import dev.ide.lang.kotlin.interp.RNode
import dev.ide.lang.kotlin.interp.ResolvedCallable
import dev.ide.lang.kotlin.symbols.KotlinType
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * The seam between the [Interpreter] (which owns control flow, intrinsics, and source-function calls) and
 * the host's way of invoking everything else — precompiled library/member/constructor calls. The
 * interpreter evaluates the receiver and arguments, then hands the call here.
 *
 * This is also where the Compose bridge plugs in: `interp-compose` provides a dispatcher that threads a real
 * `Composer` into `@Composable` calls and falls back to [ReflectiveDispatcher] for the rest.
 */
interface Dispatcher {
    /** Invoke a non-source callee. [receiver] is the evaluated dispatch/extension receiver (null for
     *  top-level/static/constructor); [args] are evaluated, in source order. */
    fun dispatch(call: RNode.Call, receiver: Any?, args: List<Any?>): Any?

    /** Read a property whose getter is `@Composable` — its JVM getter takes a `Composer` (e.g.
     *  `MaterialTheme.colorScheme` → `getColorScheme(Composer, int)`), so the interpreter can't invoke it with
     *  plain reflection. Returns the value boxed in [ComposablePropertyValue], or null when [receiver]'s
     *  [propertyName] getter isn't a composable getter (then the interpreter reads it plainly / reports the
     *  honest boundary). The default reflective dispatcher has no `Composer` to thread, so it returns null. */
    fun readComposableProperty(receiver: Any, propertyName: String): ComposablePropertyValue? = null

    /** Whether [propertyName] on [receiver] IS a `@Composable` property (its JVM getter takes a `Composer`),
     *  asked when [readComposableProperty] declined — which it also does when there is no live composer to
     *  thread. The two cases need different messages: a property that doesn't exist, versus one that exists
     *  and cannot be read HERE because this code is running outside the composition. Default false (the
     *  reflective dispatcher knows nothing about `@Composable`). */
    fun isComposableProperty(receiver: Any, propertyName: String): Boolean = false

    /** A preview-specific value for an extension-property read the real facade getter cannot serve on an
     *  interpreted [receiver] — an interpreted class extending a library type (a `SourceObject`) whose
     *  extension the getter can't accept, most notably `androidx.lifecycle` `viewModelScope` (its real getter
     *  builds a `Dispatchers.Main` scope, unavailable in a headless preview). Returns the value boxed in
     *  [ExtensionPropertyValue], or null to read it normally (reflection). Default: null (no override); only
     *  the Compose preview dispatcher supplies one. */
    fun readExtensionPropertyOverride(receiver: Any, ownerFqn: String, name: String): ExtensionPropertyValue? = null

    /** Invoke a value-class MEMBER (a property getter `Size.getWidth`, an operator `Size.div`, any member) whose
     *  [receiver] is the UNBOXED underlying the interpreter holds (a `Long` for `Size`/`Color`/`Offset`, a
     *  `Float` for `Dp`) and whose owner the resolver named ([ownerFqn]). Such a member compiles to a static
     *  `name-<hash>` impl on the value class taking the underlying first, so it can't be reflected as an instance
     *  method on the raw `Long`/`Float`. Returns [NotValueClassMember] when [ownerFqn] isn't a loadable inline
     *  value class (the caller keeps its numeric/reflective path). The default (non-reflective) dispatcher can't
     *  load classes, so it never matches. */
    fun invokeUnboxedValueClassMember(ownerFqn: String?, name: String, receiver: Any, args: List<Any?>): Any? = NotValueClassMember
}

/** The result of a [Dispatcher.readComposableProperty] — a box so a legitimately-`null` property value is
 *  distinguishable from "not a composable getter" (null box). */
class ComposablePropertyValue(val value: Any?)

/** The result of a [Dispatcher.readExtensionPropertyOverride] — a box so a legitimately-`null` override value
 *  is distinguishable from "no override" (null box). */
class ExtensionPropertyValue(val value: Any?)

/** Sentinel returned by [Dispatcher.invokeUnboxedValueClassMember] when the receiver is NOT an unboxed inline
 *  value class of the named owner, so the caller keeps its existing path (numeric arithmetic / reflective
 *  getter). Distinct from a matched member's legitimately-`null` result. */
object NotValueClassMember

/**
 * The default dispatcher: plain JVM reflection. Instance/member calls reflect on the receiver's **runtime
 * class** (so no precise static owner is needed); top-level/extension calls reflect a static method on the
 * resolved `…Kt` facade (the extension receiver is prepended as the first argument); constructors reflect
 * the resolved type. Anything it can't map throws [InterpreterException] — the honest boundary.
 */
class ReflectiveDispatcher(
    private val loader: ClassLoader = ReflectiveDispatcher::class.java.classLoader,
    /** Host strategy for proxying interpreted lambdas (the Compose bridge threads a Composer); null = plain. */
    private val lambdaProxies: LambdaProxyStrategy? = null,
    /** Host strategy for running an interpreted `suspend` block as a real cancellable coroutine (`delay` &c.
     *  actually suspend). Null → the built-in best-effort synchronous run (suspend calls degrade). */
    private val suspendBridge: SuspendBridge? = null,
    /** Executes library classes the loaders cannot load (project-jar dependency code, run in the bytecode VM
     *  on device instead of a DexClassLoader). Null → the honest "cannot load" boundary stands. */
    private val libraryFallback: LibraryExecutor? = null,
    /** Realizes an interpreted `object : SomeClass()` as a real generated SUBCLASS when it's passed to library
     *  code expecting that class (a `java.lang.reflect.Proxy`, used for interfaces, can't extend a class). Null →
     *  a class-extending anonymous object stays the honest boundary (interfaces still proxy). */
    private val classProxies: ClassProxyFactory? = null,
) : Dispatcher {

    override fun dispatch(call: RNode.Call, receiver: Any?, args: List<Any?>): Any? =
        InterpProfile.span("reflectDispatch") {
            InterpProfile.count("reflect")
            dispatchImpl(call, receiver, args)
        }

    private fun dispatchImpl(call: RNode.Call, receiver: Any?, args: List<Any?>): Any? {
        val callee = call.callee
        // `flow.collect { action }` / `collectLatest` — the collect extension is `inline` (no reflectable JVM
        // method), so drive it through the coroutine bridge: a blocking collect on this (bridge-managed) thread,
        // invoking the interpreted collector per emission. Only under a bridge + a managed suspend context; a
        // collect elsewhere (or with no bridge) falls through to the honest reflective failure.
        if (suspendBridge != null && SuspendContext.isActive && receiver != null &&
            callee.displayName in FLOW_COLLECT_NAMES && isFlow(receiver)
        ) {
            (args.firstOrNull { it is InterpretedLambda } as? InterpretedLambda)
                ?.let { return suspendBridge.collectFlow(receiver, it) }
        }
        // Bind named arguments back to their declared positions (a no-op for a purely positional call), so a
        // call like `f(b = …, a = …)` or one that omits defaulted params dispatches correctly.
        @Suppress("NAME_SHADOWING")
        val args = boxProvidedCompositionLocalValue(
            callee,
            if (callee is ResolvedCallable.Library) reorderNamedArgs(callee.paramNames, call.args, args) else args,
        )
        // The resolved overload's declared VALUE-parameter count, or -1 when it isn't known (a source callee, a
        // `vararg`/`suspend` shape whose supplied-arg count legitimately differs from the declared one). Named-arg
        // reordering TRIMS trailing omitted slots, so the argument list alone can't tell `padding(start = 16.dp)`
        // (the four-way overload with three defaults omitted) from `padding(16.dp)` (the one-param `all`
        // overload) — both arrive as a single `Dp`, and the exact-arity reflective lookup then picks the WRONG
        // same-named overload (every direction padded instead of just `start`). Carrying the count preserves the
        // overload `chooseCallee` already resolved, exactly as the constructor and `@Composable` paths do.
        val declaredParams = (callee as? ResolvedCallable.Library)
            ?.takeIf { it.varargParamIndex < 0 && !it.isSuspend }
            ?.let { maxOf(it.paramNames.size, it.paramTypes.size) }
            ?: -1
        return when (call.dispatch) {
            // SUPER is resolved by the interpreter (source super → the supertype body; binary super → no-op), so
            // it normally never reaches here; if it does, the only sound thing is a plain instance invocation.
            DispatchKind.MEMBER, DispatchKind.OPERATOR, DispatchKind.INVOKE, DispatchKind.SUPER -> {
                // The three operations Kotlin's `Any?` extensions define on a NULL receiver — `null.toString()` is
                // "null", `null.hashCode()` is 0, `null.equals(x)` is `x == null`. A real instance method can't be
                // called on null, so a null receiver here is always one of these (or a genuine NPE in the program).
                if (receiver == null) return when {
                    callee.displayName == "toString" && args.isEmpty() -> "null"
                    callee.displayName == "hashCode" && args.isEmpty() -> 0
                    callee.displayName == "equals" && args.size == 1 -> args[0] == null
                    else -> throw InterpreterException("instance call `${callee.displayName}` has no receiver")
                }
                val target = receiver
                // A value-class member (`Color.copy(alpha = …)`, `Dp.coerceIn(…)`): the receiver is the UNBOXED
                // underlying value (a `Long` for `Color`), and the member compiles to a STATIC `name-<hash>` on
                // the value class taking that value as its first parameter — NOT an instance method on the
                // receiver's runtime class. Route it statically with the receiver prepended (receiverCount = 1,
                // exactly like an extension). Only for MEMBER dispatch; operators have their own handling.
                if (call.dispatch == DispatchKind.MEMBER) {
                    unboxedValueClassOwner(target, callee)?.let { ownerJvm ->
                        val all = listOf(target) + args
                        return invokeStatic(ownerJvm, callee.displayName, all, composableParamFlags(callee, all, leadingReceiver = true), receiverCount = 1, declaredParams = declaredParams)
                    }
                }
                invokeInstance(target, callee.displayName, args, composableParamFlags(callee, args), declaredParams)
            }
            // A member extension (`RowScope.weight`): `receiver` is the scope instance, the extension receiver is
            // the head of `args`. It's an instance method on the scope whose first param is the extension receiver
            // — and BOTH precede its value params, which matters for the defaulted-arg synthetic.
            DispatchKind.MEMBER_EXTENSION -> {
                val target = receiver ?: throw InterpreterException("member extension `${callee.displayName}` has no scope receiver")
                invokeMemberExtension(target, callee.displayName, args, composableParamFlags(callee, args), declaredParams)
            }
            DispatchKind.EXTENSION -> {
                val owner = libraryOwner(callee) ?: throw InterpreterException("extension `${callee.displayName}` has no owner")
                // Extensions compile to static facade methods with the receiver as the first parameter.
                val all = listOfNotNull(receiver) + args
                invokeStatic(owner, callee.displayName, all, composableParamFlags(callee, all, leadingReceiver = receiver != null), receiverCount = if (receiver != null) 1 else 0, declaredParams = declaredParams)
            }
            DispatchKind.TOP_LEVEL -> {
                val owner = libraryOwner(callee) ?: throw InterpreterException("top-level `${callee.displayName}` has no owner")
                invokeStatic(owner, callee.displayName, args, composableParamFlags(callee, args), receiverCount = 0, declaredParams = declaredParams)
            }
            DispatchKind.CONSTRUCTOR -> {
                val owner = libraryOwner(callee) ?: throw InterpreterException("constructor `${callee.displayName}` has no type")
                // The resolved overload's value-parameter count pins the matching `<init>$default` synthetic when
                // a named-arg call omits a defaulted parameter (`SpanStyle(fontWeight = …)`).
                val declaredParams = (callee as? ResolvedCallable.Library)?.let { maxOf(it.paramNames.size, it.paramTypes.size) } ?: args.size
                construct(owner, args, composableParamFlags(callee, args), declaredParams)
            }
        }
    }

    private fun libraryOwner(callee: ResolvedCallable): String? =
        (callee as? ResolvedCallable.Library)?.ownerFqn?.let { jvmName(it) }

    // Reflective method resolution (a `cls.methods` scan + overload pick, and for the `$default` path a
    // transitive-interface walk with `Class.forName($DefaultImpls)`) is deterministic given the class, the
    // Kotlin name, static-ness, and the runtime-TYPE shape of the args — but the interpreter re-runs it for
    // every call on every recomposition. Memoize it per dispatcher (which lives across recompositions). Keyed
    // on the Class IDENTITY (not its name) so two same-named classes from different loaders — the device
    // preview's project DexClassLoader vs the bundled runtime — never alias. A holder boxes the nullable
    // result so a "resolved to nothing" answer is cached too (ConcurrentHashMap forbids null values).
    private class MethodHolder(val method: Method?)
    private val methodCache = java.util.concurrent.ConcurrentHashMap<Class<*>, java.util.concurrent.ConcurrentHashMap<String, MethodHolder>>()

    private fun cacheFor(cls: Class<*>) = methodCache.getOrPut(cls) { java.util.concurrent.ConcurrentHashMap() }

    private fun invokeInstance(target: Any, name: String, args: List<Any?>, composable: List<Boolean>, declaredParams: Int = -1): Any? {
        // An instance the library executor produced (an interpreted-library object): its methods exist only in
        // the executor's world, not on the peer class reflection sees.
        if (libraryFallback?.ownsInstance(target) == true) return libraryFallback.invokeInstance(target, name, args, declaredArgCount = declaredParams)
        val omitsTrailingDefaults = omitsTrailingDefaults(declaredParams, args, receiverCount = 0)
        fun exactArity(): Invoked? {
            // An omitted (defaulted) parameter has no exact-arity match — the `$default` synthetic owns the call.
            if (args.any { it === OmittedArg }) return null
            findMethod(target.javaClass, name, args, static = false)?.let { m ->
                runCatching { m.isAccessible = true }
                return Invoked(m.invoke(target, *bindArgs(m.parameterTypes, args, composable, m.genericParameterTypes)))
            }
            // No exact-arity match: a vararg method (`fun f(vararg x)`) packs the trailing args into an array.
            findVarargMethod(target.javaClass, name, args, static = false)?.let { return Invoked(invokeVararg(it, target, args, composable)) }
            return null
        }
        if (!omitsTrailingDefaults) exactArity()?.let { return it.value }
        // A call that omits defaulted params has no exact-arity match — Kotlin emits a STATIC `name$default`
        // synthetic that takes the receiver as its first real parameter, so prepend the target (and that
        // receiver is not numbered in the `$default` mask → receiverCount = 1).
        invokeViaDefaultSynthetic(target.javaClass, name, listOf(target) + args, listOf(false) + composable, receiverCount = 1, declaredRealParams = declaredRealParams(declaredParams, 1))
            ?.let { return it.value }
        // The resolved overload declares more parameters than the call supplied, but no `$default` synthetic fits
        // — a version-skewed runtime whose method really does take only the supplied arguments. Take the
        // exact-arity match after all rather than failing the call (see [omitsTrailingDefaults]).
        if (omitsTrailingDefaults) exactArity()?.let { return it.value }
        // Last resort (see [invokeStatic]): a same-arity method coerceArg can satisfy (value-class (un)boxing),
        // AFTER the $default synthetic so a defaulted overload wins over a non-coercible same-arity sibling.
        if (args.none { it === OmittedArg }) {
            findByArity(target.javaClass, name, args, static = false)?.let { m ->
                runCatching { m.isAccessible = true }
                return m.invoke(target, *bindArgs(m.parameterTypes, args, composable, m.genericParameterTypes))
            }
        }
        // A BOXED inline value-class receiver (a Color/Dp/Role handed back boxed by a `State.value` read or a
        // generic `get`): value-class members compile to STATIC `name-<hash>` forms, and @Metadata authoritatively
        // names the boxed class's `Any`-override bridges (`toString`/`hashCode`/`equals`) `…-impl` — so every
        // instance lookup above matches nothing (`KotlinJvmNames.matches` rejects the plainly-named bridge, and a
        // regular member has no boxed bridge at all). Route to the static impl on the receiver's own class, the
        // receiver coerced to the impl's unboxed parameter — how the compiler always calls a value-class member.
        // Only reached on the miss path, so a normal member call never pays for the value-class probe.
        boxedValueClassMember(target, name, args, composable)?.let { return it.value }
        throw InterpreterException("no method `$name`(${args.size}) on ${target.javaClass.name}" + dispatchFailureDetail(target.javaClass, name, args))
    }

    /** A member call on a BOXED inline value-class [receiver], routed to its static `name-<hash>` impl (see the
     *  call site in [invokeInstance]). Null when [receiver] isn't a boxed value class, an argument is omitted, or
     *  no matching impl exists (then the caller's honest "no method" stands). The receiver rides as the leading
     *  argument; [bindArgs] unboxes it to the impl's underlying-typed first parameter (`Role`→`int`, recursively
     *  `Color`→`ULong`→`long`), exactly as a value-class argument at any other call site. */
    private fun boxedValueClassMember(receiver: Any, name: String, args: List<Any?>, composable: List<Boolean>): Invoked? {
        val cls = receiver.javaClass
        if (args.any { it === OmittedArg }) return null
        if (boxImplOf(cls) == null) return null
        val all = listOf(receiver) + args
        val m = findMethod(cls, name, all, static = true) ?: findByArity(cls, name, all, static = true) ?: return null
        runCatching { m.isAccessible = true }
        return Invoked(m.invoke(null, *bindArgs(m.parameterTypes, all, listOf(false) + composable, m.genericParameterTypes)))
    }

    /** Invoke a member extension on its scope [scope]: an instance method `name(extensionReceiver, value…)`.
     *  [args] is `[extensionReceiver, value…]`. When a value param is defaulted (omitted), the `$default`
     *  synthetic is needed — and it has TWO non-value leading params (the scope `$this` AND the extension
     *  receiver), so `receiverCount = 2`; the synthetic may live on the scope's interface (see
     *  [invokeViaDefaultSynthetic]'s interface search), not the runtime impl class. */
    private fun invokeMemberExtension(scope: Any, name: String, args: List<Any?>, composable: List<Boolean>, declaredParams: Int = -1): Any? {
        if (libraryFallback?.ownsInstance(scope) == true) return libraryFallback.invokeInstance(scope, name, args, leadingReceivers = 1, declaredArgCount = declaredRealParams(declaredParams, 1))
        // [args] already leads with the EXTENSION receiver; the scope is the dispatch receiver alongside it.
        val omitsTrailingDefaults = omitsTrailingDefaults(declaredParams, args, receiverCount = 1)
        fun exactArity(): Invoked? {
            if (args.any { it === OmittedArg }) return null
            findMethod(scope.javaClass, name, args, static = false)?.let { m ->
                runCatching { m.isAccessible = true }
                return Invoked(m.invoke(scope, *bindArgs(m.parameterTypes, args, composable, m.genericParameterTypes)))
            }
            findVarargMethod(scope.javaClass, name, args, static = false)?.let { return Invoked(invokeVararg(it, scope, args, composable)) }
            return null
        }
        if (!omitsTrailingDefaults) exactArity()?.let { return it.value }
        invokeViaDefaultSynthetic(scope.javaClass, name, listOf(scope) + args, listOf(false) + composable, receiverCount = 2, declaredRealParams = declaredRealParams(declaredParams, 2))
            ?.let { return it.value }
        if (omitsTrailingDefaults) exactArity()?.let { return it.value }
        throw InterpreterException("no member extension `$name`(${args.size}) on ${scope.javaClass.name}")
    }

    private fun invokeStatic(ownerFqn: String, name: String, args: List<Any?>, composable: List<Boolean>, receiverCount: Int, declaredParams: Int = -1): Any? {
        // A facade the library executor owns runs there: one the host can't load at all (a project-only jar),
        // OR one it prefers the project's version of over a version-skewed bundled build (Material3). Keying on
        // `hasClass` (not host-loadability) lets the latter win — the executor's own gate decides.
        if (libraryFallback != null && libraryFallback.hasClass(ownerFqn)) {
            return libraryFallback.invokeStatic(ownerFqn, name, args, receiverCount, declaredRealParams(declaredParams, receiverCount))
        }
        val cls = loadClass(ownerFqn)
        val omitsTrailingDefaults = omitsTrailingDefaults(declaredParams, args, receiverCount)
        fun exactArity(): Invoked? {
            if (args.any { it === OmittedArg }) return null
            findMethod(cls, name, args, static = true)?.let { m ->
                runCatching { m.isAccessible = true }
                return Invoked(m.invoke(null, *bindArgs(m.parameterTypes, args, composable, m.genericParameterTypes)))
            }
            findVarargMethod(cls, name, args, static = true)?.let { return Invoked(invokeVararg(it, null, args, composable)) }
            return null
        }
        if (!omitsTrailingDefaults) exactArity()?.let { return it.value }
        invokeViaDefaultSynthetic(cls, name, args, composable, receiverCount, declaredRealParams(declaredParams, receiverCount))?.let { return it.value }
        // The resolved overload declares more parameters than the call supplied, but no `$default` synthetic fits
        // — a version-skewed runtime whose function really does take only the supplied arguments. Take the
        // exact-arity match after all rather than failing the call (see [omitsTrailingDefaults]).
        if (omitsTrailingDefaults) exactArity()?.let { return it.value }
        // Last resort: a same-arity overload none ACCEPTS as-is but [bindArgs]/coerceArg can satisfy (value-class
        // (un)boxing). AFTER the $default synthetic so a defaulted overload wins over a non-coercible same-arity
        // sibling (`Color(Float,Float,Float)` -> the Float `Color$default`, not `Color(Int,Int,Int)`).
        if (args.none { it === OmittedArg }) {
            findByArity(cls, name, args, static = true)?.let { m ->
                runCatching { m.isAccessible = true }
                return m.invoke(null, *bindArgs(m.parameterTypes, args, composable, m.genericParameterTypes))
            }
        }
        throw InterpreterException("no static `$name`(${args.size}) on $ownerFqn" + dispatchFailureDetail(cls, name, args))
    }

    private class Invoked(val value: Any?)

    /**
     * Invoke [name]'s Kotlin default-arguments synthetic — `<jvmName>$default(realParams…, int mask, Object
     * marker)`, always static — filling the omitted (defaulted) parameters. [realArgs] are the supplied
     * positional args INCLUDING any receiver (the synthetic takes the receiver as its first real param). A set
     * `$default` mask bit tells the synthetic to use the default for that parameter; the marker is always
     * null. [receiverCount] is the number of leading params that are an extension/dispatch receiver (0 for
     * top-level, 1 for extension/member) — NOT numbered in the mask, so a value param at JVM slot `i` has mask
     * bit `i - receiverCount`. Returns null when no fitting synthetic exists (so the caller reports the
     * original "not found"). Assumes ≤32 value parameters (one mask int) — true of every real fn.
     */
    private fun invokeViaDefaultSynthetic(cls: Class<*>, name: String, realArgs: List<Any?>, composable: List<Boolean>, receiverCount: Int, declaredRealParams: Int = -1): Invoked? {
        val m = findDefaultSynthetic(cls, name, realArgs, declaredRealParams) ?: return null
        val params = m.parameterTypes
        // A SUSPEND function's `$default` synthetic inserts its `Continuation` BETWEEN the real value params and
        // the mask+marker: `realParams…, Continuation, int mask×k, Object marker` (the low-level gesture detectors
        // `detectDragGestures`/`detectTapGestures`/… are suspend functions with defaulted callbacks). The
        // continuation's INDEX is exactly the real-value-param count; [dispatchSuspend] appended it as the last
        // supplied arg. A plain function's synthetic is `realParams…, int mask×k, Object marker` (no continuation).
        val contSlot = params.indexOfFirst { CONTINUATION_CLASS.isAssignableFrom(it) }
        val suspend = contSlot >= 0
        // realParams…, int mask × ceil(realParams/32), Object marker. A function with >32 defaulted params carries
        // MORE than one mask word, so this isn't simply `size - 2` (that mis-slots material3's 30-40-color schemes).
        val n = if (suspend) contSlot else defaultSyntheticRealParamCount(params.size)
        val maskBase = if (suspend) contSlot + 1 else n // masks follow the continuation (suspend) or the reals
        val maskCount = params.size - maskBase - 1 // …then a single trailing marker
        val valueArgs = if (suspend) realArgs.dropLast(1) else realArgs
        val k = valueArgs.size
        // The `$default` synthetic carries an ERASED signature (no `List<Color>` generic type), so value-class
        // COLLECTION element boxing must read the generic types off the REAL method instead (same class, same
        // first-n erased param types). Null when there's no matching real method (then only scalar boxing runs).
        val realGenericParams = realMethodGenericParams(cls, m, n)
        // After named-arg reordering the args are ALREADY in declaration order (with [OmittedArg] holes), so
        // the trailing-lambda remap must be off and an omitted slot is simply left to its default.
        val ordered = valueArgs.any { it === OmittedArg }
        val trailingLambda = !ordered && valueArgs.lastOrNull() is InterpretedLambda
        val slots = arrayOfNulls<Any?>(params.size)
        val masks = IntArray(maskCount)
        val provided = BooleanArray(n)
        for (i in 0 until k) {
            val a = valueArgs[i]
            if (a === OmittedArg) continue
            val slot = if (trailingLambda && i == k - 1) n - 1 else i
            if (slot !in 0 until n) continue
            slots[slot] = if (a is InterpretedLambda) {
                bindLambda(a, params[slot], composable.getOrElse(i) { false }, lambdaReturnValueClass(realGenericParams?.getOrNull(slot)))
            } else coerceArg(a, params[slot], realGenericParams?.getOrNull(slot))
            provided[slot] = true
        }
        // A set mask bit i ⇒ use the default for value param i. The receiver(s) precede the value params in the
        // JVM signature but aren't numbered in the mask, so shift by receiverCount; bit b lives in word b/32 at
        // b%32 (a single `1 shl b` would silently wrap for b ≥ 32 — the >32-param bug).
        for (i in receiverCount until n) if (!provided[i]) {
            slots[i] = zeroValue(params[i]); val b = i - receiverCount; masks[b / 32] = masks[b / 32] or (1 shl (b % 32))
        }
        for (i in 0 until receiverCount) if (!provided[i]) slots[i] = zeroValue(params[i]) // defensive; receiver is normally supplied
        if (suspend) slots[contSlot] = realArgs.last() // the suspend continuation, between the reals and the mask
        for (j in 0 until maskCount) slots[maskBase + j] = masks[j]
        slots[maskBase + maskCount] = null // the synthetic's super-call marker is always null
        runCatching { m.isAccessible = true }
        return Invoked(m.invoke(null, *slots))
    }

    /** The fitting `<name>$default` synthetic (smallest arity) for [realArgs]. Cached — the lookup scans
     *  `cls.methods` AND does a transitive-interface walk with `Class.forName($DefaultImpls)`, the costliest
     *  reflection path; it's deterministic given the class, name, and arg shape. The `$default` synthetic is
     *  static: for a class member it's on the class (in `cls.methods`); for an INTERFACE member (e.g.
     *  `RowScope.weight`) it's static on the interface (jvm-default=all) or its `…$DefaultImpls`
     *  (jvm-default=disable) — neither inherited into the impl's `getMethods()`, so the interfaces are searched. */
    private fun findDefaultSynthetic(cls: Class<*>, name: String, realArgs: List<Any?>, declaredRealParams: Int = -1): Method? {
        val cache = cacheFor(cls)
        val key = "d|$name|$declaredRealParams|${argShape(realArgs)}"
        cache[key]?.let { InterpProfile.count("cacheHit"); return it.method }
        InterpProfile.count("cacheMiss")
        // `cls.methods` is PUBLIC-only; also scan `cls.declaredMethods` (any visibility) so a synthetic that a
        // release build's optimizer (D8/R8) left non-public — present but not surfaced by getMethods() — is still
        // found (a preview that works on desktop but fails on device with "no static/method"). A superset:
        // isDefaultSynthetic + fitsDefaultSynthetic still gate every candidate, and the invoke force-accesses it.
        val fitting = (cls.methods.asSequence() + cls.declaredMethods.asSequence() + interfaceDefaultSynthetics(cls, name))
            .distinct()
            .filter { Modifier.isStatic(it.modifiers) && isDefaultSynthetic(cls, it.name, name) && fitsDefaultSynthetic(it, realArgs) }
            .toList()
        // Prefer the synthetic of the overload static resolution actually picked. Trailing omitted arguments
        // leave no hole, so a shorter same-named overload's synthetic fits the args just as well and would win
        // the smallest-arity tie below: `Modifier.padding(start = 16.dp)` fits `padding(horizontal, vertical)`'s
        // 3-real-param synthetic as readily as the four-way overload's 5-real-param one. Matching the resolved
        // count settles it — the same pin [findDefaultConstructor] applies to constructors.
        if (declaredRealParams >= 0) {
            fitting.firstOrNull { syntheticRealParamCount(it) == declaredRealParams }
                ?.let { cache[key] = MethodHolder(it); return it }
        }
        val minArity = fitting.minOfOrNull { it.parameterCount }
        // Among the smallest-arity fitting synthetics, prefer the MOST SPECIFIC for the args — else two
        // overloads a collection arg fits ambiguously (`arrayOf(stop to color)`, a `List<Pair>`, fits both
        // `linearGradient(vararg colorStops: Pair)` (`Pair[]`) and `linearGradient(colors: List<Color>)` (an
        // element-blind erased `List`)) would resolve by JVM `getMethods()` order — non-deterministic, so the
        // gradient rendered (or crashed) differently run to run. [defaultSyntheticSpecificity] favors an ARRAY
        // param whose component the elements exactly fit (the vararg), disambiguating deterministically.
        val m = fitting.filter { it.parameterCount == minArity }
            .maxByOrNull { defaultSyntheticSpecificity(it, realArgs) }
        return m.also { cache[key] = MethodHolder(it) }
    }

    /** Static `<name>$default` synthetics declared on [cls]'s interfaces (transitively) and their `$DefaultImpls`
     *  — where an interface member's defaulted-arg synthetic lives (it isn't inherited into the impl class). */
    private fun interfaceDefaultSynthetics(cls: Class<*>, name: String): List<Method> {
        val out = ArrayList<Method>()
        val seen = HashSet<String>()
        val queue = ArrayDeque<Class<*>>()
        var c: Class<*>? = cls
        while (c != null) { c.interfaces.forEach(queue::add); c = c.superclass }
        while (queue.isNotEmpty()) {
            val iface = queue.removeFirst()
            if (!seen.add(iface.name)) continue
            iface.interfaces.forEach(queue::add)
            runCatching { iface.declaredMethods.filterTo(out) { Modifier.isStatic(it.modifiers) && isDefaultSynthetic(cls, it.name, name) } }
            runCatching { Class.forName("${iface.name}\$DefaultImpls", false, iface.classLoader ?: loader) }
                .getOrNull()?.let { di -> runCatching { di.declaredMethods.filterTo(out) { Modifier.isStatic(it.modifiers) && isDefaultSynthetic(cls, it.name, name) } } }
        }
        return out
    }

    private fun construct(ownerFqn: String, args: List<Any?>, composable: List<Boolean>, declaredParamCount: Int): Any? {
        // A type the library executor owns constructs there — one the host can't load, or one it prefers the
        // project's version of (Material3). Keyed on `hasClass` so the executor's own gate decides (see
        // [invokeStatic]).
        if (libraryFallback != null && libraryFallback.hasClass(ownerFqn)) {
            return libraryFallback.construct(ownerFqn, args)
        }
        // An unqualified type name (a stdlib exception the resolver couldn't fully qualify, e.g.
        // `IllegalArgumentException`) — try the `java.lang` package before giving up.
        val cls = loadClassOrNull(ownerFqn)
            ?: (if ('.' !in ownerFqn) runCatching { Class.forName("java.lang.$ownerFqn", false, loader) }.getOrNull() else null)
            ?: throw InterpreterException("cannot load class `$ownerFqn`")
        // A `fun interface` SAM constructor — `BoundsTransform { … }` — is an INTERFACE with one abstract method,
        // not a class with a constructor. Kotlin's SAM-constructor syntax lowered to a call the resolver saw as a
        // CONSTRUCTOR; realize it as a proxy of the interface routing its single abstract method to the lambda
        // (the same shape as passing the lambda where the interface is expected).
        if (cls.isInterface && args.size == 1) {
            (args.single() as? InterpretedLambda)?.let { lam -> funInterfaceSamProxy(lam, cls)?.let { return it } }
        }
        // An interior [OmittedArg] hole means a defaulted param was skipped — there's no exact-arity match, so
        // go straight to the synthetic (and a hole must never reach `newInstance`).
        val hasOmitted = args.any { it === OmittedArg }
        if (!hasOmitted) {
            cls.declaredConstructors.filter { it.parameterCount == args.size }
                .firstOrNull { paramsAccept(it.parameterTypes, args) }
                ?.let { runCatching { it.isAccessible = true }; return it.newInstance(*bindArgs(it.parameterTypes, args, composable, it.genericParameterTypes)) }
        }
        // A call that omits a defaulted parameter (`SpanStyle(fontWeight = …)`, or a trimmed trailing default
        // that left no hole) has no exact-arity match — Kotlin emits an `<init>$default` synthetic constructor
        // that fills the defaults. Tried for both shapes, exactly as the static/instance paths try theirs.
        invokeViaDefaultConstructor(cls, args, composable, declaredParamCount)?.let { return it.value }
        // Last resort: an arity match whose types the strict [paramsAccept] rejected (preserves prior behavior).
        if (!hasOmitted) {
            cls.declaredConstructors.firstOrNull { it.parameterCount == args.size }
                ?.let { runCatching { it.isAccessible = true }; return it.newInstance(*bindArgs(it.parameterTypes, args, composable, it.genericParameterTypes)) }
        }
        throw InterpreterException("no constructor(${args.count { it !== OmittedArg }}) on $ownerFqn")
    }

    /**
     * Construct via Kotlin's default-arguments synthetic constructor — `<init>(realParams…, int mask[, int
     * mask…], DefaultConstructorMarker)`, the binary form a call uses when it omits a defaulted constructor
     * parameter. Mirrors [invokeViaDefaultSynthetic] but for a constructor: there is NO receiver (every real
     * param is a value param, numbered 0-based in the mask), there is one `int` mask per 32 value params, and
     * the trailing marker is `DefaultConstructorMarker` (always passed null — the synthetic reads the mask, not
     * the marker). [realArgs] are already in declaration order with [OmittedArg] holes (named-arg reordering
     * ran first, so no trailing-lambda remap is needed). Returns null when no fitting synthetic exists.
     */
    private fun invokeViaDefaultConstructor(cls: Class<*>, realArgs: List<Any?>, composable: List<Boolean>, declaredParamCount: Int): Invoked? {
        val (ctor, maskCount) = findDefaultConstructor(cls, realArgs, declaredParamCount) ?: return null
        val params = ctor.parameterTypes
        val n = params.size - maskCount - 1 // realParams…, int×maskCount, DefaultConstructorMarker
        // The synthetic `<init>$default` signature is erased; read value-class COLLECTION element generics off
        // the REAL constructor (same declaring class, identical first-n erased param types) instead.
        val realGenericParams = cls.declaredConstructors.firstOrNull { c ->
            c.parameterCount == n && (0 until n).all { c.parameterTypes[it] == params[it] }
        }?.genericParameterTypes
        val slots = arrayOfNulls<Any?>(params.size)
        val masks = IntArray(maskCount)
        for (i in 0 until n) {
            // A set mask bit i ⇒ use the default for value param i. An explicit null is "provided" (no bit).
            if (i < realArgs.size && realArgs[i] !== OmittedArg) {
                val a = realArgs[i]
                slots[i] = if (a is InterpretedLambda) {
                    bindLambda(a, params[i], composable.getOrElse(i) { false }, lambdaReturnValueClass(realGenericParams?.getOrNull(i)))
                } else coerceArg(a, params[i], realGenericParams?.getOrNull(i))
            } else {
                slots[i] = zeroValue(params[i])
                masks[i / 32] = masks[i / 32] or (1 shl (i % 32))
            }
        }
        for (j in 0 until maskCount) slots[n + j] = masks[j]
        slots[params.size - 1] = null // the DefaultConstructorMarker is always null
        runCatching { ctor.isAccessible = true }
        return Invoked(ctor.newInstance(*slots))
    }

    /** Box an unboxed inline-value-class value for a NULLABLE/boxed value-class parameter. An inline value class
     *  (`Color`, `TextUnit`, `FontStyle`) is represented UNBOXED (its underlying primitive) for a non-null
     *  parameter, but BOXED for a nullable one (`fontStyle: FontStyle?` → JVM type `FontStyle`); a value-class
     *  expression evaluates to the unboxed underlying value, so the boxed parameter needs the synthetic static
     *  `box-impl` applied first. Anything already the right type, a null, or a primitive param passes through. */
    /**
     * `CompositionLocal.provides(value: T)` stores its value in an ERASED `Object` slot (`provides` is generic in
     * `T`), so a value class the interpreter holds UNBOXED (a `Long` for `Color`) is stored raw; a consumer reading
     * `LocalX.current` in COMPILED code then casts to the value class → `class java.lang.Long cannot be cast to
     * …Color` (Jetsnack `JetsnackSurface`'s `LocalContentColor provides contentColor`, breaking default-colored
     * `Text`). Box the provided value to its RESOLVED value-class type — the resolver substitutes `T` (the callee's
     * `paramTypes` carries `Color`) even though reflection sees `Object` — so what's stored is the boxed value class.
     *
     * DELIBERATELY scoped to `CompositionLocal.provides`: a bundled, reflectively-dispatched call, so this never
     * boxes an argument headed for the bytecode-VM library executor (which operates on the unboxed underlying and
     * would then hit `Color cannot be cast to Long`) nor a value-class member/operator. Boxing a value class into a
     * general erased slot is broader but not safe across the on-device VM path, so it stays narrow.
     */
    private fun boxProvidedCompositionLocalValue(callee: ResolvedCallable, args: List<Any?>): List<Any?> {
        val lib = callee as? ResolvedCallable.Library ?: return args
        if (lib.methodName != "provides" || lib.ownerFqn?.contains("CompositionLocal") != true || args.size != 1) return args
        val a = args[0]
        if (a == null || a === OmittedArg || a is InterpretedLambda) return args
        val vc = resolvedValueClass(lib.paramTypes.firstOrNull()) ?: return args
        if (vc.isInstance(a)) return args
        val boxed = boxValueClassIfNeeded(a, vc)
        return if (boxed !== a) listOf(boxed) else args
    }

    /** The inline value-class Class named by a resolved [t] (loadable + carries a static `box-impl`), else null. */
    private fun resolvedValueClass(t: KotlinType?): Class<*>? {
        val fqn = t?.qualifiedName ?: return null
        val cls = runCatching { loadClass(jvmName(fqn)) }.getOrNull() ?: return null
        return if (boxImplOf(cls) != null) cls else null
    }

    /**
     * Coerce a supplied [value] to fit [paramType] for a reflective invoke. Handles the scalar value-class case
     * ([boxValueClassIfNeeded]) AND the COLLECTION case: the interpreter represents an inline value class
     * (`Color`, `Dp`, …) UNBOXED, so a `listOf(Color.Red, …)` it builds is a `List<Long>` — but a parameter
     * typed `List<Color>` (erased to `List`) is read back by the callee as boxed `Color`s (`element as Color`),
     * so the raw underlying values must be boxed first or the callee ClassCastExceptions at USE (the reported
     * `Long cannot be cast to androidx.compose.ui.graphics.Color` gradient-brush crash —
     * `Brush.linearGradient(listOf(Color…))`). [genericType] (the parameter's generic type) pins the element
     * value class; when it is a `Collection<ValueClass>` and [value] is a collection, returns a copy with each
     * element boxed (a `List` stays a `List`, a `Set` stays a `Set`).
     */
    private fun coerceArg(value: Any?, paramType: Class<*>, genericType: java.lang.reflect.Type?): Any? {
        // An interpreted `object : Foo { }` (a SourceObject) passed to library code that expects the type it
        // implements/extends. An INTERFACE param wraps it in a JVM Proxy routing each call into the interpreter
        // (`object : Comparator` → `sortedWith`). A library CLASS param needs a real generated subclass, which
        // only a [classProxies] factory can make (`object : SomeAbstractClass()`); without one, the honest
        // boundary stands (the reflective call fails and, under tolerateGaps, the statement degrades).
        if (value is SourceObject && !paramType.isInstance(value)) {
            val invoker = value.proxyInvoker
            if (invoker != null) {
                if (paramType.isInterface) return sourceObjectProxy(value, invoker, paramType)
                classProxies?.proxyOrNull(value, paramType, emptyList(), overriddenMethodNames(value), invoker)?.let { return it }
            }
        }
        val typeArgs = (genericType as? java.lang.reflect.ParameterizedType)?.actualTypeArguments
        // Collection<VC>: box each element (`List<Color>` built from `listOf(Color.Red, …)`).
        if (value is Collection<*> && Collection::class.java.isAssignableFrom(paramType)) {
            valueClassOf(typeArgs?.firstOrNull())?.let { elem ->
                val boxed = value.map { boxValueClassIfNeeded(it, elem) }
                return if (value is Set<*>) LinkedHashSet(boxed) else boxed
            }
        }
        // A Pair<…, VC> param — box the value-class component(s) (`0f to Color(…)` → `Pair<Float, Color>`).
        if (value is Pair<*, *>) return boxPairIfNeeded(value, genericType)
        // A Collection or Array of `Pair<…, VC>` (`colorStops = arrayOf(stop to color)` → `Array<Pair<Float,
        // Color>>`): box each element's value-class components, then materialize the container as usual. The
        // element's generic type comes off a GenericArrayType (vararg / array param) or the collection's type arg.
        val elementType: java.lang.reflect.Type? = when (genericType) {
            is java.lang.reflect.GenericArrayType -> genericType.genericComponentType
            else -> typeArgs?.firstOrNull()
        }
        if (value is Collection<*> && elementType is java.lang.reflect.ParameterizedType &&
            elementType.rawType == Pair::class.java && elementType.actualTypeArguments.any { valueClassOf(it) != null }
        ) {
            val boxedPairs = value.map { boxPairIfNeeded(it, elementType) }
            return when {
                paramType.isArray -> toRealArray(boxedPairs, paramType.componentType)
                value is Set<*> -> LinkedHashSet(boxedPairs)
                else -> boxedPairs
            }
        }
        // Map<K, VC> / Map<VC, V>: box value-class keys/values (`Map<String, Color>`).
        if (value is Map<*, *> && Map::class.java.isAssignableFrom(paramType) && typeArgs?.size == 2) {
            val keyVc = valueClassOf(typeArgs[0])
            val valVc = valueClassOf(typeArgs[1])
            if (keyVc != null || valVc != null) {
                val out = LinkedHashMap<Any?, Any?>(value.size)
                value.forEach { (k, v) ->
                    out[if (keyVc != null) boxValueClassIfNeeded(k, keyVc) else k] =
                        if (valVc != null) boxValueClassIfNeeded(v, valVc) else v
                }
                return out
            }
        }
        // A List models a Kotlin array in the interpreter (`arrayOf`/`Array(n){}`/`vararg`). When the target is a
        // real array parameter — a stdlib `ArraysKt` extension's `Object[]`/`int[]` receiver, or an `Array<T>`
        // parameter — materialize it so the reflective call type-checks.
        if (paramType.isArray && value is Collection<*>) return toRealArray(value, paramType.componentType)
        // Kotlin adapts an integer literal to the expected integer type (`WhileSubscribed(5000)` → a `Long`
        // param), but the parse-only lowerer typed the literal as `Int`. Reflection won't widen Integer→long,
        // so convert an integer arg to the exact integer param type. Only fires on a genuine mismatch — an
        // exact-type arg already `isInstance`s its wrapper above; integer↔float is left alone.
        if (isIntegerValue(value) && isIntegerType(paramType) && !wrap(paramType).isInstance(value)) return coerceNumber(value as Number, paramType)
        // The FLOATING analog: the interpreter's floating math produces a `Double` where a `Float` param is
        // expected (`Color.copy(alpha = ((4.5f * ln(x)) + 2f) / 100f)` — the interpreter widens the expression to
        // Double via `ln`/mixed arithmetic, but `copy`'s param is `float`). Reflection won't narrow Double→float,
        // so convert between the two floating types (and vice versa). Scoped to float↔float, so the integer rule's
        // deliberate Float↛Int rejection is untouched.
        if (isFloatingValue(value) && isFloatingType(paramType) && !wrap(paramType).isInstance(value)) return coerceNumber(value as Number, paramType)
        return boxValueClassIfNeeded(value, paramType)
    }

    /** When [callee] is a value-class member invoked with the UNBOXED underlying receiver (a `Long` for
     *  `Color`), the JVM owner whose static `name-<hash>` form the call must go to — else null. Detected by:
     *  the callee's declared owner loads, is an inline value class (has a static `box-impl`), and the receiver
     *  is NOT already an instance of it (so it is the unboxed underlying, not a boxed value-class instance). */
    private fun unboxedValueClassOwner(receiver: Any, callee: ResolvedCallable): String? {
        val ownerJvm = libraryOwner(callee) ?: return null
        val cls = runCatching { loadClass(ownerJvm) }.getOrNull() ?: return null
        if (cls.isInstance(receiver)) return null
        val isValueClass = boxImplOf(cls) != null
        return if (isValueClass) ownerJvm else null
    }

    /**
     * Invoke a value-class MEMBER — a property getter (`Size.getWidth`), an operator (`Size.div`), any member —
     * whose [receiver] is the UNBOXED underlying the interpreter holds (a `Long` for `Size`/`Color`/`Offset`, a
     * `Float` for `Dp`) and whose owner the resolver named ([ownerFqn]).
     *
     * Most members compile to a static `name-<hash>` impl on the value class taking the underlying as its first
     * parameter (`Size.div-impl(long, float)`), so the common path routes statically with the receiver prepended.
     * But a value class's OWN property getter is an INSTANCE method on the boxed class (`Dp.getValue()` — there is
     * NO `getValue-impl`), as is `compareTo`; those can't be found statically. For that miss the underlying is
     * BOXED (`box-impl`) and the member invoked on the box (which, via [invokeInstance]'s boxed fallback, still
     * reaches any static-impl member too).
     *
     * Returns [NotValueClassMember] when [ownerFqn] isn't a loadable inline value class, or [receiver] is
     * already a BOXED instance of it (the caller then keeps its existing path — numeric arithmetic for an
     * operator, the reflective getter for a property). A matched member's result (possibly null) otherwise.
     */
    override fun invokeUnboxedValueClassMember(ownerFqn: String?, name: String, receiver: Any, args: List<Any?>): Any? {
        val jvm = ownerFqn?.let { jvmName(it) } ?: return NotValueClassMember
        val cls = loadClassOrNull(jvm) ?: return NotValueClassMember
        val boxImpl = boxImplOf(cls) ?: return NotValueClassMember
        // Every member of a value class compiles to a STATIC `name-impl(underlying, …)`; the box carries no
        // instance getter at all (`Color` has `getAlpha-impl(long)` and `unbox-impl()`, and nothing else). So
        // what this needs is the UNDERLYING value, which reaches it in either of two shapes:
        //  - the primitive wrapper the interpreter normally holds for a value class (a `Long` for
        //    `Size`/`Color`/`Offset`, a `Float` for `Dp`);
        //  - a BOXED instance, which is how one arrives back from a library API returning `Object`/a generic
        //    `T` — a `State<Color>.value` read, a CompositionLocal (`LocalContentColor.current`), a defaulted
        //    parameter. Unbox it and take the same static path; `color.alpha` failed with "no readable
        //    property" before, because a box receiver was refused here and the reflective read then found no
        //    `getAlpha()` to call.
        // An object that is NEITHER is refused, which is what keeps a value class's own COMPANION out:
        // `Color.Magenta` reads `Color${'$'}Companion.getMagenta()` but its binding owner is `Color` too, and
        // routing that to `Color.getMagenta-impl(companion)` would find nothing and throw, blanking the caller.
        val underlying: Any = when {
            cls.isInstance(receiver) -> unboxValueClass(cls, receiver) ?: return NotValueClassMember
            receiver is Number || receiver is Char || receiver is Boolean -> receiver
            else -> return NotValueClassMember
        }
        val all = listOf(underlying) + args
        // Static `name-<hash>` impl (operators, most members) — unchanged from before; keeps the defaulted-arg
        // `$default` synthetic handling that [invokeStatic] provides.
        return try {
            invokeStatic(jvm, name, all, List(all.size) { false }, receiverCount = 1)
        } catch (miss: InterpreterException) {
            // No static impl: an INSTANCE-only member on the box (a value class's own `getValue()` property
            // getter / `compareTo`). Box the underlying and invoke the member on the box.
            val boxed = runCatching {
                runCatching { boxImpl.isAccessible = true }
                boxImpl.invoke(null, *bindArgs(boxImpl.parameterTypes, listOf(underlying), listOf(false), boxImpl.genericParameterTypes))
            }.getOrNull() ?: throw miss
            invokeInstance(boxed, name, args, List(args.size) { false })
        }
    }

    /** Convert an interpreted lambda arg into a JVM functional-interface proxy of the target parameter type
     *  (composable params route through [lambdaProxies] so the Compose bridge can thread a Composer); pass
     *  everything else through. */
    private fun bindArgs(params: Array<Class<*>>, args: List<Any?>, composable: List<Boolean>, genericParams: Array<java.lang.reflect.Type>? = null): Array<Any?> =
        Array(args.size) { i ->
            (args[i] as? InterpretedLambda)?.let { lam ->
                bindLambda(lam, params[i], composable.getOrElse(i) { false }, lambdaReturnValueClass(genericParams?.getOrNull(i)))
            } ?: coerceArg(args[i], params[i], genericParams?.getOrNull(i))
        }

    /** Realize a Kotlin `fun interface` SAM constructor (`BoundsTransform { a, b -> … }`) as a JVM proxy of
     *  [funInterface] whose single abstract method (whatever its name — `transform`, `compare`, …, NOT just
     *  `invoke`) runs [lambda]. Null when [funInterface] has no single abstract method (not a functional
     *  interface), so the caller keeps its honest "no constructor" boundary. */
    private fun funInterfaceSamProxy(lambda: InterpretedLambda, funInterface: Class<*>): Any? {
        val sam = funInterface.methods.firstOrNull {
            Modifier.isAbstract(it.modifiers) && !it.isDefault && !Modifier.isStatic(it.modifiers)
        } ?: return null
        return java.lang.reflect.Proxy.newProxyInstance(
            funInterface.classLoader ?: loader, arrayOf(funInterface),
        LambdaProxyHandler(lambda) { proxy, method, callArgs ->
            when {
                method.name == sam.name && method.parameterCount == sam.parameterCount -> {
                    val a = callArgs?.toList() ?: emptyList()
                    if (a.lastOrNull() is kotlin.coroutines.Continuation<*>)
                        suspendBridge?.runSuspending(lambda, a) ?: lambda.invokeFromLibrary(a)
                    else lambda.invokeFromLibrary(a)
                }
                method.name == "toString" -> "InterpretedSam(${funInterface.simpleName})"
                method.name == "hashCode" -> System.identityHashCode(lambda)
                method.name == "equals" -> lambdaProxyEquals(proxy, lambda, callArgs?.getOrNull(0))
                else -> null
            }
        })
    }

    /**
     * An interpreted lambda bound to a parameter of erased type [paramType]. A functional interface gets a proxy
     * that runs the lambda. A parameter whose erased type is NOT an interface — a generic `T` erased to `Object`
     * (`rememberUpdatedState(onClick)`, `mutableStateOf(callback)`, `listOf({ … })`) — has no method to proxy
     * (`Proxy` refuses it: "java.lang.Object is not an interface"), and the callee only stores or compares the
     * value; source code reads it back and invokes it. So the lambda travels as itself, which also keeps its
     * identity stable for `remember(key)`/`equals` (a fresh proxy per call would never equal the previous one).
     */
    private fun bindLambda(lam: InterpretedLambda, paramType: Class<*>, composable: Boolean, returnValueClass: Class<*>?): Any =
        if (!paramType.isInterface) lam
        else lambdaProxies?.proxyOrNull(lam, paramType, composable, returnValueClass) ?: regularLambdaProxy(lam, paramType, returnValueClass)

    private fun regularLambdaProxy(lambda: InterpretedLambda, functionalInterface: Class<*>, returnValueClass: Class<*>? = null): Any {
        // A SUSPEND lambda — a `pointerInput { … }` gesture block, a `LaunchedEffect { … }` body, a coroutine
        // builder — is invoked with a trailing `Continuation` argument (its JVM `Function.invoke` is erased to
        // `invoke(Object)`, so suspend can only be seen at CALL time, not from the interface). When a
        // [suspendBridge] is wired the block runs as a REAL cancellable coroutine OFF the caller thread, so
        // suspend calls inside it (`delay`, …) actually suspend rather than busy-loop/fail. Without a bridge the
        // synchronous interpreter can't drive suspension, so a suspend stdlib call it can't thread throws — and
        // uncaught inside Compose's coroutine that crashes the host; the block is run best-effort, SWALLOWing a
        // failure so the preview degrades instead of taking down the IDE. A non-suspend invocation (a map/filter
        // predicate, an `onClick` handler) still propagates, so genuine errors there surface.
        // The method that RUNS the lambda is the interface's single abstract method: `invoke` for a Kotlin
        // function type, but a `fun interface`'s own name for a SAM parameter (`MeasurePolicy.measure`,
        // `Comparator.compare`). Matching `invoke` alone answered null to `measure`, so a `Layout { … }` measure
        // policy silently produced no MeasureResult ("Asking for measurement result of unmeasured layout modifier").
        val sam = samMethod(functionalInterface)
        return java.lang.reflect.Proxy.newProxyInstance(
            functionalInterface.classLoader ?: loader, arrayOf(functionalInterface),
        LambdaProxyHandler(lambda) { proxy, method, callArgs ->
            when {
                method.name == "invoke" || (sam != null && method.name == sam.name && method.parameterCount == sam.parameterCount) -> {
                    val a = callArgs?.toList() ?: emptyList()
                    if (a.lastOrNull() is kotlin.coroutines.Continuation<*>)
                        suspendBridge?.runSuspending(lambda, a) ?: runCatching { lambda.invokeFromLibrary(a) }.getOrDefault(Unit)
                    // Box a value-class result (an interpreter-unboxed `Long` for `IntOffset`/`Dp`/… returned by a
                    // `Density.() -> IntOffset` block) so the compiled callee's cast to the value class succeeds.
                    else lambda.invokeFromLibrary(a).let { if (returnValueClass != null) boxValueClassIfNeeded(it, returnValueClass) else it }
                }
                method.name == "toString" -> "InterpretedLambda"
                method.name == "hashCode" -> System.identityHashCode(lambda)
                method.name == "equals" -> lambdaProxyEquals(proxy, lambda, callArgs?.getOrNull(0))
                else -> null
            }
        })
    }

    /** Wrap an interpreted [obj] (an `object : Foo { }` literal or a source-class instance) in a JVM Proxy of the
     *  library [iface] it implements, routing each interface method to the interpreter's member dispatch via
     *  [invoker]. `Object` methods delegate to the SourceObject; a `void` method returns null; a failure is
     *  swallowed to null so a preview degrades instead of crashing the host (a genuine error still surfaces the
     *  first time via the interpreter's own diagnostics). The JVM unboxes a boxed primitive return for us. */
    private fun sourceObjectProxy(obj: Any, invoker: (String, List<Any?>) -> Any?, iface: Class<*>): Any =
        java.lang.reflect.Proxy.newProxyInstance(iface.classLoader ?: loader, arrayOf(iface)) { _, method, callArgs ->
            val a = callArgs?.toList() ?: emptyList()
            when {
                method.declaringClass == Any::class.java -> when (method.name) {
                    "toString" -> obj.toString()
                    "hashCode" -> System.identityHashCode(obj)
                    "equals" -> a.getOrNull(0) === obj
                    else -> null
                }
                else -> {
                    val r = runCatching { invoker(method.name, a) }.getOrNull()
                    if (method.returnType == Void.TYPE) null else r
                }
            }
        }

    /** Prefer a method declared on a public type (invokable under the module system) that accepts the args.
     *  Matches a mangled JVM name (`name-<hash>`) too, for functions with inline value-class params. Cached. */
    private fun findMethod(cls: Class<*>, name: String, args: List<Any?>, static: Boolean): Method? {
        val cache = cacheFor(cls)
        val key = "m|$name|$static|${argShape(args)}"
        cache[key]?.let { InterpProfile.count("cacheHit"); return it.method }
        InterpProfile.count("cacheMiss")
        return findMethodUncached(cls, name, args, static).also { cache[key] = MethodHolder(it) }
    }

    /** A vararg method `name(fixed…, T[])` that can absorb [args]: enough args for the fixed params and each
     *  fixed param accepts its arg. The trailing args (beyond the fixed ones) pack into the vararg array. Cached. */
    private fun findVarargMethod(cls: Class<*>, name: String, args: List<Any?>, static: Boolean): Method? {
        val cache = cacheFor(cls)
        val key = "v|$name|$static|${argShape(args)}"
        cache[key]?.let { InterpProfile.count("cacheHit"); return it.method }
        InterpProfile.count("cacheMiss")
        return findVarargMethodUncached(cls, name, args, static).also { cache[key] = MethodHolder(it) }
    }

    /** Invoke a vararg [m]: bind the fixed leading args, pack the remaining args into a fresh array of the
     *  vararg element type (boxing/unboxing handled by [java.lang.reflect.Array.set]), then call. */
    private fun invokeVararg(m: Method, receiver: Any?, args: List<Any?>, composable: List<Boolean>): Any? {
        val pc = m.parameterCount
        val fixed = pc - 1
        val componentType = m.parameterTypes[pc - 1].componentType
        val varargArray = java.lang.reflect.Array.newInstance(componentType, args.size - fixed)
        for (j in 0 until args.size - fixed) {
            val a = args[fixed + j]
            val v = (a as? InterpretedLambda)?.let { lam -> bindLambda(lam, componentType, composable.getOrElse(fixed + j) { false }, null) }
                ?: boxValueClassIfNeeded(a, componentType)
            java.lang.reflect.Array.set(varargArray, j, v)
        }
        val leading = bindArgs(m.parameterTypes.copyOfRange(0, fixed), args.subList(0, fixed), composable, m.genericParameterTypes.copyOfRange(0, fixed))
        val callArgs = arrayOfNulls<Any?>(pc)
        for (i in 0 until fixed) callArgs[i] = leading[i]
        callArgs[fixed] = varargArray
        runCatching { m.isAccessible = true }
        return m.invoke(receiver, *callArgs)
    }

    /** Whether [value]'s runtime type is a `kotlinx.coroutines.flow.Flow` — matched by interface NAME across the
     *  type hierarchy (no kotlinx dependency in interp-core), so a `StateFlow`/`SharedFlow`/custom flow all pass. */
    private fun isFlow(value: Any): Boolean {
        val seen = HashSet<Class<*>>()
        val queue = ArrayDeque<Class<*>>().apply { add(value.javaClass) }
        while (queue.isNotEmpty()) {
            val c = queue.removeFirst()
            if (!seen.add(c)) continue
            if (c.name == "kotlinx.coroutines.flow.Flow") return true
            c.superclass?.let { queue.add(it) }
            c.interfaces.forEach { queue.add(it) }
        }
        return false
    }

    // Via [loadClassAcross] so a nested class named by its DOTTED fqn (`a.b.Outer.Nested` — e.g. a bare-imported
    // `GridCells.Fixed`) resolves to its `$` binary name, and so the same loader chain the interpreter uses is
    // searched (the project-library loader first), not a single loader with the raw name.
    private fun loadClassOrNull(fqn: String): Class<*>? =
        loadClassAcross(fqn, initialize = false, preferred = loader)

    private fun loadClass(fqn: String): Class<*> =
        loadClassAcross(fqn, initialize = false, preferred = loader)
            ?: throw InterpreterException("cannot load class `$fqn`")

    private companion object {

        /** The `Flow.collect { }` terminal operators the coroutine bridge drives (inline extensions with no JVM
         *  method); routed to [SuspendBridge.collectFlow] when the receiver is a `Flow`. */
        val FLOW_COLLECT_NAMES = setOf("collect", "collectLatest")

    }
}

