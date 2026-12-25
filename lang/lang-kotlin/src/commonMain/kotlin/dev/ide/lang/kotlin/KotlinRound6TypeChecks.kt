package dev.ide.lang.kotlin

import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtClassBody
import dev.ide.kotlin.syntax.psi.KtClassOrObject
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtEnumEntry
import dev.ide.kotlin.syntax.psi.KtFile
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtNullableType
import dev.ide.kotlin.syntax.psi.KtProjectionKind
import dev.ide.kotlin.syntax.psi.KtQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtClass
import dev.ide.kotlin.syntax.psi.KtTokens
import dev.ide.kotlin.syntax.psi.KtTypeAlias
import dev.ide.kotlin.syntax.psi.KtTypeElement
import dev.ide.kotlin.syntax.psi.KtTypeProjection
import dev.ide.kotlin.syntax.psi.KtUserType
import dev.ide.lang.dom.Diagnostic
import dev.ide.lang.kotlin.resolve.KotlinResolver
import dev.ide.lang.kotlin.resolve.isTypeParameterInScope

// Round 6 of the K2 ports (see KotlinRound6PortedChecks.kt): type arguments, bounds, projections and type aliases.

// --- FirProjectionsOnNonClassTypeArgumentChecker ---

/**
 * PROJECTION_ON_NON_CLASS_TYPE_ARGUMENT: a call's explicit type arguments (`foo<*>()`, `A<in Int>()`) name the
 * types its type parameters take, so a star or a variance projection means nothing there. Reported on the star,
 * or on the `in`/`out` keyword.
 */
internal fun projectionOnNonClassTypeArgument(call: KtCallExpression): List<Diagnostic> {
    // `Nested<*>::member` parses its left side as a call with no arguments; a reference's left side is a type.
    if (call.valueArgumentList == null && call.lambdaArguments.isEmpty()) return emptyList()
    val args = call.typeArguments
    if (args.isEmpty()) return emptyList()
    val out = ArrayList<Diagnostic>()
    for (proj in args) {
        val at: KtElement = when (proj.projectionKind) {
            KtProjectionKind.STAR -> proj
            KtProjectionKind.IN -> proj.modifierList?.getModifier(KtTokens.IN_KEYWORD) ?: proj
            KtProjectionKind.OUT -> proj.modifierList?.getModifier(KtTokens.OUT_KEYWORD) ?: proj
            else -> continue
        }
        out += error(at, "Projections are not allowed on type arguments of functions and properties", KotlinDiagnosticCodes.PROJECTION_ON_NON_CLASS_TYPE_ARGUMENT)
    }
    return out
}

// --- ProjectionRelationCheckerImpl (typealias expansion) ---

/**
 * CONFLICTING_PROJECTION_IN_TYPEALIAS_EXPANSION: `In1<out A>` where `typealias In1<T> = In<T>` and `class In<in T>`.
 * The projection written on the alias's argument lands, through the expansion, on a class type parameter whose
 * declared variance it contradicts, or meets an opposite projection the alias itself writes (`In<out T>` used as
 * `In3<in Int>`). Followed through this file's aliases (aliases of aliases included) into every class type the
 * expansion builds; a class whose variance is unknown, or an alias of another file, reports nothing. Reported on
 * the `in`/`out` keyword of the use-site argument.
 */
internal fun KotlinSemanticChecks.conflictingProjectionInTypeAliasExpansion(userType: KtUserType, resolver: KotlinResolver): List<Diagnostic> {
    if (userType.parent is KtUserType || userType.qualifier != null) return emptyList()
    val args = userType.typeArgumentList?.arguments ?: return emptyList()
    if (args.none { it.projectionKind == KtProjectionKind.IN || it.projectionKind == KtProjectionKind.OUT }) return emptyList()
    val name = userType.referencedName ?: return emptyList()
    val file = userType.containingFile as? KtFile ?: return emptyList()
    if (resolver.isTypeParameterInScope(name, userType.textRange.startOffset)) return emptyList()
    val aliases = file.declarations.filterIsInstance<KtTypeAlias>().groupBy { it.name }
    val alias = aliases[name]?.singleOrNull() ?: return emptyList()
    if (alias.typeParameters.size != args.size) return emptyList()
    val out = ArrayList<Diagnostic>()
    args.forEachIndexed { i, proj ->
        val use = proj.projectionKind
        if (use != KtProjectionKind.IN && use != KtProjectionKind.OUT) return@forEachIndexed
        val param = alias.typeParameters[i].name ?: return@forEachIndexed
        if (conflictsInExpansion(alias, mapOf(param to use), aliases, resolver, depth = 0)) {
            val kw = proj.modifierList?.getModifier(if (use == KtProjectionKind.IN) KtTokens.IN_KEYWORD else KtTokens.OUT_KEYWORD) ?: proj
            out += error(kw, "Conflicting projection in type alias expansion", KotlinDiagnosticCodes.CONFLICTING_PROJECTION_IN_TYPEALIAS_EXPANSION)
        }
    }
    return out
}

