package dev.ide.interp

// What the interpreter asks its host for: running a lambda as a JVM object, suspending, and calling a composable. The
// Compose bridge (:interp-compose) implements these; plain Kotlin runs without them.

/**
 * An interpreted lambda value. When a lambda is passed to a library function, the dispatcher wraps this in a
 * JVM functional-interface proxy so the library can call back into the interpreter. Sharing the defining
 * activation's environment, it reads/writes captured variables directly.
 */
interface InterpretedLambda {
    val paramCount: Int

    /**
     * Run the lambda for a call that ORIGINATES IN LIBRARY CODE — a JVM proxy handed to `Canvas`/`Layout`/a
     * `Comparator` — rather than one the interpreter drives itself.
     *
     * What differs is the meaning of a NON-LOCAL `return`. Inside an interpreter-driven inline lambda
     * (`xs.forEach { return x }`) it must keep propagating: the enclosing interpreted function is still on
     * the stack and is exactly what it returns from. Across a proxy there is no interpreted frame left to
     * unwind to — the frames above are the library's — so propagating only escapes into the host and takes
     * out whatever was being rendered. Ending the lambda is what the compiled, inlined code would have done.
     *
     * Defaults to [invoke]; only the interpreter's own closure needs to tell the two apart.
     */
    fun invokeFromLibrary(args: List<Any?>): Any? = invoke(args)

    /** The declared parameter names, when known — a lowered LOCAL FUNCTION carries them, so a call using NAMED
     *  arguments (`g(b = 1, a = 5)`) can be reordered into declared order before [invoke]. Empty means unknown
     *  (an ordinary lambda), and the call binds positionally. */
    val paramNames: List<String> get() = emptyList()
    fun invoke(args: List<Any?>): Any?

    /**
     * Run a suspend lambda whose body is `{ <synchronous statements…>, <trailing suspend call> }` as a REAL
     * coroutine of [continuation] (the caller's own): the prefix runs synchronously on THIS thread, then the
     * trailing suspend call is invoked with [continuation] and its raw result returned — so the real suspend
     * function (e.g. `detectDragGestures`) becomes the CALLER'S coroutine instead of a detached one blocked on a
     * background fiber. This is what lets an interpreted `pointerInput { }` block be the pointer node's own
     * coroutine, so Compose actually delivers pointer events to it. Returns [NOT_TAIL_SUSPENDABLE] when the body
     * isn't that shape (a prefix suspend call — which running inline would BLOCK — or no trailing suspend call),
     * so the caller falls back to the fiber path. Default: not supported.
     */
    fun invokeSuspendTail(args: List<Any?>, continuation: kotlin.coroutines.Continuation<Any?>): Any? = NOT_TAIL_SUSPENDABLE

    companion object {
        /** Sentinel from [invokeSuspendTail] meaning "this body can't be run as a tail-suspend coroutine". */
        val NOT_TAIL_SUSPENDABLE: Any = Any()
    }
}

/**
 * The host's strategy for turning an interpreted [InterpretedLambda] into a JVM functional-interface proxy of
 * [functionalInterface] when it's passed to a library call. [composableParam] is true when the target
 * parameter's Kotlin type is `@Composable` (a Compose content slot) — the Compose bridge uses it to thread a
 * `Composer` into the lambda even when the callee itself isn't composable (e.g. `LazyListScope.items { … }`).
 * Returning null falls back to [ReflectiveDispatcher]'s plain proxy.
 */
fun interface LambdaProxyStrategy {
    /** [returnValueClass] is the lambda's value-class RETURN type (e.g. `IntOffset` for a `Density.() -> IntOffset`
     *  `Modifier.offset { }` block), or null when the return isn't a value class — the proxy BOXES the
     *  interpreter's unboxed result so the compiled callee's cast to the value class succeeds. */
    fun proxyOrNull(lambda: InterpretedLambda, functionalInterface: Class<*>, composableParam: Boolean, returnValueClass: Class<*>?): Any?
}

/**
 * The host's strategy for realizing an interpreted `object : SomeClass() { }` (a [SourceObject]) as a real
 * generated SUBCLASS of the library [superClass] it extends, when the object is passed to library code that
 * expects that class. A [java.lang.reflect.Proxy] can only implement interfaces, so a class-extending anonymous
 * object needs bytecode generation (ASM on the JVM, dex on Android) — which lives outside interp-core. The
 * generated subclass's overridden methods (those whose name is in [overriddenMethods]) route to [invoker]
 * (method name + args → result); the rest keep the real superclass behaviour. Returns null when it can't
 * generate one (a final class, no accessible constructor, unsupported shape) — the honest boundary then stands.
 */
