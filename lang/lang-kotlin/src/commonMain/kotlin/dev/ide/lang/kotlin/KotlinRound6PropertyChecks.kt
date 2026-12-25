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
import dev.ide.kotlin.syntax.psi.KtObjectDeclaration
import dev.ide.kotlin.syntax.psi.KtProperty
import dev.ide.kotlin.syntax.psi.KtQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtFunctionLiteral
import dev.ide.kotlin.syntax.psi.KtLambdaExpression
import dev.ide.kotlin.syntax.psi.KtParameter
import dev.ide.kotlin.syntax.psi.KtClass
import dev.ide.kotlin.syntax.psi.KtTokens
import dev.ide.kotlin.syntax.psi.KtTypeAlias
import dev.ide.kotlin.syntax.psi.KtUserType
import dev.ide.lang.dom.Diagnostic
import dev.ide.lang.kotlin.resolve.KotlinResolver
import dev.ide.lang.kotlin.resolve.calleeFunctionOf

// Round 6 of the K2 ports (see KotlinRound6PortedChecks.kt): properties, accessors, delegates and `val` assignment.

// --- FirConstPropertyChecker (type) ---

/**
 * TYPE_CANT_BE_USED_FOR_CONST_VAL: a `const val` whose type is not a primitive, an unsigned type or `String`,
 * declared (`const val e: MyEnum = MyEnum.A`, `String?`, `Array<String>`) or inferred from a range
 * (`const val r = 1..2`, `1.rangeTo(2)`). Only where the initializer is otherwise constant-looking, so a call
 * reported as a non-constant initializer is not reported twice.
 */
internal fun constValType(prop: KtProperty): Diagnostic? {
    val kw = prop.modifierList?.getModifier(KtTokens.CONST_KEYWORD) ?: return null
    if (prop.isVar || prop.parent is dev.ide.kotlin.syntax.psi.KtBlockExpression || prop.receiverTypeReference != null) return null
    if (prop.getter != null || prop.hasDelegate()) return null
    val holder = (prop.parent as? KtClassBody)?.parent
    if (holder != null && !(holder is KtObjectDeclaration && !holder.isObjectLiteral())) return null
    val init = prop.initializer?.let { dev.ide.lang.kotlin.parse.unwrapParen(it) } ?: return null
    if (init !is dev.ide.kotlin.syntax.psi.KtConstantExpression && init !is dev.ide.kotlin.syntax.psi.KtStringTemplateExpression &&
        init !is KtNameReferenceExpression && init !is KtQualifiedExpression && init !is dev.ide.kotlin.syntax.psi.KtBinaryExpression &&
        init !is dev.ide.kotlin.syntax.psi.KtPrefixExpression
    ) return null
    val file = prop.containingKtFile
    val typeRef = prop.typeReference
    val bad = if (typeRef != null) {
        when (val el = typeRef.typeElement) {
            is KtNullableType -> true
            is KtUserType -> {
                val name = el.referencedName
                val q = el.qualifier?.text
                when {
                    name == null -> false
                    q != null && q != "kotlin" -> false
                    name in CONST_TYPE_NAMES -> false
                    el.typeArgumentList != null -> true
                    q == null && (file.declarations.any { it is KtTypeAlias && it.name == name } || file.importDirectives.any { it.aliasName == name }) -> false
                    q == null && fileDeclaresClass(file, name) -> true
                    name in NON_CONST_LIBRARY_TYPES -> true
                    else -> false
                }
            }
            else -> true
        }
    } else {
        isRangeExpression(init)
    }
    return if (bad) error(kw, "Const 'val' has type that cannot be used for a constant", KotlinDiagnosticCodes.CONST_MISUSE) else null
}

private val CONST_TYPE_NAMES = setOf("Int", "Long", "Short", "Byte", "Double", "Float", "Char", "Boolean", "String", "UInt", "ULong", "UShort", "UByte")

private val NON_CONST_LIBRARY_TYPES = setOf(
    "Any", "Unit", "Nothing", "Number", "CharSequence", "Comparable", "IntRange", "LongRange", "CharRange",
    "IntArray", "LongArray", "ShortArray", "ByteArray", "CharArray", "BooleanArray", "FloatArray", "DoubleArray",
)