/** Marks a slot whose two projections disagree (`out` written on an `in` one). */
private val CONFLICT: KtProjectionKind? = null

/** Whether the projections [projected] (alias type parameter -> use-site projection) conflict anywhere in
 *  [alias]'s expansion. */
private fun KotlinSemanticChecks.conflictsInExpansion(
    alias: KtTypeAlias, projected: Map<String, KtProjectionKind>, aliases: Map<String?, List<KtTypeAlias>>,
    resolver: KotlinResolver, depth: Int,
): Boolean {
    if (depth > 5) return false
    val rhs = alias.typeReference?.typeElement ?: return false
    return conflictsIn(rhs, projected, aliases, resolver, depth)
}

private fun KotlinSemanticChecks.conflictsIn(
    element: KtTypeElement?, projected: Map<String, KtProjectionKind>, aliases: Map<String?, List<KtTypeAlias>>,
    resolver: KotlinResolver, depth: Int,
): Boolean {
    val type = when (element) {
        is KtNullableType -> return conflictsIn(element.innerType, projected, aliases, resolver, depth)
        is KtUserType -> element
        else -> return false // function, intersection and other types: not followed
    }
    val args = type.typeArgumentList?.arguments.orEmpty()
    if (args.isEmpty()) return false
    // What reaches each slot of this type: the projection of an alias parameter written there, combined with the
    // projection the alias writes on it.
    val slots = args.map { arg -> slotProjection(arg, projected) }
    val name = type.referencedName ?: return false
    val inner = if (type.qualifier == null) aliases[name]?.singleOrNull() else null
    if (inner != null) {
        if (inner.typeParameters.size != args.size) return false
        val next = HashMap<String, KtProjectionKind>()
        for ((j, s) in slots.withIndex()) {
            if (s == null) continue
            if (s.second == CONFLICT) return true
            val p = inner.typeParameters[j].name ?: continue
            next[p] = s.second!!
        }
        if (next.isNotEmpty() && conflictsInExpansion(inner, next, aliases, resolver, depth + 1)) return true
    } else if (slots.any { it != null }) {
        val declared = if (type.qualifier == null) declaredVarianceOf(type, name, resolver) else null
        for ((j, s) in slots.withIndex()) {
            if (s == null) continue
            val kind = s.second ?: return true
            val decl = declared?.getOrNull(j) ?: continue
            if (decl == "in" && kind == KtProjectionKind.OUT || decl == "out" && kind == KtProjectionKind.IN) return true
        }
    }
    // A parameter nested deeper (`Generic<In<T>>`) carries the use-site projection into the inner class type.
    for (arg in args) {
        if (arg.projectionKind == KtProjectionKind.STAR) continue
        val el = arg.typeReference?.typeElement
        if (el is KtUserType && el.typeArgumentList == null) continue
        if (conflictsIn(el, projected, aliases, resolver, depth)) return true
    }
    return false
}

/** For a type argument that is exactly one projected alias parameter: (that, the resulting projection), with
 *  [CONFLICT] as the projection when the written one is the opposite. Null for any other argument. */
private fun slotProjection(arg: KtTypeProjection, projected: Map<String, KtProjectionKind>): Pair<KtTypeProjection, KtProjectionKind?>? {
    val written = arg.projectionKind
    if (written == KtProjectionKind.STAR) return null
    val el = arg.typeReference?.typeElement as? KtUserType ?: return null
    if (el.qualifier != null || el.typeArgumentList != null) return null
    val use = projected[el.referencedName ?: return null] ?: return null
    return when (written) {
        KtProjectionKind.NONE, use -> arg to use
        else -> arg to CONFLICT
    }
}