fun interface ClassProxyFactory {
    fun proxyOrNull(
        interpretedObject: Any,
        superClass: Class<*>,
        interfaces: List<Class<*>>,
        overriddenMethods: Set<String>,
        invoker: (String, List<Any?>) -> Any?,
    ): Any?
}

/**
 * Host strategy for running an interpreted `suspend` lambda (a `LaunchedEffect { }` / `rememberCoroutineScope()
 * .launch { }` block, a `pointerInput` handler) as a REAL, cancellable coroutine. Without it a suspend block is
 * run synchronously on the CALLER thread (the composition/main thread) with any suspend call best-effort/failed
 * — so `while (!done) { delay(…); … }` becomes a busy loop that hangs the app. The bridge runs [lambda] OFF the
 * caller thread and resumes the caller's [kotlin.coroutines.Continuation] when it finishes, so the caller
 * coroutine actually suspends. [args] is the full JVM invoke argument list — its LAST element is the
 * Continuation; the value/receiver params precede it. Returns the `COROUTINE_SUSPENDED` marker (so the caller
 * suspends); null falls back to the built-in best-effort synchronous run.
 */
interface SuspendBridge {
    fun runSuspending(lambda: InterpretedLambda, args: List<Any?>): Any?

    /**
     * Drive `flow.collect { action }` (and `collectLatest`) — the collect extension is `inline` (→ a
     * `FlowCollector` with a suspend `emit`), so the interpreter can't invoke it reflectively. Called on the
     * bridge's managed background thread with the runtime [flow] and the interpreted collector [action]; runs the
     * collection to completion (or until the coroutine is cancelled, for an endless `StateFlow`), invoking
     * [action] with each emitted value. Blocks the calling (bridge) thread — safe because it is a background
     * thread, and cancellation interrupts it. Returns Unit.
     */
    fun collectFlow(flow: Any, action: InterpretedLambda): Any?
}

/**
 * Marks the current thread as executing an interpreted `suspend` block under a [SuspendBridge] — so a suspend
 * intrinsic that must BLOCK (the `delay` sleep) does so only on the bridge's managed background thread, never on
 * the caller/main thread (where it would freeze the UI). Outside a managed context those intrinsics refuse to
 * block (they throw, degrading to the old best-effort behavior). Thread-local because the bridge runs each block
 * on its own coroutine thread.
 */
object SuspendContext {
    private val active = ThreadLocal.withInitial { false }
    private val suspends = ThreadLocal.withInitial { 0L }
    val isActive: Boolean get() = active.get()
    fun <T> runManaged(block: () -> T): T {
        active.set(true)
        try {
            return block()
        } finally {
            active.set(false)
        }
    }

    /** A per-thread count of real suspensions performed by interpreted code (a `delay`). The loop guard reads it
     *  to tell a COOPERATIVE loop (one that actually suspends each pass — a `delay`-driven timer that runs a long
     *  wall-clock time but isn't runaway) from a BUSY one (which never suspends and must be bounded). */
    fun suspendTicks(): Long = suspends.get()
    fun markSuspended() { suspends.set(suspends.get() + 1) }
}

/**
 * The seam for invoking an interpreted **composable** function body. The interpreter calls this instead of
 * running the body directly when a source callee is `@Composable`, so the Compose host (`interp-compose`)
 * can wrap the body in a restart group and register a recomposition that re-runs [body] — re-implementing
 * the compiler plugin's `startRestartGroup … endRestartGroup().updateScope { … }` at interpretation time,
 * against the real runtime. The default (no host) just runs the body once.
 *
 * [restartable] is true for a `Unit`-returning composable (the only shape the compiler makes skippable); when
 * it is set and none of [args] (the call's already-evaluated argument values) changed since the last
 * composition, the host may skip [body] entirely (`composer.skipToGroupEnd()`) instead of re-interpreting the
 * whole subtree — the `$changed` fast path. A non-restartable composable always runs [body] (its result is
 * needed), and [args] is ignored.
 *
 * [force] overrides the skip for THIS invocation: the callee's body CHANGED since the last render (a live edit),
 * so it must re-run even if its args are unchanged — otherwise the `$changed` fast path would keep the stale
 * body. Only the immediate call is forced; a later state-driven recomposition of the same group is not (an edit
 * is a one-shot). This is what makes incremental live-edit correct: unchanged functions still skip (state
 * preserved), the edited one re-runs.
 */
fun interface ComposableInvoker {
    fun invokeComposable(callSiteKey: Int, restartable: Boolean, force: Boolean, args: List<Any?>, body: () -> Any?): Any?
}