internal fun fileDeclaresClass(file: KtFile, name: String): Boolean {
    var found = false
    fun visit(e: KtElement) {
        if (found) return
        if (e is KtClassOrObject && e.name == name) { found = true; return }
        var c = e.firstChild
        while (c != null) { visit(c); c = c.nextSibling }
    }
    visit(file)
    return found
}

/** `a..b`, `a..<b`, `a.rangeTo(b)`, `a.rangeUntil(b)` over operands that are literals or names. */
private fun isRangeExpression(e: KtElement): Boolean {
    fun simple(x: KtElement?): Boolean {
        val u = (x as? KtExpression)?.let { dev.ide.lang.kotlin.parse.unwrapParen(it) }
        return u is dev.ide.kotlin.syntax.psi.KtConstantExpression || u is KtNameReferenceExpression
    }
    return when (e) {
        is dev.ide.kotlin.syntax.psi.KtBinaryExpression ->
            (e.operationToken == KtTokens.RANGE || e.operationToken == KtTokens.RANGE_UNTIL) &&
                e.left?.let { simple(it) } == true && e.right?.let { simple(it) } == true
        is dev.ide.kotlin.syntax.psi.KtDotQualifiedExpression -> {
            val call = e.selectorExpression as? KtCallExpression ?: return false
            val name = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
            (name == "rangeTo" || name == "rangeUntil") && call.valueArguments.size == 1 &&
                simple(e.receiverExpression) && simple(call.valueArguments.single().getArgumentExpression())
        }
        else -> false
    }
}

// --- FirPropertyAccessorsVisibilityChecker-style accessor visibility ---

private fun visibilityKeyword(ml: dev.ide.kotlin.syntax.psi.KtModifierList?): KtElement? =
    listOf(KtTokens.PRIVATE_KEYWORD, KtTokens.PROTECTED_KEYWORD, KtTokens.INTERNAL_KEYWORD, KtTokens.PUBLIC_KEYWORD)
        .firstNotNullOfOrNull { t -> ml?.getModifier(t) }

/**
 * GETTER_VISIBILITY_DIFFERS_FROM_PROPERTY_VISIBILITY: a getter written with a visibility other than its property's;
 * SETTER_VISIBILITY_INCONSISTENT_WITH_PROPERTY_VISIBILITY: a setter more visible than its property, or visible
 * to a different audience (`protected var` with an `internal set`). An `override` that leaves its own
 * visibility to what it overrides is not judged.
 */
internal fun accessorVisibility(prop: KtProperty): List<Diagnostic> {
    if (prop.accessors.isEmpty()) return emptyList()
    val propVis = visibilityKeyword(prop.modifierList)?.text.orEmpty()
    if (propVis.isEmpty() && prop.hasModifier(KtTokens.OVERRIDE_KEYWORD)) return emptyList()
    if (prop.parent is dev.ide.kotlin.syntax.psi.KtBlockExpression) return emptyList()
    val property = propVis.ifEmpty { "public" }
    val out = ArrayList<Diagnostic>()
    for (acc in prop.accessors) {
        val kw = visibilityKeyword(acc.modifierList) ?: continue
        val vis = kw.text
        if (acc.isGetter) {
            if (vis != property) out += error(kw, "Getter visibility must be the same as property visibility", KotlinDiagnosticCodes.ACCESSOR_VISIBILITY)
        } else {
            val bad = when (property) {
                "public" -> false
                "private" -> vis != "private"
                "protected" -> vis == "internal" || vis == "public"
                "internal" -> vis == "protected" || vis == "public"
                else -> false
            }
            if (bad) out += error(kw, "Setter visibility must be the same as or less permissive than property visibility", KotlinDiagnosticCodes.ACCESSOR_VISIBILITY)
        }
    }
    return out
}

// --- local declarations ---

/** LOCAL_VARIABLE_WITH_TYPE_PARAMETERS: `val <T> a = 0` inside a function body. */
internal fun localVariableWithTypeParameters(prop: KtProperty): Diagnostic? {
    if (prop.parent !is dev.ide.kotlin.syntax.psi.KtBlockExpression) return null
    val list = prop.typeParameterList ?: return null
    return error(list, "Local variables cannot have type parameters", KotlinDiagnosticCodes.LOCAL_DECLARATION_SHAPE)
}

