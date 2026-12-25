package dev.ide.lang.kotlin.interp

import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtLabeledExpression
import dev.ide.kotlin.syntax.psi.KtLambdaArgument
import dev.ide.kotlin.syntax.psi.KtLambdaExpression
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtValueArgument
import dev.ide.lang.kotlin.resolve.*
import dev.ide.lang.kotlin.symbols.KotlinSymbol
import dev.ide.lang.kotlin.symbols.KotlinType
import dev.ide.lang.resolve.Modifier
import dev.ide.lang.resolve.SymbolKind

// Telling the candidates of one call apart, as far as that needs only the candidates and the arguments: which parameter
// an argument binds to, whether the call supplies what is required, and when two candidates are the same callable. The
// ladder that ranks them, with type inference and scopes, is [KotlinTreeResolver]'s chooseCallee.

/** The declared parameter index each value argument binds to: a named arg by its name, a trailing lambda to
 *  the last parameter (Kotlin's trailing-lambda rule), the rest filled left-to-right. Null if a named arg
 *  doesn't match any declared parameter name (so the candidate can't accept this call). */
internal fun bindIndices(callee: KotlinSymbol, valueArgs: List<KtValueArgument>): IntArray? {
    val names = callee.paramNames
    val paramCount = maxOf(callee.paramTypes.size, names.size)
    val vararg = callee.varargParamIndex
    val trailingLambda = valueArgs.lastOrNull() is KtLambdaArgument
    val result = IntArray(valueArgs.size)
    var nextPositional = 0
    for ((i, va) in valueArgs.withIndex()) {
        val name = va.getArgumentName()?.asName?.identifier
        val idx = when {
            name != null -> names.indexOf(name).also { if (it < 0) return null }
            trailingLambda && i == valueArgs.lastIndex -> paramCount - 1
            // Once positional binding reaches the vararg parameter, every remaining positional arg binds to
            // it (a vararg absorbs the tail); `nextPositional` stops advancing.
            vararg in 0..nextPositional -> vararg
            else -> nextPositional++
        }
        if (idx !in 0 until paramCount) return null
        result[i] = idx
    }
    return result
}

/** Whether every declared parameter the call does NOT supply is optional — defaulted, the vararg, or (for a
 *  suspend/composable callee) a synthetic trailing param the ABI fills — Kotlin's applicability rule. An
 *  overload with an UNBOUND, non-defaulted value parameter is not a candidate for this call (e.g. Material3's
 *  clickable `Card(onClick, …)` for a plain `Card { }`: its required `onClick` is unfilled). Backs off
 *  (returns true) when defaults are UNKNOWN (`paramHasDefault` empty — Java bytecode / an old cache), so a
 *  rejection is never guessed. */
internal fun requiredParamsSatisfied(callee: KotlinSymbol, valueArgs: List<KtValueArgument>): Boolean {
    val defaults = callee.paramHasDefault
    if (defaults.isEmpty()) return true // unknown → never guess a rejection
    val bound = bindIndices(callee, valueArgs) ?: return false
    val boundSet = bound.toHashSet()
    return defaults.indices.all { i ->
        i in boundSet || i == callee.varargParamIndex || defaults[i]
    }
}

/** Whether [a] and [b] bind every SUPPLIED argument to a parameter of a compatible type — so the call site
 *  can't distinguish them (they differ only in parameters this call doesn't supply). Each arg's bound
 *  parameter (named → by name, positional/trailing-lambda → by position) is compared by qualified name, with
 *  a null / type-parameter slot treated as compatible. Used to collapse defaulted-param-only overload pairs
 *  (Material3's two `SuggestionChip`s) WITHOUT collapsing a genuine overload set (whose supplied arg binds to
 *  different concrete types, making this false). */
internal fun boundParamsAgree(a: KotlinSymbol, b: KotlinSymbol, valueArgs: List<KtValueArgument>): Boolean {
    val ia = bindIndices(a, valueArgs) ?: return false
    val ib = bindIndices(b, valueArgs) ?: return false
    return valueArgs.indices.all { i ->
        val pa = a.paramTypes.getOrNull(ia[i]) as? KotlinType
        val pb = b.paramTypes.getOrNull(ib[i]) as? KotlinType
        pa == null || pb == null || pa.isTypeParameter || pb.isTypeParameter || pa.qualifiedName == pb.qualifiedName
    }
}