/** INCOMPATIBLE_MODIFIERS on a type argument written `in out T`: a projection has one variance. */
internal fun inAndOutProjection(proj: KtTypeProjection): List<Diagnostic> {
    val ml = proj.modifierList ?: return emptyList()
    val inKw = ml.getModifier(KtTokens.IN_KEYWORD) ?: return emptyList()
    val outKw = ml.getModifier(KtTokens.OUT_KEYWORD) ?: return emptyList()
    return listOf(
        error(inKw, "Modifier 'in' is incompatible with 'out'", KotlinDiagnosticCodes.INCOMPATIBLE_MODIFIERS),
        error(outKw, "Modifier 'out' is incompatible with 'in'", KotlinDiagnosticCodes.INCOMPATIBLE_MODIFIERS),
    )
}

// --- FirUpperBoundsChecker (JVM) ---

/** UPPER_BOUND_CANNOT_BE_ARRAY: a type parameter bounded by an array type (`A : Array<Any>`, `T : IntArray`),
 *  written on the parameter or in a `where` clause. */
internal fun upperBoundIsArray(tp: dev.ide.kotlin.syntax.psi.KtTypeParameter): Diagnostic? {
    val name = tp.name ?: return null
    val owner = tp.parent?.parent as? dev.ide.kotlin.syntax.psi.KtTypeParameterListOwner ?: return null
    val bounds = listOfNotNull(tp.extendsBound) +
        owner.typeConstraints.filter { it.subjectTypeParameterName?.getReferencedName() == name }.mapNotNull { it.boundTypeReference }
    val file = tp.containingKtFile
    val isArray = bounds.any { ref ->
        var el = ref.typeElement
        while (el is KtNullableType) el = el.innerType
        val user = el as? KtUserType ?: return@any false
        val q = user.qualifier?.text
        val n = user.referencedName ?: return@any false
        (q == null || q == "kotlin") && n in ARRAY_TYPE_NAMES && (q != null || !declaresClassifier(file, n))
    }
    return if (isArray) error(tp, "Upper bound of a type parameter cannot be an array", KotlinDiagnosticCodes.UPPER_BOUND_CANNOT_BE_ARRAY) else null
}

private val ARRAY_TYPE_NAMES = setOf(
    "Array", "IntArray", "LongArray", "ShortArray", "ByteArray", "CharArray", "BooleanArray", "FloatArray", "DoubleArray",
    "UIntArray", "ULongArray", "UShortArray", "UByteArray",
)

/** Whether [file] declares (anywhere) or imports under that name a classifier called [name]. */
internal fun declaresClassifier(file: KtFile, name: String): Boolean {
    if (file.importDirectives.any { (it.aliasName ?: it.importedFqName?.asString()?.substringAfterLast('.')) == name }) return true
    var found = false
    fun visit(e: KtElement) {
        if (found) return
        if ((e is KtClassOrObject || e is KtTypeAlias) && (e as dev.ide.kotlin.syntax.psi.KtNamedDeclaration).name == name) { found = true; return }
        var c = e.firstChild
        while (c != null) { visit(c); c = c.nextSibling }
    }
    visit(file)
    return found
}

// --- FirDefinitelyNotNullableChecker ---

/**
 * `T & Any`, the definitely-non-nullable type: its left side must be a type parameter that can be null
 * (INCORRECT_LEFT_COMPONENT_OF_INTERSECTION: `String & Any`, `F? & Any`, `(F & Any) & Any`, or a `T` bounded by a
 * non-null type), and its right side `Any` itself (INCORRECT_RIGHT_COMPONENT_OF_INTERSECTION). A type parameter
 * bounded by another type parameter or by a typealias is given the benefit of the doubt.
 */
