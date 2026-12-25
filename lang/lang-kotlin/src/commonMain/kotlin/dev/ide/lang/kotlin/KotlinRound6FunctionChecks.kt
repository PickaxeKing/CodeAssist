package dev.ide.lang.kotlin

import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtClassBody
import dev.ide.kotlin.syntax.psi.KtClassOrObject
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtEnumEntry
import dev.ide.kotlin.syntax.psi.KtFile
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtNullableType
import dev.ide.kotlin.syntax.psi.KtProperty
import dev.ide.kotlin.syntax.psi.KtPropertyAccessor
import dev.ide.kotlin.syntax.psi.KtReturnExpression
import dev.ide.kotlin.syntax.psi.KtFunctionLiteral
import dev.ide.kotlin.syntax.psi.KtLambdaExpression
import dev.ide.kotlin.syntax.psi.KtParameter
import dev.ide.kotlin.syntax.psi.KtClass
import dev.ide.kotlin.syntax.psi.KtTokens
import dev.ide.kotlin.syntax.psi.KtTypeAlias
import dev.ide.kotlin.syntax.psi.KtTypeElement
import dev.ide.kotlin.syntax.psi.KtUserType
import dev.ide.lang.dom.Diagnostic
import dev.ide.lang.dom.Severity
import dev.ide.lang.dom.TextRange
import dev.ide.lang.kotlin.resolve.KotlinResolver
import dev.ide.lang.kotlin.resolve.inferType
import dev.ide.lang.kotlin.resolve.calleeFunctionOf

// Round 6 of the K2 ports (see KotlinRound6PortedChecks.kt): functions, inline parameters, operators and `when`.

// --- FirReturnSyntaxAndLabelChecker (expression bodies) ---

/**
 * RETURN_IN_FUNCTION_WITH_EXPRESSION_BODY_AND_IMPLICIT_TYPE: a `return` leaving a named function that has an
 * expression body and no declared return type (`fun f() = run { return 1 }`), whose type the return would have
 * to take part in inferring. Reported only when the way out crosses nothing but lambdas not shown to be left
 * un-inlined; a local function, a class or a stored lambda on the way is RETURN_NOT_ALLOWED instead.
 */
internal fun KotlinSemanticChecks.returnInExpressionBodyWithImplicitType(ret: KtReturnExpression, resolver: KotlinResolver?): Diagnostic? {
    if (ret.containingFile.name.endsWith(".kts")) return null
    val target = KotlinStructuralChecks.returnTarget(ret) as? KtNamedFunction ?: return null
    if (target.name == null || target.hasBlockBody() || target.typeReference != null) return null
    if (target.bodyExpression == null) return null
    var node = ret.parent
    while (node != null && node !== target) {
        when (node) {
            is KtFunctionLiteral -> {
                val lambda = node.parent as? KtLambdaExpression ?: return null
                if (lambdaNotInlined(lambda, resolver)) return null
            }
            is KtNamedFunction, is KtPropertyAccessor, is KtClassOrObject, is KtParameter, is KtProperty -> return null
            else -> {}
        }
        node = node.parent
    }
    if (node !== target) return null
    val start = ret.textRange.startOffset
    val end = ret.getTargetLabel()?.textRange?.endOffset ?: (start + "return".length)
    return Diagnostic(
        TextRange(start, end), Severity.ERROR,
        "Returns are prohibited in functions with an expression body and an implicit return type. Specify the return type explicitly.",
        KotlinDiagnosticCodes.RETURN_IN_FUNCTION_WITH_EXPRESSION_BODY_AND_IMPLICIT_TYPE,
    )
}

// --- FirIncDecChecker-style operator result ---

/**
 * INC_DEC_SHOULD_NOT_RETURN_UNIT: `x++` / `--x` resolving to an `inc`/`dec` of a project class that returns
 * `Unit`, whose result would be assigned back to `x`. Judged only when every candidate is a member of that class
 * declared in source and no extension of the name competes.
 */