/** Whether two candidates are the same callable shape (so they may be collapsed rather than read as an
 *  ambiguity): same kind, name, parameter count and vararg position, with each parameter slot pairwise
 *  compatible — equal qualified names, or at least one side an unresolved type-parameter / unknown type. */
internal fun sameCallableShape(a: KotlinSymbol, b: KotlinSymbol): Boolean {
    if (a.kind != b.kind || a.name != b.name) return false
    if (a.paramTypes.size != b.paramTypes.size) return false
    if (a.varargParamIndex != b.varargParamIndex) return false
    return a.paramTypes.indices.all { i ->
        val pa = a.paramTypes[i] as? KotlinType
        val pb = b.paramTypes[i] as? KotlinType
        pa == null || pb == null || pa.isTypeParameter || pb.isTypeParameter || pa.qualifiedName == pb.qualifiedName
    }
}

/** Whether every (inferred) argument type is assignable to — or, when [exact], equal to — the type of the
 *  parameter it binds to. Unknown arg/param types don't disqualify (we never guess a rejection). */
/** Whether [e] is a lambda / anonymous-function argument (`{ … }` or `fun(x) = …`) — the arg forms that bind
 *  to a function-typed parameter and cannot bind to a plain value type. */
internal fun isLambdaArg(e: KtExpression?): Boolean = when (e) {
    is KtLambdaExpression -> true
    is KtNamedFunction -> e.name == null
    is KtLabeledExpression -> isLambdaArg(e.baseExpression)
    else -> false
}

/** Whether [t] is a function type — `kotlin.FunctionN`, a suspend function type, or a receiver/extension
 *  function type (`Density.() -> Float`) — the only parameter kind a bare lambda argument binds to. */
internal fun isFunctionType(t: KotlinType): Boolean =
    t.isExtensionFunctionType ||
        t.qualifiedName.startsWith("kotlin.Function") ||
        t.qualifiedName.startsWith("kotlin.coroutines.SuspendFunction")

/** Among applicable overloads [cands], prefer those whose parameter at each LAMBDA-argument position is a
 *  function type — so `f(width = { … })` picks the `Density.() -> Float` overload over the `Float` one. Falls
 *  back to [cands] unchanged when the call has no lambda args or no candidate qualifies (never rejects the
 *  only option — e.g. a lambda SAM-converted to a Java functional interface). */
internal fun preferFunctionParamsForLambdaArgs(cands: List<KotlinSymbol>, valueArgs: List<KtValueArgument>): List<KotlinSymbol> {
    val lambdaIdx = valueArgs.indices.filter { isLambdaArg(valueArgs[it].getArgumentExpression()) }
    if (lambdaIdx.isEmpty() || cands.size <= 1) return cands
    return cands.filter { c ->
        val idxs = bindIndices(c, valueArgs) ?: return@filter false
        lambdaIdx.all { i ->
            val pt = c.paramTypes.getOrNull(idxs[i]) as? KotlinType
            pt == null || pt.isTypeParameter || isFunctionType(pt)
        }
    }.ifEmpty { cands }
}

/** Among single-parameter operator [candidates], the one whose parameter accepts [argType] most
 *  specifically: a candidate with a CONCRETE parameter type the argument is assignable to beats one whose
 *  parameter is a bare type parameter (which accepts anything, like `plus(element: T)`), and an exact type match
 *  beats a supertype. With no argument type (or one candidate) the first candidate stands, as before. */