internal fun KotlinSemanticChecks.definitelyNotNullComponents(t: dev.ide.kotlin.syntax.psi.KtIntersectionType): List<Diagnostic> {
    val parts = t.children.filterIsInstance<dev.ide.kotlin.syntax.psi.KtTypeReference>()
    if (parts.size != 2) return emptyList()
    val (left, right) = parts
    val out = ArrayList<Diagnostic>()
    when (leftIsNullableTypeParameter(left)) {
        false -> out += error(left, "Incorrect left component of intersection: must be a type parameter with a nullable upper bound", KotlinDiagnosticCodes.DEFINITELY_NOT_NULL_COMPONENT)
        else -> {}
    }
    val r = right.typeElement
    if (r is KtUserType && r.qualifier == null && r.referencedName == "Any" && declaresClassifier(t.containingKtFile, "Any")) return emptyList()
    // A typealias (`typealias Anything = Any`) may stand for `Any`.
    if (r is KtUserType && r.referencedName != "Any" &&
        (service.isProjectTypeAlias(r.referencedName ?: return out) || declaresClassifier(t.containingKtFile, r.referencedName!!))) return out
    val rightIsAny = r is KtUserType && r.referencedName == "Any" && r.typeArgumentList == null &&
        r.qualifier.let { it == null || it.text == "kotlin" }
    if (!rightIsAny) out += error(right, "Incorrect right component of intersection: must be 'Any'", KotlinDiagnosticCodes.DEFINITELY_NOT_NULL_COMPONENT)
    return out
}

/** true / false, or null when undecidable. */
private fun KotlinSemanticChecks.leftIsNullableTypeParameter(ref: dev.ide.kotlin.syntax.psi.KtTypeReference): Boolean? {
    val el = ref.typeElement
    if (el !is KtUserType) return false // `F?`, `(F & Any)`, a function type
    if (el.qualifier != null || el.typeArgumentList != null) return false
    val name = el.referencedName ?: return null
    val tp = typeParameterInScope(ref, name) ?: run {
        // A class (`String`, `Any`) is never a valid left side; an unknown name is another error.
        return if (service.isProjectTypeAlias(name)) null else false
    }
    val owner = tp.parent?.parent as? dev.ide.kotlin.syntax.psi.KtTypeParameterListOwner ?: return null
    val bounds = listOfNotNull(tp.extendsBound) +
        owner.typeConstraints.filter { it.subjectTypeParameterName?.getReferencedName() == name }.mapNotNull { it.boundTypeReference }
    for (b in bounds) {
        when (val be = b.typeElement) {
            is KtNullableType -> {}
            is dev.ide.kotlin.syntax.psi.KtIntersectionType -> return null
            is KtUserType -> {
                val bn = be.referencedName ?: return null
                if (be.qualifier == null && (typeParameterInScope(b, bn) != null || service.isProjectTypeAlias(bn))) return null
                return false
            }
            else -> return false
        }
    }
    return true
}

/** The type parameter named [name] that is in scope at [at]: the nearest declaring owner, not crossing a nested
 *  class or object that would hide an outer class's parameters. */
private fun typeParameterInScope(at: KtElement, name: String): dev.ide.kotlin.syntax.psi.KtTypeParameter? {
    var node: KtElement? = at.parent
    while (node != null && node !is KtFile) {
        if (node is dev.ide.kotlin.syntax.psi.KtTypeParameterListOwner) {
            node.typeParameters.firstOrNull { it.name == name }?.let { return it }
        }
        if (node is KtClassOrObject && !(node is KtClass && node.hasModifier(KtTokens.INNER_KEYWORD))) return null
        node = node.parent
    }
    return null
}

// --- FirFiniteBoundRestrictionChecker ---

/**
 * FINITE_BOUNDS_VIOLATION: the type parameters' bounds expand forever. An edge runs from a type parameter to
 * the parameter of a generic class that its bounds (and their arguments, and the bounds of parameters they name)
 * reach through a star or `in`/`out` projection; a cycle is the violation, reported on the class's first type
 * parameter on one. Classes of this file only: a library class's parameters never lead back here.
 */