// --- FirPropertyAccessorsTypesChecker (setter parameter) ---

/** WRONG_SETTER_PARAMETER_TYPE: a setter parameter written with a type other than its property's
 *  (`var x: Int … set(value: Long)`). Both types must be written and resolve; an annotation on either is ignored. */
internal fun KotlinSemanticChecks.wrongSetterParameterType(prop: KtProperty, resolver: KotlinResolver): Diagnostic? {
    val propType = prop.typeReference ?: return null
    val setter = prop.accessors.firstOrNull { !it.isGetter } ?: return null
    val param = setter.valueParameters.singleOrNull() ?: return null
    val paramType = param.typeReference ?: return null
    val a = propType.typeElement?.text?.filterNot(Char::isWhitespace) ?: return null
    val b = paramType.typeElement?.text?.filterNot(Char::isWhitespace) ?: return null
    if (a == b) return null
    val ctx = dev.ide.lang.kotlin.resolve.enclosingClassFqnOf(prop)
    val ta = service.typeFromText(propType.typeElement!!.text, resolver.fileContext, ctx) ?: return null
    val tb = service.typeFromText(paramType.typeElement!!.text, resolver.fileContext, ctx) ?: return null
    if (ta.isTypeParameter || tb.isTypeParameter) return null
    if (!service.isKnownType(ta.qualifiedName) || !service.isKnownType(tb.qualifiedName)) return null
    if (renderType(ta) == renderType(tb)) return null
    return error(paramType, "Setter parameter type must be equal to the type of the property, i.e. '${renderType(ta)}'", KotlinDiagnosticCodes.WRONG_SETTER_PARAMETER_TYPE)
}

/** ACCESSOR_FOR_DELEGATED_PROPERTY: a delegated property with a getter or setter body of its own, which the
 *  delegate's `getValue`/`setValue` already are. */
internal fun accessorForDelegatedProperty(prop: KtProperty): List<Diagnostic> {
    if (!prop.hasDelegate()) return emptyList()
    return prop.accessors.filter { it.bodyExpression != null }.map {
        error(it, "Delegated property cannot have accessors with non-default implementations", KotlinDiagnosticCodes.ACCESSOR_FOR_DELEGATED_PROPERTY)
    }
}

/** VAR_OVERRIDDEN_BY_VAL: `override val p` where a direct supertype of this file declares `var p`. */
internal fun varOverriddenByVal(prop: KtProperty): Diagnostic? {
    if (prop.isVar || !prop.hasModifier(KtTokens.OVERRIDE_KEYWORD)) return null
    val cls = (prop.parent as? KtClassBody)?.parent as? KtClassOrObject ?: return null
    return varOverriddenByValIn(cls, prop.name ?: return null, prop.receiverTypeReference != null, prop.valOrVarKeyword)
}

/** The same for a primary-constructor `override val p`. */
internal fun varOverriddenByValParameter(p: dev.ide.kotlin.syntax.psi.KtParameter): Diagnostic? {
    val kw = p.valOrVarKeyword ?: return null
    if (kw.text != "val" || !p.hasModifier(KtTokens.OVERRIDE_KEYWORD)) return null
    val cls = (p.parent?.parent as? dev.ide.kotlin.syntax.psi.KtPrimaryConstructor)?.parent as? KtClassOrObject ?: return null
    return varOverriddenByValIn(cls, p.name ?: return null, false, kw)
}

private fun varOverriddenByValIn(cls: KtClassOrObject, name: String, extension: Boolean, at: KtElement): Diagnostic? {
    if (extension) return null
    val file = cls.containingKtFile
    for (entry in cls.superTypeListEntries) {
        val type = entry.typeReference?.typeElement as? KtUserType ?: continue
        if (type.qualifier != null) continue
        val sup = file.declarations.filterIsInstance<KtClassOrObject>().filter { it.name == type.referencedName }.singleOrNull() ?: continue
        val members = sup.declarations.filterIsInstance<KtProperty>().filter { it.name == name && it.receiverTypeReference == null } +
            ((sup as? KtClass)?.primaryConstructorParameters.orEmpty().filter { it.name == name && it.valOrVarKeyword != null })
        if (members.any { (it is KtProperty && it.isVar) || (it is dev.ide.kotlin.syntax.psi.KtParameter && it.valOrVarKeyword?.text == "var") }) {
            return error(at, "Var-property cannot be overridden by val-property", KotlinDiagnosticCodes.VAR_OVERRIDDEN_BY_VAL)
        }
    }
    return null
}