internal fun KotlinSemanticChecks.incDecReturningUnit(e: KtExpression, resolver: KotlinResolver): Diagnostic? {
    val (token, operand, opRef) = when (e) {
        is dev.ide.kotlin.syntax.psi.KtPostfixExpression -> Triple(e.operationToken, e.baseExpression, e.operationReference)
        is dev.ide.kotlin.syntax.psi.KtPrefixExpression -> Triple(e.operationToken, e.baseExpression, e.operationReference)
        else -> return null
    }
    val name = when (token) {
        KtTokens.PLUSPLUS -> "inc"
        KtTokens.MINUSMINUS -> "dec"
        else -> return null
    }
    operand ?: return null
    val t = resolver.inferType(operand) ?: return null
    if (t.isTypeParameter || t.nullable) return null
    val fqn = t.qualifiedName
    if (service.sourceClass(fqn) == null || !service.supertypeClosureKnown(fqn)) return null
    val members = service.ownAndInheritedMembers(fqn).filter { it.name == name }
    if (members.isEmpty() || members.any { it.kind != dev.ide.lang.resolve.SymbolKind.METHOD }) return null
    val candidates = members.filter { it.paramTypes.isEmpty() }
    if (candidates.isEmpty()) return null
    for (c in candidates) {
        if (!c.origin.fromSource) return null
        val fn = (c.declaration() as? dev.ide.lang.kotlin.parse.KotlinDomNode)?.psi as? KtNamedFunction ?: return null
        if (!fn.hasModifier(KtTokens.OPERATOR_KEYWORD) || fn.receiverTypeReference != null) return null
        val declared = fn.typeReference?.text?.filterNot(Char::isWhitespace)
        val returnsUnit = declared == "Unit" || declared == "kotlin.Unit" || (declared == null && fn.hasBlockBody())
        if (!returnsUnit) return null
    }
    if (service.extensionsFor(fqn, t.typeArguments, namePrefix = name, exactName = true).any { it.name == name }) return null
    return error(opRef, "Functions inc(), dec() shouldn't return Unit to be used by operators ++, --", KotlinDiagnosticCodes.INC_DEC_SHOULD_NOT_RETURN_UNIT)
}

/** NOT_YET_SUPPORTED_LOCAL_INLINE_FUNCTION: an `inline` function declared in a block. */
internal fun localInlineFunction(fn: KtNamedFunction): Diagnostic? {
    if (fn.parent !is dev.ide.kotlin.syntax.psi.KtBlockExpression) return null
    val kw = fn.modifierList?.getModifier(KtTokens.INLINE_KEYWORD) ?: return null
    return error(kw, "Local inline functions are not yet supported", KotlinDiagnosticCodes.LOCAL_DECLARATION_SHAPE)
}

/** ILLEGAL_DECLARATION_IN_WHEN_SUBJECT: a `when` subject declared as anything but `val name = value`: a `var`, no
 *  initializer, a delegate, or a destructuring. */
internal fun illegalWhenSubject(w: dev.ide.kotlin.syntax.psi.KtWhenExpression): Diagnostic? {
    var c = w.firstChild
    while (c != null && c !is dev.ide.kotlin.syntax.psi.KtWhenEntry) {
        when (c) {
            is KtProperty -> {
                if (c.receiverTypeReference != null) return null
                val bad = c.isVar || c.initializer == null || c.hasDelegate()
                return if (bad) error(c, "Illegal variable declaration in 'when' subject", KotlinDiagnosticCodes.ILLEGAL_DECLARATION_IN_WHEN_SUBJECT) else null
            }
            is dev.ide.kotlin.syntax.psi.KtDestructuringDeclaration ->
                return error(c, "Illegal variable declaration in 'when' subject", KotlinDiagnosticCodes.ILLEGAL_DECLARATION_IN_WHEN_SUBJECT)
            else -> {}
        }
        c = c.nextSibling
    }
    return null
}

// --- FirInlineDeclarationChecker.checkRecursion ---

/** RECURSION_IN_INLINE: an inline function calling itself, whose body would be inlined into itself forever.
 *  Only a call the resolver binds to the very declaration that encloses it. */