internal fun finiteBoundsViolation(cls: KtClassOrObject): Diagnostic? {
    if (cls !is KtClass || cls.typeParameters.isEmpty()) return null
    // A cycle through this class's parameters leaves one of them by a bound; with none, there is nothing to walk.
    if (cls.typeParameters.all { it.extendsBound == null } && cls.typeConstraints.isEmpty()) return null
    val file = cls.containingKtFile
    val classes = HashMap<String, KtClass>()
    val ambiguous = HashSet<String>()
    fun collect(e: KtElement) {
        if (e is KtClass && e !is KtEnumEntry) e.name?.let { if (classes.put(it, e) != null) ambiguous += it }
        if (e is KtTypeAlias) e.name?.let { ambiguous += it }
        var c = e.firstChild
        while (c != null) { collect(c); c = c.nextSibling }
    }
    collect(file)
    val edges = HashMap<dev.ide.kotlin.syntax.psi.KtTypeParameter, MutableSet<dev.ide.kotlin.syntax.psi.KtTypeParameter>>()
    val visitedClasses = HashSet<KtClass>()
    fun boundsOf(tp: dev.ide.kotlin.syntax.psi.KtTypeParameter): List<dev.ide.kotlin.syntax.psi.KtTypeReference> {
        val owner = tp.parent?.parent as? dev.ide.kotlin.syntax.psi.KtTypeParameterListOwner ?: return emptyList()
        return listOfNotNull(tp.extendsBound) +
            owner.typeConstraints.filter { it.subjectTypeParameterName?.getReferencedName() == tp.name }.mapNotNull { it.boundTypeReference }
    }
    fun ownerParams(tp: dev.ide.kotlin.syntax.psi.KtTypeParameter): List<dev.ide.kotlin.syntax.psi.KtTypeParameter> =
        (tp.parent?.parent as? dev.ide.kotlin.syntax.psi.KtTypeParameterListOwner)?.typeParameters.orEmpty()
    fun visit(tp: dev.ide.kotlin.syntax.psi.KtTypeParameter) {
        val siblings = ownerParams(tp)
        // The closure of upper bounds: a bound naming a sibling parameter brings in that parameter's bounds.
        val closure = ArrayList<dev.ide.kotlin.syntax.psi.KtTypeReference>()
        val seenParams = hashSetOf(tp)
        val work = ArrayDeque(boundsOf(tp))
        while (work.isNotEmpty()) {
            val b = work.removeFirst()
            closure += b
            val be = (b.typeElement as? KtNullableType)?.innerType ?: b.typeElement
            if (be is KtUserType && be.qualifier == null && be.typeArgumentList == null) {
                siblings.firstOrNull { it.name == be.referencedName }?.let { if (seenParams.add(it)) work.addAll(boundsOf(it)) }
            }
        }
        // Every class type among the bounds and their arguments.
        fun constituents(el: KtTypeElement?, sink: MutableList<KtUserType>) {
            when (el) {
                is KtNullableType -> constituents(el.innerType, sink)
                is KtUserType -> {
                    sink += el
                    el.typeArgumentList?.arguments?.forEach { constituents(it.typeReference?.typeElement, sink) }
                }
                else -> {}
            }
        }
        val types = ArrayList<KtUserType>()
        closure.forEach { constituents(it.typeElement, types) }
        for (type in types) {
            if (type.qualifier != null) continue
            val name = type.referencedName ?: continue
            if (siblings.any { it.name == name } || name in ambiguous) continue
            val target = classes[name] ?: continue
            val params = target.typeParameters
            if (visitedClasses.add(target)) params.forEach { visit(it) }
            val args = type.typeArgumentList?.arguments.orEmpty()
            if (params.size != args.size) continue
            for (i in params.indices) {
                if (args[i].projectionKind != KtProjectionKind.NONE) {
                    edges.getOrPut(tp) { HashSet() }.add(params[i])
                    edges.getOrPut(params[i]) { HashSet() }
                }
            }
        }
    }
    visitedClasses += cls
    cls.typeParameters.forEach { visit(it) }
    fun inCycle(start: dev.ide.kotlin.syntax.psi.KtTypeParameter): Boolean {
        val seen = HashSet<dev.ide.kotlin.syntax.psi.KtTypeParameter>()
        val stack = ArrayDeque(edges[start].orEmpty())
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            if (n === start) return true
            if (seen.add(n)) stack.addAll(edges[n].orEmpty())
        }
        return false
    }
    val first = cls.typeParameters.firstOrNull { inCycle(it) } ?: return null
    return error(first, "This type parameter violates the Finite Bound Restriction", KotlinDiagnosticCodes.FINITE_BOUNDS_VIOLATION)
}

// --- type parameters in expression position ---

/**
 * TYPE_PARAMETER_IS_NOT_AN_EXPRESSION: a type parameter's name read as a value (`val x = T`, `T()`, `1 + T`,
 * `"$T"`). Only where nothing else of that name could be meant: the file declares no value, function, class or
 * label of the name and imports none.
 */