// --- delegates without their operators ---

/**
 * DELEGATE_SPECIAL_FUNCTION_MISSING: `val a by A()` where `A` is a class of this file with no `getValue` (and, for a
 * `var`, no `setValue`) of its own, and nothing else could supply one: it has no supertypes and no
 * `provideDelegate`, and the file declares no extension of those names and star-imports nothing. Reported on `by`.
 */
internal fun delegateSpecialFunctionMissing(prop: KtProperty): List<Diagnostic> {
    val delegate = prop.delegate ?: return emptyList()
    val call = delegate.expression as? KtCallExpression ?: return emptyList()
    if (call.typeArgumentList != null) return emptyList()
    val name = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return emptyList()
    val file = prop.containingKtFile
    if (file.importDirectives.any { it.isAllUnder || (it.aliasName ?: it.importedFqName?.asString()?.substringAfterLast('.')) == name }) return emptyList()
    if (file.declarations.none { it is KtClass && it.name == name }) return emptyList()
    val named = ArrayList<KtElement>()
    var operatorExtensions = false
    fun visit(e: KtElement) {
        if (e is dev.ide.kotlin.syntax.psi.KtNamedDeclaration && e.name == name && e !is dev.ide.kotlin.syntax.psi.KtTypeParameter) named += e
        if (e is KtNamedFunction && e.receiverTypeReference != null && e.name in DELEGATE_OPERATOR_NAMES) operatorExtensions = true
        var c = e.firstChild
        while (c != null) { visit(c); c = c.nextSibling }
    }
    visit(file)
    if (operatorExtensions) return emptyList()
    val cls = named.singleOrNull() as? KtClass ?: return emptyList()
    if (cls.isInterface() || cls.isEnum() || cls.superTypeListEntries.isNotEmpty() || cls is KtEnumEntry) return emptyList()
    val members = cls.declarations.mapNotNull { (it as? KtNamedFunction)?.name }.toSet()
    if ("provideDelegate" in members) return emptyList()
    val by = generateSequence(delegate.firstChild) { it.nextSibling }.firstOrNull { it.elementType == KtTokens.BY_KEYWORD } ?: delegate
    val out = ArrayList<Diagnostic>()
    if ("getValue" !in members) out += error(by, "Missing 'getValue' method on delegate of type '$name'", KotlinDiagnosticCodes.DELEGATE_SPECIAL_FUNCTION_MISSING)
    if (prop.isVar && "setValue" !in members) out += error(by, "Missing 'setValue' method on delegate of type '$name'", KotlinDiagnosticCodes.DELEGATE_SPECIAL_FUNCTION_MISSING)
    return out
}

private val DELEGATE_OPERATOR_NAMES = setOf("getValue", "setValue", "provideDelegate")

/**
 * DELEGATE_SPECIAL_FUNCTION_NONE_APPLICABLE: `val b: Int by Delegate()` where the delegate class (one of this file,
 * as for [delegateSpecialFunctionMissing]) declares `getValue` (or, for a `var`, `setValue`) but no declaration of
 * it can take the call the property makes: a wrong parameter count, a `thisRef` parameter its owner is not (a
 * top-level or local property passes `null`), or a `setValue` value parameter the property's type does not fit.
 * Judged only where every parameter type is known; a generic function or class is left to the compiler.
 */