internal fun recursionInInline(call: KtCallExpression, resolver: KotlinResolver): Diagnostic? {
    val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
    val name = callee.getReferencedName()
    var fn: KtElement? = call.parent
    while (fn != null && !(fn is KtNamedFunction && fn.name != null && (fn.parent is KtFile || fn.parent is KtClassBody))) {
        if (fn is KtClassOrObject) return null
        fn = fn.parent
    }
    val host = fn as? KtNamedFunction ?: return null
    if (host.name != name || !host.hasModifier(KtTokens.INLINE_KEYWORD)) return null
    val target = runCatching { resolver.calleeFunctionOf(call) }.getOrNull() ?: return null
    val psi = (target.declaration() as? dev.ide.lang.kotlin.parse.KotlinDomNode)?.psi ?: return null
    if (psi !== host) return null
    return error(callee, "Inline function '$name' cannot be recursive", KotlinDiagnosticCodes.RECURSION_IN_INLINE)
}

// --- anonymous functions ---

/** ANONYMOUS_SUSPEND_FUNCTION: `suspend fun() {}`, an anonymous function cannot be declared `suspend`. */
internal fun anonymousSuspendFunction(fn: KtNamedFunction): Diagnostic? {
    if (fn.name != null) return null
    val kw = fn.modifierList?.getModifier(KtTokens.SUSPEND_KEYWORD) ?: return null
    return error(kw, "Anonymous suspend functions are prohibited", KotlinDiagnosticCodes.ANONYMOUS_SUSPEND_FUNCTION)
}

// --- FirInlineDeclarationChecker (parameter modifiers) ---

/**
 * ILLEGAL_INLINE_PARAMETER_MODIFIER: `noinline` / `crossinline` on a parameter of a function that is not `inline`,
 * or on one whose type is not a function type (`noinline x: Int`, a class implementing a function type). A
 * typealias or a type parameter as the type is given the benefit of the doubt.
 */
internal fun illegalInlineParameterModifier(p: dev.ide.kotlin.syntax.psi.KtParameter): List<Diagnostic> {
    val ml = p.modifierList ?: return emptyList()
    val mods = listOfNotNull(ml.getModifier(KtTokens.NOINLINE_KEYWORD), ml.getModifier(KtTokens.CROSSINLINE_KEYWORD))
    if (mods.isEmpty() || mods.size == 2) return emptyList() // both together is INCOMPATIBLE_MODIFIERS
    val fn = p.parent?.parent as? KtNamedFunction ?: return emptyList()
    if (fn.hasModifier(KtTokens.EXPECT_KEYWORD) || fn.hasModifier(KtTokens.ACTUAL_KEYWORD) || fn.hasModifier(KtTokens.EXTERNAL_KEYWORD)) return emptyList()
    val illegal = if (!fn.hasModifier(KtTokens.INLINE_KEYWORD)) true else {
        var el = p.typeReference?.typeElement
        while (el is KtNullableType) el = el.innerType
        when (el) {
            is dev.ide.kotlin.syntax.psi.KtFunctionType -> false
            is KtUserType -> {
                val name = el.referencedName
                when {
                    name == null || el.qualifier != null -> false
                    FUNCTION_TYPE_NAME.matches(name) -> false
                    fn.typeParameters.any { it.name == name } -> false
                    p.containingKtFile.declarations.any { it is KtTypeAlias && it.name == name } -> false
                    // A class of this file, or a builtin value type nothing here redeclares, is no function type.
                    fileDeclaresClass(p.containingKtFile, name) -> true
                    name in PLAIN_VALUE_TYPE_NAMES && !declaresClassifier(p.containingKtFile, name) -> true
                    else -> false
                }
            }
            else -> false
        }
    }
    if (!illegal) return emptyList()
    return mods.map { error(it, "Modifier '${it.text}' is allowed only for function parameters of an inline function", KotlinDiagnosticCodes.ILLEGAL_INLINE_PARAMETER_MODIFIER) }
}

internal val PLAIN_VALUE_TYPE_NAMES = setOf("String", "Int", "Long", "Short", "Byte", "Double", "Float", "Char", "Boolean", "Any", "Unit", "Number")

private val FUNCTION_TYPE_NAME = Regex("""(Suspend)?Function\d+|KFunction\d*|KSuspendFunction\d+""")

// --- assignment operators ---

/**
 * ASSIGNMENT_OPERATOR_SHOULD_RETURN_UNIT: `c += x` resolving to a `plusAssign` (or another `xAssign`) of a project
 * class declared to return something other than `Unit`. Judged only when the class offers no `plus` the compiler
 * could pick instead, every candidate is its own member declared in source, and no extension competes.
 */