internal fun pickOperatorOverload(candidates: List<KotlinSymbol>, argType: KotlinType?): KotlinSymbol? {
    if (candidates.size <= 1 || argType == null) return candidates.firstOrNull()
    fun param(c: KotlinSymbol) = c.paramTypes.firstOrNull() as? KotlinType
    val accepting = candidates.filter { c ->
        val pt = param(c) ?: return@filter true
        pt.isTypeParameter || runCatching { pt.isAssignableFrom(argType) }.getOrDefault(false)
    }
    val concrete = accepting.filter { c -> param(c)?.isTypeParameter == false }
    return concrete.firstOrNull { param(it)?.qualifiedName == argType.qualifiedName }
        ?: concrete.firstOrNull()
        ?: accepting.firstOrNull()
        ?: candidates.first()
}

/**
 * A tie among BINARY (library) overloads of the SAME method on the SAME owner that static resolution can't
 * narrow — typically a Java overload set (`Intent.putExtra(String, String)` / `(String, CharSequence)` /
 * `(String, Serializable)`) whose parameter types are JVM FQNs the argument's Kotlin type doesn't line up
 * with, or an overload set with no most-specific member. Every candidate shares owner + name, so the runtime
 * reflective dispatcher re-resolves the overload from the ACTUAL argument values (it looks a member up by
 * name + arg types and ignores the callee's declared parameter types). Return one deterministically and defer,
 * rather than failing the whole preview with an "unresolved/ambiguous call". Gated so a source / extension /
 * mixed-owner set — which the interpreter CANNOT re-resolve reflectively — is still rejected as before.
 */
internal fun deferToRuntimeMember(candidates: List<KotlinSymbol>): KotlinSymbol? {
    if (candidates.size < 2) return null
    val first = candidates.first()
    if (first.kind != SymbolKind.METHOD) return null
    val owner = first.declaringClassFqn ?: return null
    // Defer a homogeneous BINARY overload set on ONE owner to the runtime dispatcher, which re-resolves the
    // overload from the ACTUAL argument values. This covers a plain member set (`Intent.putExtra(String, …)`)
    // AND a LIBRARY extension set on a single facade (`kotlin.text.StringsKt.contains`/`isBlank`, whose 9
    // `contains` / 2 `isBlank` overloads share the `StringsKt` facade): the interpreter invokes such an
    // extension statically with the receiver as arg 0, so it re-resolves reflectively just the same. Without
    // this, a statically-ambiguous stdlib String extension (`recv.contains(x)`) fails the WHOLE preview with
    // "unresolved/ambiguous call". A SOURCE callable (interpreted — needs the exact declaration) or a
    // mixed-owner set can't be re-resolved this way, so it stays rejected. All candidates must agree on
    // extension-ness so an odd member/extension mix (which the interpreter would dispatch differently) isn't
    // silently collapsed to one shape.
    val homogeneous = candidates.all {
        !it.origin.fromSource && it.kind == SymbolKind.METHOD &&
            it.name == first.name && it.declaringClassFqn == owner && it.isExtension == first.isExtension
    }
    return if (homogeneous) first else null
}

internal fun toCallable(sym: KotlinSymbol): ResolvedCallable {
    val isCtor = sym.kind == SymbolKind.CONSTRUCTOR
    if (sym.origin.fromSource) {
        val owner = sym.owner?.name ?: sym.packageName ?: ""
        return ResolvedCallable.Source(
            displayName = sym.name,
            declId = "$owner.${sym.name}/${sym.paramTypes.size}",
            paramNames = sym.paramNames,
            isConstructor = isCtor,
            isComposable = sym.isComposable,
            typeParameterNames = sym.typeParameters,
            isSuspend = sym.isSuspend,
        )
    }
    val ownerFqn = sym.declaringClassFqn ?: sym.packageName ?: sym.owner?.name
    return ResolvedCallable.Library(
        displayName = sym.name,
        ownerFqn = ownerFqn,
        methodName = if (isCtor) "<init>" else sym.name,
        paramTypes = sym.paramTypes.map { it as? KotlinType },
        isStatic = Modifier.STATIC in sym.modifiers,
        isConstructor = isCtor,
        isInline = sym.isInline,
        isComposable = sym.isComposable,
        descriptorPrecise = sym.declaringClassFqn != null,
        paramNames = sym.paramNames,
        varargParamIndex = sym.varargParamIndex,
        typeParameterNames = sym.typeParameters,
        isSuspend = sym.isSuspend,
    )
}
