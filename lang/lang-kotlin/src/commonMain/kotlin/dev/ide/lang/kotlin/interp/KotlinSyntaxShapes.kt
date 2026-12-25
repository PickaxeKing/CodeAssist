package dev.ide.lang.kotlin.interp

import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtDotQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtLabeledExpression
import dev.ide.kotlin.syntax.psi.KtLambdaExpression
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtParenthesizedExpression
import dev.ide.kotlin.syntax.psi.KtThisExpression
import dev.ide.kotlin.syntax.psi.KtTokens
import dev.ide.lang.kotlin.resolve.*

// Questions about a piece of Kotlin syntax that its text alone answers, and the operator names each token stands for.

internal fun unwrapParens(e: KtExpression?): KtExpression? =
    if (e is KtParenthesizedExpression) unwrapParens(e.expression) else e

/** Whether [e] is a bare, unlabeled `this` — the only subject that narrows the implicit receiver. A
 *  `this@Outer` names a specific entry in the receiver stack, which this narrowing does not track. */
internal fun isBareThis(e: KtExpression?): Boolean {
    val t = unwrapParens(e) as? KtThisExpression ?: return false
    return t.getLabelName() == null
}

internal fun isDottedNameChain(expr: KtExpression): Boolean = when (expr) {
    is KtNameReferenceExpression -> true
    is KtDotQualifiedExpression ->
        expr.selectorExpression is KtNameReferenceExpression && isDottedNameChain(expr.receiverExpression)
    else -> false
}

/** ASM surfaces stripped Java parameters as `p0`, `p1`, … — useless as named arguments and not validatable. */
internal fun isSyntheticParamName(n: String): Boolean = n.length >= 2 && n[0] == 'p' && n.drop(1).all { it.isDigit() }

/** Whether [fn] returns `Unit` — a block body with no explicit return type, or one declared `: Unit`. An
 *  expression body without an explicit type is treated as non-Unit (unknown), conservatively keeping it out
 *  of the Compose restartable/skippable path (a value-returning composable must always re-run). */
internal fun returnsUnit(fn: KtNamedFunction): Boolean =
    when (fn.typeReference?.text?.trim()) {
        null -> fn.hasBlockBody()
        "Unit", "kotlin.Unit" -> true
        else -> false
    }

/** The label a `this@X` can use to refer to [e]'s receiver: an explicit `label@ { }`, else the implicit
 *  label = the name of the function the lambda is an argument to (`SharedTransitionLayout { }` →
 *  "SharedTransitionLayout"). Null when neither applies (so `this` there stays innermost-scoped). */
internal fun lambdaLabel(e: KtLambdaExpression): String? {
    (e.parent as? KtLabeledExpression)?.getLabelName()?.let { return it }
    val call = generateSequence<KtElement>(e.parent) { it.parent }
        .takeWhile { it !is KtNamedFunction && (it === e.parent || it !is KtLambdaExpression) }
        .firstOrNull { it is KtCallExpression } as? KtCallExpression
    return (call?.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
}

/** The last expression of a `remember { … }` / `rememberSaveable { … }` trailing-lambda body (the value
 *  the call returns unchanged), or null when the delegate is not such a call. */
internal fun rememberLambdaBody(delegate: KtExpression): KtExpression? {
    val call = delegate as? KtCallExpression ?: return null
    val callee = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
    if (callee != "remember" && callee != "rememberSaveable") return null
    val lambda = call.lambdaArguments.lastOrNull()?.getLambdaExpression() ?: return null
    return lambda.bodyExpression?.statements?.lastOrNull()
}

internal fun parseChar(t: String): Char? {
    val inner = t.removePrefix("'").removeSuffix("'")
    return when {
        inner.length == 1 -> inner[0]
        inner == "\\n" -> '\n'; inner == "\\t" -> '\t'; inner == "\\r" -> '\r'
        inner == "\\'" -> '\''; inner == "\\\\" -> '\\'
        else -> null
    }
}

internal val ARITHMETIC = mapOf(
    KtTokens.PLUS to "plus", KtTokens.MINUS to "minus", KtTokens.MUL to "times",
    KtTokens.DIV to "div", KtTokens.PERC to "rem",
)

/** Augmented-assignment tokens → the arithmetic operator of the read-modify-write they desugar to. */
internal val AUGMENTED = mapOf(
    KtTokens.PLUSEQ to "plus", KtTokens.MINUSEQ to "minus", KtTokens.MULTEQ to "times",
    KtTokens.DIVEQ to "div", KtTokens.PERCEQ to "rem",
)

/** Augmented-assignment tokens → the IN-PLACE assign operator Kotlin prefers when the receiver defines one (a
 *  MutableList/Set/Map/Collection does — `MutableCollection.plusAssign`). Tried before the [AUGMENTED]
 *  read-modify-write, and the only legal form for a `val` collection. */
internal val ASSIGN_OP = mapOf(
    KtTokens.PLUSEQ to "plusAssign", KtTokens.MINUSEQ to "minusAssign", KtTokens.MULTEQ to "timesAssign",
    KtTokens.DIVEQ to "divAssign", KtTokens.PERCEQ to "remAssign",
)

internal val COMPARISON = mapOf(
    KtTokens.LT to "lt", KtTokens.GT to "gt", KtTokens.LTEQ to "le", KtTokens.GTEQ to "ge",
)

internal val EQUALITY = mapOf(
    KtTokens.EQEQ to "eq", KtTokens.EXCLEQ to "ne",
    KtTokens.EQEQEQ to "refeq", KtTokens.EXCLEQEQEQ to "refne", // `===` / `!==` referential identity
)

/** The coroutine/frame suspend functions the interpreter models as intrinsics (see [coroutineIntrinsicOwner]
 *  and the interpreter's `evalInlineIntrinsic`) — canonicalized to a coroutines/compose-runtime-owned Call so
 *  they run even when overload resolution is ambiguous or their owner isn't a facade. */
internal val COROUTINE_INTRINSICS = setOf(
    "delay", "yield", "withContext", "coroutineScope", "supervisorScope", "ensureActive",
    "withFrameNanos", "withFrameMillis",
)

/** `Flow.collect { }` terminal operators (inline extensions) the coroutine bridge drives. */
internal val FLOW_COLLECT_NAMES = setOf("collect", "collectLatest")

/** The collection/array iteration inline HOFs the interpreter models as intrinsics (`evalInlineIntrinsic`)
 *  — canonicalized to a CollectionsKt-owned EXTENSION Call so a composable-emitting loop body renders. */
internal val COLLECTION_FOREACH_NAMES = setOf("forEach", "forEachIndexed")

internal fun synthOperator(name: String) = ResolvedCallable.Library(
    displayName = name, ownerFqn = null, methodName = name, paramTypes = emptyList(),
    isStatic = false, isConstructor = false, isInline = false,
)

/** A synthetic MEMBER callee invoked reflectively on its runtime receiver by name (`contains`, `componentN`)
 *  — or routed to the interpreter's source-member dispatch when the receiver is a [SourceObject]. */
internal fun synthMember(name: String) = ResolvedCallable.Library(
    displayName = name, ownerFqn = null, methodName = name, paramTypes = emptyList(),
    isStatic = false, isConstructor = false, isInline = false,
)