internal fun KotlinSemanticChecks.assignmentOperatorReturningValue(e: dev.ide.kotlin.syntax.psi.KtBinaryExpression, resolver: KotlinResolver): Diagnostic? {
    val (assignName, plainName) = when (e.operationToken) {
        KtTokens.PLUSEQ -> "plusAssign" to "plus"
        KtTokens.MINUSEQ -> "minusAssign" to "minus"
        KtTokens.MULTEQ -> "timesAssign" to "times"
        KtTokens.DIVEQ -> "divAssign" to "div"
        KtTokens.PERCEQ -> "remAssign" to "rem"
        else -> return null
    }
    val left = e.left ?: return null
    e.right ?: return null
    val t = resolver.inferType(left) ?: return null
    if (t.isTypeParameter || t.nullable) return null
    val fqn = t.qualifiedName
    if (service.sourceClass(fqn) == null || !service.supertypeClosureKnown(fqn)) return null
    val members = service.ownAndInheritedMembers(fqn)
    if (members.any { it.name == plainName }) return null
    val candidates = members.filter { it.name == assignName }
    if (candidates.isEmpty() || candidates.any { it.kind != dev.ide.lang.resolve.SymbolKind.METHOD || it.paramTypes.size != 1 }) return null
    for (c in candidates) {
        if (!c.origin.fromSource) return null
        val fn = (c.declaration() as? dev.ide.lang.kotlin.parse.KotlinDomNode)?.psi as? KtNamedFunction ?: return null
        if (fn.receiverTypeReference != null || !fn.hasModifier(KtTokens.OPERATOR_KEYWORD)) return null
        val declared = fn.typeReference?.text?.filterNot(Char::isWhitespace) ?: return null
        if (declared == "Unit" || declared == "kotlin.Unit") return null
    }
    for (n in listOf(assignName, plainName)) {
        if (service.extensionsFor(fqn, t.typeArguments, namePrefix = n, exactName = true).any { it.name == n }) return null
    }
    return error(e.operationReference, "Function '$assignName' should return Unit to be used by corresponding operator", KotlinDiagnosticCodes.ASSIGNMENT_OPERATOR_SHOULD_RETURN_UNIT)
}

/** NON_MEMBER_FUNCTION_NO_BODY for an anonymous function written without a body (`val f = fun ()`). */
internal fun anonymousFunctionWithoutBody(fn: KtNamedFunction): Diagnostic? {
    if (fn.name != null || fn.bodyExpression != null) return null
    if (fn.parent is KtClassBody || fn.parent is KtFile) return null
    return error(fn, "Function 'anonymous' must have a body", KotlinDiagnosticCodes.NON_MEMBER_FUNCTION_NO_BODY)
}

/** NULLABLE_INLINE_PARAMETER: an inline function's parameter of a nullable function type that is not `noinline`
 *  (`p: (() -> Unit)?`, `Function1<Int, Int>?`, or a typealias of this file to one). */
internal fun nullableInlineParameter(fn: KtNamedFunction): List<Diagnostic> {
    if (!fn.hasModifier(KtTokens.INLINE_KEYWORD) || fn.name == null) return emptyList()
    val file = fn.containingKtFile
    fun nullableFunctionType(el: KtTypeElement?, depth: Int): Boolean {
        if (depth > 3) return false
        if (el is KtNullableType) {
            // `(() -> Unit)?`: the parentheses come before the type among the children.
            fun innerOf(n: KtNullableType): KtTypeElement? = n.innerType ?: n.children.firstOrNull { it is KtTypeElement } as? KtTypeElement
            var inner = innerOf(el)
            while (inner is KtNullableType) inner = innerOf(inner)
            return when (inner) {
                is dev.ide.kotlin.syntax.psi.KtFunctionType -> true
                is KtUserType -> inner.qualifier == null && inner.referencedName?.let { FUNCTION_N_NAME.matches(it) } == true &&
                    !declaresClassifier(file, inner.referencedName!!)
                else -> false
            }
        }
        val user = el as? KtUserType ?: return false
        if (user.qualifier != null || user.typeArgumentList != null) return false
        val alias = file.declarations.filterIsInstance<KtTypeAlias>().singleOrNull { it.name == user.referencedName } ?: return false
        if (alias.typeParameters.isNotEmpty()) return false
        return nullableFunctionType(alias.typeReference?.typeElement, depth + 1)
    }
    return fn.valueParameters.filter { p ->
        !p.hasModifier(KtTokens.NOINLINE_KEYWORD) && !p.isVarArg && nullableFunctionType(p.typeReference?.typeElement, 0)
    }.map { error(it, "Inline parameter '${it.name}' must not be nullable. Add 'noinline' modifier to the parameter declaration or make its type non-nullable.", KotlinDiagnosticCodes.NULLABLE_INLINE_PARAMETER) }
}