internal fun KotlinSemanticChecks.delegateSpecialFunctionNoneApplicable(prop: KtProperty, resolver: KotlinResolver): List<Diagnostic> {
    val delegate = prop.delegate ?: return emptyList()
    val call = delegate.expression as? KtCallExpression ?: return emptyList()
    if (call.typeArgumentList != null) return emptyList()
    val name = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return emptyList()
    val file = prop.containingKtFile
    if (file.importDirectives.any { it.isAllUnder || (it.aliasName ?: it.importedFqName?.asString()?.substringAfterLast('.')) == name }) return emptyList()
    val cls = file.declarations.filterIsInstance<KtClass>().singleOrNull { it.name == name } ?: return emptyList()
    if (cls.isInterface() || cls.isEnum() || cls.superTypeListEntries.isNotEmpty() || cls.typeParameters.isNotEmpty()) return emptyList()
    var extensions = false
    fun visit(e: KtElement) {
        if (e is KtNamedFunction && e.receiverTypeReference != null && e.name in DELEGATE_OPERATOR_NAMES) extensions = true
        var c = e.firstChild
        while (c != null) { visit(c); c = c.nextSibling }
    }
    visit(file)
    if (extensions) return emptyList()
    val functions = cls.declarations.filterIsInstance<KtNamedFunction>()
    if (functions.any { it.name == "provideDelegate" }) return emptyList()
    if (prop.typeReference == null) return emptyList()
    // What the property passes as `thisRef`: its class's instance, its extension receiver, or `null` at top level.
    val owner = prop.parent?.parent as? KtClassOrObject
    val thisRef: dev.ide.lang.kotlin.symbols.KotlinType? = when {
        prop.receiverTypeReference != null -> service.typeFromText(prop.receiverTypeReference!!.text, resolver.fileContext, owner?.fqName?.asString()) ?: return emptyList()
        owner != null -> owner.fqName?.asString()?.let { dev.ide.lang.kotlin.symbols.KotlinType(it) } ?: return emptyList()
        prop.parent is dev.ide.kotlin.syntax.psi.KtFile -> null
        else -> return emptyList()
    }
    if (owner != null && (owner.typeParameters.isNotEmpty() || owner !is KtClass && owner !is dev.ide.kotlin.syntax.psi.KtObjectDeclaration)) return emptyList()
    val propType = service.typeFromText(prop.typeReference!!.text, resolver.fileContext, owner?.fqName?.asString()) ?: return emptyList()
    val subtyping = KotlinStrictSubtyping(service)
    fun type(p: dev.ide.kotlin.syntax.psi.KtParameter): dev.ide.lang.kotlin.symbols.KotlinType? =
        p.typeReference?.text?.let { service.typeFromText(it, resolver.fileContext, cls.fqName?.asString()) }
    /** Whether [fn] can take the call: true, false, or null when it cannot be judged. */
    fun applicable(fn: KtNamedFunction, arity: Int): Boolean? {
        if (fn.typeParameters.isNotEmpty() || fn.receiverTypeReference != null) return null
        val params = fn.valueParameters
        if (params.any { it.isVarArg || it.hasDefaultValue() }) return null
        if (params.size != arity) return false
        val t = type(params[0]) ?: return null
        if (t.isTypeParameter) return null
        // A top-level property passes `null`, which only a nullable parameter takes.
        val thisFits = if (thisRef == null) t.nullable else subtyping.subtype(thisRef, t)
        if (thisFits == false) return false
        // The property parameter is a `KProperty<*>` (or something above it); any other shape is not judged.
        val pp = params[1].typeReference?.text?.replace(" ", "") ?: return null
        if (pp !in PROPERTY_PARAMETER_TYPES) return null
        if (arity == 3) {
            val v = type(params[2]) ?: return null
            if (v.isTypeParameter) return null
            if (subtyping.subtype(propType, v) == false) return false
            if (subtyping.subtype(propType, v) == null) return null
        }
        return if (thisFits == null) null else true
    }
    val by = generateSequence(delegate.firstChild) { it.nextSibling }.firstOrNull { it.elementType == KtTokens.BY_KEYWORD } ?: delegate
    val out = ArrayList<Diagnostic>()
    for ((fnName, arity) in listOfNotNull("getValue" to 2, ("setValue" to 3).takeIf { prop.isVar })) {
        val candidates = functions.filter { it.name == fnName }
        if (candidates.isEmpty()) continue
        val verdicts = candidates.map { applicable(it, arity) }
        if (verdicts.all { it == false }) out += error(
            by, "None of the '$fnName' functions of '$name' can be called for this property",
            KotlinDiagnosticCodes.DELEGATE_SPECIAL_FUNCTION_NONE_APPLICABLE,
        )
    }
    return out
}