internal fun typeParameterAsExpression(ref: KtNameReferenceExpression): Diagnostic? {
    val name = ref.getReferencedName()
    if (name.isEmpty() || !name[0].isUpperCase()) return null
    when (val parent = ref.parent) {
        is KtUserType, is dev.ide.kotlin.syntax.psi.KtValueArgumentName, is dev.ide.kotlin.syntax.psi.KtCallableReferenceExpression,
        is dev.ide.kotlin.syntax.psi.KtClassLiteralExpression, is dev.ide.kotlin.syntax.psi.KtTypeConstraint, is KtQualifiedExpression -> return null
        is KtCallExpression -> {
            val grand = parent.parent
            if (grand is KtQualifiedExpression && grand.selectorExpression === parent) return null
        }
        else -> {}
    }
    typeParameterInScope(ref, name) ?: return null
    val file = ref.containingKtFile
    if (file.importDirectives.any { it.isAllUnder || (it.aliasName ?: it.importedFqName?.asString()?.substringAfterLast('.')) == name }) return null
    var clash = false
    fun visit(e: KtElement) {
        if (clash) return
        if (e is dev.ide.kotlin.syntax.psi.KtNamedDeclaration && e !is dev.ide.kotlin.syntax.psi.KtTypeParameter && e.name == name) { clash = true; return }
        if (e is dev.ide.kotlin.syntax.psi.KtLabeledExpression && e.getLabelName() == name) { clash = true; return }
        var c = e.firstChild
        while (c != null) { visit(c); c = c.nextSibling }
    }
    visit(file)
    if (clash) return null
    return error(ref, "Type parameter '$name' is not an expression", KotlinDiagnosticCodes.TYPE_PARAMETER_IS_NOT_AN_EXPRESSION)
}

// --- FirInlineDeclarationChecker (reified parameters of overrides) ---

/** REIFIED_TYPE_PARAMETER_IN_OVERRIDE: an `override` cannot make a type parameter `reified`, since a call through
 *  the overridden member passes no type. Reported on the `reified` keyword. */
internal fun reifiedTypeParameterInOverride(fn: KtNamedFunction): List<Diagnostic> {
    if (!fn.hasModifier(KtTokens.OVERRIDE_KEYWORD)) return emptyList()
    val cls = (fn.parent as? KtClassBody)?.parent as? KtClassOrObject ?: return emptyList()
    if (cls.superTypeListEntries.isEmpty() && cls !is KtEnumEntry) return emptyList()
    return fn.typeParameters.mapNotNull { tp ->
        tp.modifierList?.getModifier(KtTokens.REIFIED_KEYWORD)?.let {
            error(it, "Override by a function with reified type parameter", KotlinDiagnosticCodes.REIFIED_TYPE_PARAMETER_IN_OVERRIDE)
        }
    }
}

// --- callable references to member extensions ---

/**
 * EXTENSION_IN_CLASS_REFERENCE_NOT_ALLOWED: `Int::extInt` inside a class that declares `fun Int.extInt()` as a
 * member. A reference cannot bind the class's own instance as well as the receiver. Only when the name is a
 * member extension of an enclosing class and nothing else of that name is in view: no top-level declaration or
 * import of it, and no member of that name on the written receiver class.
 */