private val FUNCTION_N_NAME = Regex("""Function\d+""")

/** UNDERSCORE_IS_RESERVED: `_` (or `__`) as a label, or as a parameter name of a named function, where an
 *  underscore-only name is reserved. */
internal fun underscoreIsReserved(e: KtElement): Diagnostic? {
    val at: KtElement = when (e) {
        is dev.ide.kotlin.syntax.psi.KtLabeledExpression -> {
            val label = e.getLabelName() ?: return null
            if (label.isEmpty() || label.any { it != '_' }) return null
            e.labelQualifier ?: return null
        }
        is dev.ide.kotlin.syntax.psi.KtParameter -> {
            val name = e.nameIdentifier ?: return null
            if (name.text.isEmpty() || name.text.any { it != '_' }) return null
            val fn = e.parent?.parent as? KtNamedFunction ?: return null
            if (fn.name == null || e.parent !is dev.ide.kotlin.syntax.psi.KtParameterList) return null
            name
        }
        else -> return null
    }
    return error(at, "Names _, __, ___, ..., are reserved in Kotlin", KotlinDiagnosticCodes.UNDERSCORE_IS_RESERVED)
}

// --- FirExpressionsResolveTransformer (augmented assignment ambiguity) ---

/**
 * ASSIGN_OPERATOR_AMBIGUITY: `v += x` where both `v.plusAssign(x)` and `v = v + x` apply: `v` is a `var` (or an
 * indexed element `a[i]` whose class also has `set`), and its class of this file offers an operator `plusAssign`
 * and an operator `plus` returning that class, taking the same parameter type. Judged only when each operator
 * has exactly one candidate, declared in this file as a member or as an extension on the class by name.
 */