private val PROPERTY_PARAMETER_TYPES = setOf("KProperty<*>", "kotlin.reflect.KProperty<*>", "Any?", "Any")

// --- FirPropertyInitializationAnalyzer (captured values) ---

/**
 * CAPTURED_VAL_INITIALIZATION: `x = …` assigning a local `val` declared (without initializer) outside the lambda,
 * local function or local class the assignment sits in, which may run any number of times or never. Lambdas
 * handed to a project function that declares no contract count; one handed to a library function (which may
 * promise to call it in place, as `run` does) is left alone.
 */
internal fun KotlinSemanticChecks.capturedValInitialization(e: dev.ide.kotlin.syntax.psi.KtBinaryExpression, resolver: KotlinResolver?): Diagnostic? {
    if (e.operationToken != KtTokens.EQ) return null
    val ref = e.left as? KtNameReferenceExpression ?: return null
    val name = ref.getReferencedName()
    var crossed = false
    var node: KtElement = e
    while (true) {
        val p = node.parent ?: return null
        when (p) {
            is KtFile -> return null
            is KtClassBody -> return null
            is dev.ide.kotlin.syntax.psi.KtBlockExpression -> {
                val decl = p.statements.firstOrNull { it is KtProperty && it.name == name && it.textRange.endOffset <= e.textRange.startOffset } as KtProperty?
                if (decl != null) {
                    if (!crossed || decl.isVar || decl.initializer != null || decl.hasDelegate() || decl.receiverTypeReference != null) return null
                    return error(ref, "Captured values initialization is forbidden due to possible reassignment", KotlinDiagnosticCodes.CAPTURED_VAL_INITIALIZATION)
                }
                if (p.statements.any { it is dev.ide.kotlin.syntax.psi.KtDestructuringDeclaration }) return null
            }
            is KtFunctionLiteral -> {
                if (p.valueParameters.any { it.name == name } || (name == "it" && p.valueParameters.isEmpty())) return null
                val lambda = p.parent as? dev.ide.kotlin.syntax.psi.KtLambdaExpression ?: return null
                if (!lambdaMayRunOutOfPlace(lambda, resolver)) return null
                crossed = true
            }
            is KtNamedFunction -> {
                if (p.valueParameters.any { it.name == name }) return null
                if (p.parent !is dev.ide.kotlin.syntax.psi.KtBlockExpression) return null
                crossed = true
            }
            is KtClassOrObject -> return null
            is dev.ide.kotlin.syntax.psi.KtForExpression -> if (p.loopParameter?.name == name) return null
            is dev.ide.kotlin.syntax.psi.KtCatchClause -> if (p.catchParameter?.name == name) return null
            else -> {}
        }
        node = p
    }
}

/** Whether nothing promises [lambda] runs in place exactly once: it is not passed to a call at all, or the call
 *  resolves to a project function whose body declares no contract. */
private fun KotlinSemanticChecks.lambdaMayRunOutOfPlace(lambda: dev.ide.kotlin.syntax.psi.KtLambdaExpression, resolver: KotlinResolver?): Boolean {
    var holder: KtElement = lambda
    while (holder.parent is dev.ide.kotlin.syntax.psi.KtLabeledExpression || holder.parent is dev.ide.kotlin.syntax.psi.KtParenthesizedExpression) holder = holder.parent!!
    val arg = holder.parent as? dev.ide.kotlin.syntax.psi.KtValueArgument ?: return false
    val call = (if (arg is dev.ide.kotlin.syntax.psi.KtLambdaArgument) arg.parent else arg.parent?.parent) as? KtCallExpression ?: return false
    resolver ?: return false
    val callee = runCatching { resolver.calleeFunctionOf(call) }.getOrNull() ?: return false
    if (!callee.origin.fromSource) return false
    val fn = (callee.declaration() as? dev.ide.lang.kotlin.parse.KotlinDomNode)?.psi as? KtNamedFunction ?: return false
    val body = fn.bodyExpression ?: return false
    return !body.text.contains("contract")
}