internal fun KotlinSemanticChecks.extensionInClassReference(ref: dev.ide.kotlin.syntax.psi.KtCallableReferenceExpression, resolver: KotlinResolver): Diagnostic? {
    val receiver = ref.receiverExpression ?: return null
    val callee = ref.callableReference ?: return null
    val name = callee.getReferencedName()
    val receiverName = when (receiver) {
        is KtNameReferenceExpression -> receiver.getReferencedName()
        // `B<*>::extensionFun` parses as an argument-less call carrying the type arguments.
        is dev.ide.kotlin.syntax.psi.KtCallExpression ->
            (receiver.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()?.takeIf { receiver.valueArgumentList == null }
                ?: return null
        else -> return null
    }
    var declaringClass: KtClassOrObject? = null
    var n: KtElement? = ref.parent
    while (n != null && n !is KtFile) {
        if (n is KtClassOrObject) {
            val named = n.declarations.filter { (it as? dev.ide.kotlin.syntax.psi.KtNamedDeclaration)?.name == name }
            if (named.isNotEmpty()) {
                // Member extension functions and properties alike (`fun B.extensionFun()`, `val B.extensionVal`).
                if (named.any { (it as? dev.ide.kotlin.syntax.psi.KtCallableDeclaration)?.receiverTypeReference == null }) return null
                declaringClass = n
                break
            }
        }
        n = n.parent
    }
    declaringClass ?: return null
    val file = ref.containingKtFile
    if (file.declarations.any { (it as? dev.ide.kotlin.syntax.psi.KtNamedDeclaration)?.name == name }) return null
    if (file.importDirectives.any { it.isAllUnder || (it.aliasName ?: it.importedFqName?.asString()?.substringAfterLast('.')) == name }) return null
    // The receiver must be a class this can see the members of.
    if (resolver.isTypeParameterInScope(receiverName, ref.textRange.startOffset)) return null
    val fqn = service.resolveTypeName(receiverName, resolver.fileContext, dev.ide.lang.kotlin.resolve.enclosingClassFqnOf(ref)) ?: return null
    if (!service.isKnownType(fqn) || !service.supertypeClosureKnown(fqn)) return null
    // A member of the receiver class wins over the enclosing class's member extension; the extension itself, when
    // the receiver is that class, is not such a member.
    if (service.ownAndInheritedMembers(fqn).any { it.name == name && it.receiverTypeFqn == null }) return null
    return error(callee, "'$name' is a member and an extension at the same time. References to such elements are not allowed", KotlinDiagnosticCodes.EXTENSION_IN_CLASS_REFERENCE_NOT_ALLOWED)
}

// --- small syntactic rules ---

/** UNSUPPORTED_CLASS_LITERALS_WITH_EMPTY_LHS: `::class` with nothing on its left. */
internal fun emptyLhsClassLiteral(e: dev.ide.kotlin.syntax.psi.KtClassLiteralExpression): Diagnostic? {
    if (e.receiverExpression != null) return null
    return error(e, "Class literals with empty left hand side are not yet supported", KotlinDiagnosticCodes.UNSUPPORTED_CLASS_LITERALS_WITH_EMPTY_LHS)
}

/** TYPEALIAS_SHOULD_EXPAND_TO_CLASS: a typealias whose right side is a type parameter (`typealias X<T> = T`,
 *  `= T?`) or `dynamic`, which names no class to expand to. */
internal fun typeAliasExpandsToNoClass(alias: KtTypeAlias): Diagnostic? {
    val ref = alias.typeReference ?: return null
    var el = ref.typeElement
    while (el is KtNullableType) el = el.innerType
    val bad = when (el) {
        is dev.ide.kotlin.syntax.psi.KtDynamicType -> true
        is KtUserType -> {
            val name = el.referencedName
            el.qualifier == null && el.typeArgumentList == null && name != null &&
                (alias.typeParameters.any { it.name == name } || typeParameterInScope(alias, name) != null)
        }
        else -> false
    }
    return if (bad) error(ref, "Type alias expands to a type that is not a class", KotlinDiagnosticCodes.TYPEALIAS_SHOULD_EXPAND_TO_CLASS) else null
}

/** BOUND_ON_TYPE_ALIAS_PARAMETER_NOT_ALLOWED: `typealias A<T : Number> = …`, a typealias parameter takes no bound. */
internal fun boundOnTypeAliasParameter(alias: KtTypeAlias): List<Diagnostic> =
    alias.typeParameters.mapNotNull { tp ->
        tp.extendsBound?.let { error(it, "Bounds are not allowed on type alias parameters", KotlinDiagnosticCodes.BOUND_ON_TYPE_ALIAS_PARAMETER_NOT_ALLOWED) }
    }

/** TYPE_ARGUMENTS_NOT_ALLOWED: type arguments on a type parameter (`T<Int>`), which takes none. */
internal fun typeArgumentsOnTypeParameter(type: KtUserType): Diagnostic? {
    if (type.qualifier != null || type.parent is KtUserType) return null
    val args = type.typeArgumentList ?: return null
    val name = type.referencedName ?: return null
    typeParameterInScope(type, name) ?: return null
    if (declaresClassifier(type.containingKtFile, name)) return null
    return error(args, "Type arguments are not allowed for type parameters", KotlinDiagnosticCodes.TYPE_ARGUMENTS_NOT_ALLOWED)
}