internal fun KotlinSemanticChecks.assignOperatorAmbiguity(e: dev.ide.kotlin.syntax.psi.KtBinaryExpression, resolver: KotlinResolver): Diagnostic? {
    val (assignName, plainName) = when (e.operationToken) {
        KtTokens.PLUSEQ -> "plusAssign" to "plus"
        KtTokens.MINUSEQ -> "minusAssign" to "minus"
        KtTokens.MULTEQ -> "timesAssign" to "times"
        KtTokens.DIVEQ -> "divAssign" to "div"
        KtTokens.PERCEQ -> "remAssign" to "rem"
        else -> return null
    }
    val left = e.left ?: return null
    e.right ?: return null
    val file = e.containingKtFile
    if (file.importDirectives.isNotEmpty()) return null
    // Only a class of this project can be judged; settle that before walking the file.
    val probe = (dev.ide.lang.kotlin.parse.unwrapParen(left) as? dev.ide.kotlin.syntax.psi.KtArrayAccessExpression)?.arrayExpression ?: left
    val probeType = resolver.inferType(probe) ?: return null
    if (service.sourceClass(probeType.qualifiedName) == null) return null
    val classes = HashMap<String, KtClass>()
    val dup = HashSet<String>()
    val extensions = ArrayList<KtNamedFunction>()
    fun collect(n: KtElement) {
        if (n is KtClass && n !is KtEnumEntry) n.name?.let { if (classes.put(it, n) != null) dup += it }
        if (n is KtTypeAlias) n.name?.let { dup += it }
        if (n is KtNamedFunction && n.receiverTypeReference != null) extensions += n
        var c = n.firstChild
        while (c != null) { collect(c); c = c.nextSibling }
    }
    collect(file)
    fun operators(cls: KtClass, name: String): List<KtNamedFunction> =
        cls.declarations.filterIsInstance<KtNamedFunction>().filter { it.name == name && it.receiverTypeReference == null } +
            extensions.filter { it.name == name }
    /** Whether a class named [typeName] offers both operators in the ambiguous way. */
    fun bothApply(typeName: String): Boolean {
        if (typeName in dup) return false
        val cls = classes[typeName] ?: return false
        if (cls.superTypeListEntries.isNotEmpty() || cls.typeParameters.isNotEmpty()) return false
        val assign = operators(cls, assignName).singleOrNull() ?: return false
        val plain = operators(cls, plainName).singleOrNull() ?: return false
        for (f in listOf(assign, plain)) {
            if (!f.hasModifier(KtTokens.OPERATOR_KEYWORD) || f.valueParameters.size != 1 || f.typeParameters.isNotEmpty()) return false
            f.receiverTypeReference?.let { r -> if (r.text.filterNot(Char::isWhitespace) != typeName) return false }
        }
        val pa = assign.valueParameters.single().typeReference?.text?.filterNot(Char::isWhitespace) ?: return false
        val pp = plain.valueParameters.single().typeReference?.text?.filterNot(Char::isWhitespace) ?: return false
        if (pa != pp) return false
        val assignReturn = assign.typeReference?.text?.filterNot(Char::isWhitespace)
        if (assignReturn != null && assignReturn != "Unit") return false
        if (assignReturn == null && !assign.hasBlockBody()) return false
        return plain.typeReference?.text?.filterNot(Char::isWhitespace) == typeName
    }
    val typeName: String = when (val l = dev.ide.lang.kotlin.parse.unwrapParen(left)) {
        is KtNameReferenceExpression -> {
            // A local `var` with its class written on it.
            val name = l.getReferencedName()
            var decl: KtProperty? = null
            var n: KtElement? = e.parent
            while (n != null && n !is KtFile && decl == null) {
                if (n is KtClassOrObject || n is KtFunctionLiteral) return null
                if (n is KtNamedFunction && n.valueParameters.any { it.name == name }) return null
                if (n is dev.ide.kotlin.syntax.psi.KtBlockExpression) {
                    decl = n.statements.firstOrNull { it is KtProperty && it.name == name && it.textRange.endOffset <= e.textRange.startOffset } as KtProperty?
                }
                n = n.parent
            }
            val d = decl ?: return null
            if (!d.isVar) return null
            val t = resolver.inferType(l) ?: return null
            if (t.nullable || t.isTypeParameter || t.typeArguments.isNotEmpty()) return null
            t.qualifiedName.substringAfterLast('.')
        }
        is dev.ide.kotlin.syntax.psi.KtArrayAccessExpression -> {
            val array = l.arrayExpression ?: return null
            if (l.indexExpressions.size != 1) return null
            val t = resolver.inferType(array) ?: return null
            if (t.nullable || t.isTypeParameter || t.typeArguments.isNotEmpty()) return null
            val holder = classes[t.qualifiedName.substringAfterLast('.')] ?: return null
            if (holder.superTypeListEntries.isNotEmpty() || holder.name in dup) return null
            val get = holder.declarations.filterIsInstance<KtNamedFunction>().filter { it.name == "get" }.singleOrNull() ?: return null
            val set = holder.declarations.filterIsInstance<KtNamedFunction>().filter { it.name == "set" }.singleOrNull() ?: return null
            if (extensions.any { it.name == "get" || it.name == "set" }) return null
            if (get.valueParameters.size != 1 || set.valueParameters.size != 2) return null
            if (!get.hasModifier(KtTokens.OPERATOR_KEYWORD) || !set.hasModifier(KtTokens.OPERATOR_KEYWORD)) return null
            val element = get.typeReference?.text?.filterNot(Char::isWhitespace) ?: return null
            if (set.valueParameters[1].typeReference?.text?.filterNot(Char::isWhitespace) != element) return null
            element
        }
        else -> return null
    }
    if (!bothApply(typeName)) return null
    return error(e.operationReference, "Assignment operators ambiguity: both '$plainName' and '$assignName' apply", KotlinDiagnosticCodes.ASSIGN_OPERATOR_AMBIGUITY)
}

/** Whether [file] declares a function named [name] anywhere. */
internal fun declaresFunctionNamed(file: KtFile, name: String): Boolean {
    var found = false
    fun visit(e: KtElement) {
        if (found) return
        if (e is KtNamedFunction && e.name == name) { found = true; return }
        var c = e.firstChild
        while (c != null) { visit(c); c = c.nextSibling }
    }
    visit(file)
    return found
}
