package dev.ide.lang.kotlin

import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtClassBody
import dev.ide.kotlin.syntax.psi.KtClassOrObject
import dev.ide.kotlin.syntax.psi.KtDeclaration
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtEnumEntry
import dev.ide.kotlin.syntax.psi.KtFile
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtNullableType
import dev.ide.kotlin.syntax.psi.KtObjectDeclaration
import dev.ide.kotlin.syntax.psi.KtProperty
import dev.ide.kotlin.syntax.psi.KtPropertyAccessor
import dev.ide.kotlin.syntax.psi.KtQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtFunctionLiteral
import dev.ide.kotlin.syntax.psi.KtParameter
import dev.ide.kotlin.syntax.psi.KtClass
import dev.ide.kotlin.syntax.psi.KtSuperExpression
import dev.ide.kotlin.syntax.psi.KtTokens
import dev.ide.kotlin.syntax.psi.KtTypeAlias
import dev.ide.kotlin.syntax.psi.KtTypeElement
import dev.ide.kotlin.syntax.psi.KtUserType
import dev.ide.lang.dom.Diagnostic

// Round 6 of the K2 ports (see KotlinRound6PortedChecks.kt): classes, enums, constructors, supertypes and `super`.

// --- FirInlineDeclarationChecker.checkSuperCalls ---

/**
 * SUPER_CALL_FROM_PUBLIC_INLINE: `super.member` in the body of a public-API inline function (or inline property
 * accessor), lambdas and object literals in that body included. The call is copied into callers, which cannot
 * make a non-virtual call into another class. A `super` of an object literal or an enum entry's body is local
 * to the inlined code and stays allowed, as does a member the file declares non-public (another error).
 */
internal fun superCallFromPublicInline(sup: KtSuperExpression): Diagnostic? {
    val q = sup.parent as? KtQualifiedExpression ?: return null
    if (q.receiverExpression !== sup) return null
    // The member or top-level function (or accessor) whose body holds the call.
    var node: KtElement? = sup.parent
    var host: KtDeclaration? = null
    while (node != null && node !is KtFile) {
        when (node) {
            is KtNamedFunction -> {
                if (isMemberOrTopLevel(node)) { host = node; break }
                // A local named function is a body of its own; an anonymous function or a member of an object
                // literal is part of the enclosing inline body.
                if (node.name != null && !isObjectLiteralMember(node)) return null
            }
            is KtPropertyAccessor -> {
                val prop = node.property ?: return null
                if (isMemberOrTopLevel(prop)) { host = node; break }
                if (!isObjectLiteralMember(prop)) return null
            }
            is KtClassOrObject -> if (!(node is KtObjectDeclaration && node.isObjectLiteral())) return null
            else -> {}
        }
        node = node.parent
    }
    val owner: KtDeclaration = when (host) {
        is KtNamedFunction -> host.takeIf { it.hasModifier(KtTokens.INLINE_KEYWORD) } ?: return null
        is KtPropertyAccessor -> {
            val prop = host.property ?: return null
            if (!host.hasModifier(KtTokens.INLINE_KEYWORD) && !prop.hasModifier(KtTokens.INLINE_KEYWORD)) return null
            prop
        }
        else -> return null
    }
    if (!KotlinInlineChecks.isPublicApi(owner)) return null
    // The class whose supertype the call goes to: the labeled one, else the nearest enclosing class.
    val label = sup.getLabelName()
    var cls: KtElement? = sup.parent
    while (cls != null && !(cls is KtClassOrObject && (label == null || cls.name == label))) cls = cls.parent
    val target = cls as? KtClassOrObject ?: return null
    if (target is KtEnumEntry || (target is KtObjectDeclaration && target.isObjectLiteral())) return null
    // A member this file declares non-public is NON_PUBLIC_CALL_FROM_PUBLIC_INLINE's business, not this one's.
    val name = when (val sel = q.selectorExpression) {
        is KtNameReferenceExpression -> sel.getReferencedName()
        is KtCallExpression -> (sel.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
        else -> null
    } ?: return null
    if (nonPublicDeclarationNamed(sup.containingKtFile, name)) return null
    return error(sup, "Accessing super members from public-API inline function is deprecated", KotlinDiagnosticCodes.SUPER_CALL_FROM_PUBLIC_INLINE)
}

/** A function or property declared directly in a file or in the body of a named class (not an object literal or
 *  an enum entry's body). */
private fun isMemberOrTopLevel(d: KtDeclaration): Boolean {
    val parent = d.parent
    if (parent is KtFile) return true
    val cls = (parent as? KtClassBody)?.parent as? KtClassOrObject ?: return false
    return cls !is KtEnumEntry && !(cls is KtObjectDeclaration && cls.isObjectLiteral())
}

private fun isObjectLiteralMember(d: KtDeclaration): Boolean {
    val cls = (d.parent as? KtClassBody)?.parent
    return cls is KtObjectDeclaration && cls.isObjectLiteral()
}

private fun nonPublicDeclarationNamed(file: KtFile, name: String): Boolean {
    var found = false
    fun visit(e: KtElement) {
        if (found) return
        if (e is KtDeclaration && (e is KtNamedFunction || e is KtProperty) && (e as? dev.ide.kotlin.syntax.psi.KtNamedDeclaration)?.name == name) {
            if (e.hasModifier(KtTokens.PRIVATE_KEYWORD) ||
                (e.hasModifier(KtTokens.INTERNAL_KEYWORD) && e.annotationEntries.none { it.shortName?.asString() == "PublishedApi" })
            ) { found = true; return }
        }
        var c = e.firstChild
        while (c != null) { visit(c); c = c.nextSibling }
    }
    visit(file)
    return found
}

// --- FirModifierChecker (ModifierCheckerHelpers' compatibility table) ---

/**
 * INCOMPATIBLE_MODIFIERS for the pairs the table registers as compatible for classes only: `private` with `open`
 * or `abstract` on a function, property, accessor or parameter. A private member cannot be overridden, so it can
 * be neither. Both modifiers are reported, as K2 does.
 */
internal fun privateWithOpenOrAbstract(decl: KtDeclaration): List<Diagnostic> {
    if (decl !is KtNamedFunction && decl !is KtProperty && decl !is KtParameter && decl !is KtPropertyAccessor) return emptyList()
    val ml = decl.modifierList ?: return emptyList()
    val private = ml.getModifier(KtTokens.PRIVATE_KEYWORD) ?: return emptyList()
    val other = ml.getModifier(KtTokens.ABSTRACT_KEYWORD) ?: ml.getModifier(KtTokens.OPEN_KEYWORD) ?: return emptyList()
    return listOf(
        error(private, "Modifier 'private' is incompatible with '${other.text}'", KotlinDiagnosticCodes.INCOMPATIBLE_MODIFIERS),
        error(other, "Modifier '${other.text}' is incompatible with 'private'", KotlinDiagnosticCodes.INCOMPATIBLE_MODIFIERS),
    )
}

// --- FirConflictsChecker (enum entries against Enum's members) ---

/**
 * REDECLARATION: an enum entry named `name` or `ordinal` clashes with the property every enum class inherits
 * from `Enum`. K2 reports the entry and the enum class.
 */
internal fun enumEntryNamedLikeEnumMember(entry: KtEnumEntry): List<Diagnostic> {
    val name = entry.name ?: return emptyList()
    if (name != "name" && name != "ordinal") return emptyList()
    val at = entry.nameIdentifier ?: return emptyList()
    val message = "Conflicting declarations: enum entry '$name' and 'Enum.$name'"
    val out = arrayListOf(error(at, message, KotlinDiagnosticCodes.CONFLICTING_DECLARATION))
    val cls = (entry.parent as? KtClassBody)?.parent as? KtClass
    cls?.nameIdentifier?.let { out += error(it, message, KotlinDiagnosticCodes.CONFLICTING_DECLARATION) }
    return out
}

// --- FirUninitializedEnumChecker ---

/**
 * UNINITIALIZED_ENUM_ENTRY: an enum entry read while the entries are still being built. A member property's
 * initializer or an `init` block of the enum class runs inside every entry's constructor, before any entry is
 * stored, so every entry is uninitialized there (`val x = when (this) { A -> 1 }`). An entry's own constructor
 * arguments and the `init` blocks of its body run before that entry and the ones after it exist (`A1(A2)`).
 * Read by its bare name or through the enum's simple name (`E.A`); a lazy (delegated) property, a function or
 * accessor body, and anything in a nested class run later and are left alone.
 */
internal fun uninitializedEnumEntry(ref: KtNameReferenceExpression): Diagnostic? {
    val name = ref.getReferencedName()
    val parent = ref.parent
    if (parent is KtUserType || parent is dev.ide.kotlin.syntax.psi.KtValueArgumentName) return null
    if (parent is KtCallExpression && parent.calleeExpression === ref) return null
    var qualifier: String? = null
    if (parent is KtQualifiedExpression) {
        if (parent.receiverExpression === ref) {
            // `A.x`: the bare entry as a receiver is still a read of it.
        } else {
            if (parent !is dev.ide.kotlin.syntax.psi.KtDotQualifiedExpression) return null
            qualifier = (parent.receiverExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
        }
    }
    // The context the read runs in, walking out from it.
    var node: KtElement = ref
    var cameFrom: KtElement = ref
    while (true) {
        val p = node.parent ?: return null
        cameFrom = node
        node = p
        when (node) {
            is KtFile, is KtNamedFunction, is KtPropertyAccessor, is KtObjectDeclaration -> return null
            is dev.ide.kotlin.syntax.psi.KtClassInitializer -> break
            is KtProperty -> if (node.parent is KtClassBody) break
            is KtEnumEntry -> if (cameFrom is dev.ide.kotlin.syntax.psi.KtInitializerList) break else return null
            is KtClassOrObject -> return null
            else -> {}
        }
    }
    val holder = node
    // The class body the context belongs to, and the entry whose body or arguments it is in, if any.
    val entry: KtEnumEntry?
    val enumClass: KtClass
    when (holder) {
        is KtEnumEntry -> {
            entry = holder
            enumClass = (holder.parent as? KtClassBody)?.parent as? KtClass ?: return null
        }
        else -> {
            val owner = (holder.parent as? KtClassBody)?.parent ?: return null
            if (owner is KtEnumEntry) {
                if (holder !is dev.ide.kotlin.syntax.psi.KtClassInitializer) return null // a property of an entry's body
                entry = owner
                enumClass = (owner.parent as? KtClassBody)?.parent as? KtClass ?: return null
            } else {
                entry = null
                enumClass = owner as? KtClass ?: return null
            }
        }
    }
    if (!enumClass.isEnum() || enumClass.parent !is KtFile && enumClass.parent !is KtClassBody) return null
    if (holder is KtProperty && (holder.hasDelegate() || holder.initializer == null)) return null
    if (qualifier != null && qualifier != enumClass.name) return null
    val entries = enumClass.declarations.filterIsInstance<KtEnumEntry>()
    val index = entries.indexOfFirst { it.name == name }
    if (index < 0) return null
    if (entry != null && index < entries.indexOf(entry)) return null
    // A lambda among an entry's arguments may be stored and run once every entry exists.
    if (holder is KtEnumEntry && generateSequence(ref.parent) { it.parent }.takeWhile { it !== holder }.any { it is KtFunctionLiteral }) return null
    // A bare name could be something nearer: a constructor parameter, a member, or a local or lambda parameter.
    if (qualifier == null) {
        if (enumClass.primaryConstructorParameters.any { it.name == name }) return null
        if (enumClass.declarations.any { it !is KtEnumEntry && (it as? dev.ide.kotlin.syntax.psi.KtNamedDeclaration)?.name == name }) return null
        if (entry != null && entry.declarations.any { (it as? dev.ide.kotlin.syntax.psi.KtNamedDeclaration)?.name == name }) return null
        var n: KtElement? = ref.parent
        while (n != null && n !== holder) {
            when (n) {
                is dev.ide.kotlin.syntax.psi.KtBlockExpression -> if (n.statements.any { (it as? dev.ide.kotlin.syntax.psi.KtNamedDeclaration)?.name == name || it is dev.ide.kotlin.syntax.psi.KtDestructuringDeclaration }) return null
                is KtFunctionLiteral -> if (n.valueParameters.isNotEmpty() || name == "it") return null
                else -> {}
            }
            n = n.parent
        }
    }
    return error(ref, "Enum entry '$name' is uninitialized here", KotlinDiagnosticCodes.UNINITIALIZED_ENUM_ENTRY)
}

// --- FirFunInterfaceDeclarationChecker ---

/**
 * The shape of a `fun interface`: exactly one abstract function (FUN_INTERFACE_WRONG_COUNT_OF_ABSTRACT_MEMBERS),
 * no abstract property (FUN_INTERFACE_CANNOT_HAVE_ABSTRACT_PROPERTIES), and a single abstract function that is
 * neither generic (FUN_INTERFACE_ABSTRACT_METHOD_WITH_TYPE_PARAMETERS) nor declares default values
 * (FUN_INTERFACE_ABSTRACT_METHOD_WITH_DEFAULT_VALUE). Judged only when every supertype is an interface of this
 * file, so the whole member set is in view; a member body or initializer makes it concrete, and the nearest
 * declaration of a name and arity wins over the one it overrides.
 */
internal fun funInterfaceShape(cls: KtClassOrObject): List<Diagnostic> {
    if (cls !is KtClass || !cls.isInterface() || !cls.hasModifier(KtTokens.FUN_KEYWORD)) return emptyList()
    if (cls.hasModifier(KtTokens.EXPECT_KEYWORD) || cls.parent !is KtFile && cls.parent !is KtClassBody) return emptyList()
    val funKw = cls.modifierList?.getModifier(KtTokens.FUN_KEYWORD) ?: return emptyList()
    val file = cls.containingKtFile
    val interfaces = HashMap<String, KtClass>()
    var ambiguous = false
    fun collect(e: KtElement) {
        if (e is KtClass && e !is KtEnumEntry) e.name?.let { if (interfaces.put(it, e) != null) ambiguous = true }
        var c = e.firstChild
        while (c != null) { if (c !is dev.ide.kotlin.syntax.psi.KtBlockExpression) collect(c); c = c.nextSibling }
    }
    collect(file)
    if (ambiguous) return emptyList()
    // Members by key (name and arity for functions, name for properties), the most derived declaration first.
    val functions = LinkedHashMap<String, KtNamedFunction>()
    val properties = LinkedHashMap<String, KtProperty>()
    val visited = HashSet<KtClass>()
    val queue = ArrayDeque<KtClass>().apply { add(cls) }
    while (queue.isNotEmpty()) {
        val c = queue.removeFirst()
        if (!visited.add(c)) continue
        if (!c.isInterface()) return emptyList()
        for (d in c.declarations) when (d) {
            is KtNamedFunction -> {
                val name = d.name ?: return emptyList()
                if (name in ANY_MEMBER_NAMES) return emptyList()
                functions.getOrPut("$name/${d.valueParameters.size}/${d.receiverTypeReference != null}") { d }
            }
            is KtProperty -> properties.getOrPut((d.name ?: return emptyList()) + "/${d.receiverTypeReference != null}") { d }
            else -> {}
        }
        for (entry in c.superTypeListEntries) {
            val type = entry.typeReference?.typeElement as? KtUserType ?: return emptyList()
            if (type.qualifier != null) return emptyList()
            val name = type.referencedName ?: return emptyList()
            if (name == "Any") continue
            val sup = interfaces[name] ?: return emptyList()
            if (c.typeParameters.any { it.name == name }) return emptyList()
            queue.add(sup)
        }
    }
    val out = ArrayList<Diagnostic>()
    for (p in properties.values) {
        if (p.initializer != null || p.getter != null || p.hasDelegate()) continue
        val own = p.parent?.parent === cls
        out += error(if (own) p.valOrVarKeyword else funKw, "Fun interfaces cannot have abstract properties", KotlinDiagnosticCodes.FUN_INTERFACE_SHAPE)
    }
    val abstract = functions.values.filter { it.bodyExpression == null }
    if (abstract.size != 1) {
        out += error(funKw, "Fun interfaces must have exactly one abstract method", KotlinDiagnosticCodes.FUN_INTERFACE_SHAPE)
        return out
    }
    val fn = abstract.single()
    val own = fn.parent?.parent === cls
    fn.typeParameterList?.let {
        out += error(if (own) it else funKw, "Single abstract member cannot declare type parameters", KotlinDiagnosticCodes.FUN_INTERFACE_SHAPE)
    }
    for (p in fn.valueParameters) {
        if (p.defaultValue != null) {
            out += error(if (own) p else funKw, "Single abstract member cannot declare default values", KotlinDiagnosticCodes.FUN_INTERFACE_SHAPE)
        }
    }
    return out
}

private val ANY_MEMBER_NAMES = setOf("equals", "hashCode", "toString")

// --- FirSuperReferenceChecker / super qualifier resolution ---

/**
 * NOT_A_SUPERTYPE: `super<X>` where `X` is not one of the class's own supertypes (`super<String>`, `super<E>` for
 * a type parameter, `super<C>` from an inner class that does not extend `C`, `super<G<String>>` over `G<Int>`).
 * Supertypes and the qualifier are compared by class name after following this file's typealiases, and by their
 * type arguments as written when both sides have them. A class whose supertypes are not all plain class types
 * (a function type among them), or that writes none, is left alone.
 */
internal fun notASupertype(sup: KtSuperExpression): Diagnostic? {
    val qualifier = sup.superTypeQualifier?.takeIf { it.text.isNotBlank() } ?: return null
    val label = sup.getLabelName()
    // The class whose body holds the call: a `super` in a class header (`class Inner : A(super<B>.f())`) belongs
    // to the class around it.
    var n: KtElement? = sup.parent
    var from: KtElement = sup
    while (n != null && !(n is KtClassOrObject && from is KtClassBody && (label == null || n.name == label))) { from = n; n = n.parent }
    val cls = n as? KtClassOrObject ?: return null
    if (cls is KtEnumEntry) return null
    val entries = cls.superTypeListEntries
    if (entries.isEmpty()) return null
    val file = sup.containingKtFile
    if (file.importDirectives.any { it.aliasName != null }) return null
    val aliases = HashMap<String, KtTypeAlias>()
    val dup = HashSet<String>()
    fun collect(e: KtElement) {
        if (e is KtTypeAlias) e.name?.let { if (aliases.put(it, e) != null) dup += it }
        var c = e.firstChild
        while (c != null) { collect(c); c = c.nextSibling }
    }
    collect(file)
    if (dup.isNotEmpty()) return null
    val supers = entries.map { expandHead(it.typeReference?.typeElement, aliases) ?: return null }
    val q = qualifier.typeElement
    if (q !is KtUserType) return error(qualifier, "Not an immediate supertype", KotlinDiagnosticCodes.NOT_A_SUPERTYPE)
    val (qHead, qArgs) = expandHead(q, aliases) ?: return null
    if (qHead == "Any") return null
    val match = supers.any { (head, args) -> head == qHead && (qArgs == null || args == null || args == qArgs || (qArgs + args).any { "." in it }) }
    if (match) return null
    return error(qualifier, "Not an immediate supertype", KotlinDiagnosticCodes.NOT_A_SUPERTYPE)
}

/** The class name a type names after this file's typealiases, with its type arguments as written (null when they
 *  are not written or cannot be followed through an alias); null for anything but a class type. */
private fun expandHead(el: KtTypeElement?, aliases: Map<String, KtTypeAlias>): Pair<String, List<String>?>? {
    var type = el as? KtUserType ?: return null
    var args: List<String>? = argTexts(type)
    for (step in 0 until 5) {
        val name = type.referencedName ?: return null
        val alias = (if (type.qualifier == null) aliases[name] else null) ?: return name to args
        val rhs = alias.typeReference?.typeElement as? KtUserType ?: return null
        val params = alias.typeParameters.mapNotNull { it.name }
        val rhsArgs = argTexts(rhs)
        val useArgs = args
        args = when {
            rhsArgs == null -> null
            params.isEmpty() -> rhsArgs
            useArgs == null || useArgs.size != params.size -> null
            rhsArgs.any { a -> a !in params && params.any { p -> mentionsName(a, p) } } -> null
            else -> {
                val sub = params.zip(useArgs).toMap()
                rhsArgs.map { sub[it] ?: it }
            }
        }
        type = rhs
    }
    return null
}

private fun argTexts(type: KtUserType): List<String>? =
    type.typeArgumentList?.arguments?.map { it.text.filterNot(Char::isWhitespace) }

/** Whether [text] mentions the identifier [name] as a whole word. */
private fun mentionsName(text: String, name: String): Boolean {
    var i = text.indexOf(name)
    while (i >= 0) {
        val before = text.getOrNull(i - 1)
        val after = text.getOrNull(i + name.length)
        if ((before == null || !before.isLetterOrDigit() && before != '_') && (after == null || !after.isLetterOrDigit() && after != '_')) return true
        i = text.indexOf(name, i + 1)
    }
    return false
}

// --- FirMissingConstructorKeywordSyntaxChecker ---

/** MISSING_CONSTRUCTOR_KEYWORD: a primary constructor with modifiers or annotations but no `constructor` keyword
 *  (`class A private (val x: Int)`). */
internal fun missingConstructorKeyword(ctor: dev.ide.kotlin.syntax.psi.KtPrimaryConstructor): Diagnostic? {
    if (ctor.modifierList == null) return null
    var c = ctor.firstChild
    while (c != null) {
        if (c.elementType == KtTokens.CONSTRUCTOR_KEYWORD) return null
        c = c.nextSibling
    }
    return error(ctor, "Use 'constructor' keyword after modifiers of primary constructor", KotlinDiagnosticCodes.MISSING_CONSTRUCTOR_KEYWORD)
}

// --- enum constructors ---

/** ENUM_CLASS_CONSTRUCTOR_CALL: `A(10)` constructing an enum class of this file (directly, through `Outer.A`, or
 *  through a typealias of this file), which only its entries may do. */
internal fun enumConstructorCall(call: KtCallExpression): Diagnostic? {
    val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
    val name = callee.getReferencedName()
    if (name.firstOrNull()?.isUpperCase() != true) return null
    val file = call.containingKtFile
    // Cheap first: an enum or typealias of that name among the top-level declarations, the members of a
    // top-level class, or the members of a class around the call. Most calls stop here.
    fun candidate(d: KtDeclaration) = (d is KtClass && d.isEnum() || d is KtTypeAlias) && (d as dev.ide.kotlin.syntax.psi.KtNamedDeclaration).name == name
    val plausible = file.declarations.any { d -> candidate(d) || (d is KtClassOrObject && d.declarations.any(::candidate)) } ||
        generateSequence(call.parent) { it.parent }.filterIsInstance<KtClassOrObject>().any { c -> c.declarations.any(::candidate) }
    if (!plausible) return null
    val classes = ArrayList<KtClassOrObject>()
    val others = ArrayList<KtElement>()
    fun visit(e: KtElement) {
        if (e is dev.ide.kotlin.syntax.psi.KtNamedDeclaration && e.name == name) {
            if (e is KtClassOrObject && e !is KtEnumEntry) classes += e else if (e !is dev.ide.kotlin.syntax.psi.KtTypeParameter) others += e
        }
        var c = e.firstChild
        while (c != null) { visit(c); c = c.nextSibling }
    }
    visit(file)
    if (file.importDirectives.any { it.isAllUnder || (it.aliasName ?: it.importedFqName?.asString()?.substringAfterLast('.')) == name }) return null
    val q = call.parent as? KtQualifiedExpression
    if (q != null && q.selectorExpression === call) {
        // `Outer.A()`: the receiver must name the class that declares the enum.
        val outer = (q.receiverExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
        val enum = classes.singleOrNull() as? KtClass ?: return null
        if (!enum.isEnum() || others.isNotEmpty()) return null
        val holder = (enum.parent as? KtClassBody)?.parent as? KtClassOrObject ?: return null
        if (holder.name != outer) return null
        return error(call, "Enum types cannot be instantiated", KotlinDiagnosticCodes.ENUM_CLASS_CONSTRUCTOR_CALL)
    }
    val target: KtClass = when {
        classes.size == 1 && others.isEmpty() -> classes.single() as? KtClass ?: return null
        classes.isEmpty() && others.size == 1 && others.single() is KtTypeAlias -> {
            val rhs = (others.single() as KtTypeAlias).typeReference?.typeElement as? KtUserType ?: return null
            if (rhs.qualifier != null) return null
            val aliased = rhs.referencedName ?: return null
            val found = ArrayList<KtClassOrObject>()
            fun find(e: KtElement) {
                if (e is KtClassOrObject && e !is KtEnumEntry && e.name == aliased) found += e
                var c = e.firstChild
                while (c != null) { find(c); c = c.nextSibling }
            }
            find(file)
            found.singleOrNull() as? KtClass ?: return null
        }
        else -> return null
    }
    if (!target.isEnum()) return null
    // `E(1)` may be its companion's `invoke`.
    if (target.declarations.any { it is KtObjectDeclaration && it.isCompanion() }) return null
    if (declaresFunctionNamed(file, "invoke")) return null
    // A nested enum is reached bare only from inside its holder; elsewhere the name means something else.
    if (target.parent !is KtFile) {
        val holder = (target.parent as? KtClassBody)?.parent ?: return null
        if (generateSequence(call.parent) { it.parent }.none { it === holder }) return null
    }
    return error(call, "Enum types cannot be instantiated", KotlinDiagnosticCodes.ENUM_CLASS_CONSTRUCTOR_CALL)
}

// --- FirInlineClassDeclarationChecker (recursion) ---

/** VALUE_CLASS_CANNOT_BE_RECURSIVE: a value class whose underlying property's type (nullable or not) is a value
 *  class of this file that leads back to it, so it would have to contain itself. Reported on that type. */
internal fun valueClassRecursive(cls: KtClassOrObject): Diagnostic? {
    if (cls !is KtClass || !isValueClass(cls)) return null
    val file = cls.containingKtFile
    val byName = HashMap<String, KtClass>()
    val dup = HashSet<String>()
    fun collect(e: KtElement) {
        if (e is KtClassOrObject && e !is KtEnumEntry) e.name?.let { if (byName.put(it, e as? KtClass ?: return@let) != null) dup += it }
        if (e is KtTypeAlias) e.name?.let { dup += it }
        var c = e.firstChild
        while (c != null) { collect(c); c = c.nextSibling }
    }
    collect(file)
    fun underlying(c: KtClass): Pair<dev.ide.kotlin.syntax.psi.KtTypeReference, KtClass?>? {
        val ref = c.primaryConstructorParameters.singleOrNull()?.typeReference ?: return null
        var el = ref.typeElement
        while (el is KtNullableType) el = el.innerType
        val user = el as? KtUserType ?: return ref to null
        if (user.qualifier != null || user.typeArgumentList != null) return ref to null
        val n = user.referencedName ?: return ref to null
        if (n in dup || c.typeParameters.any { it.name == n }) return ref to null
        val next = byName[n]?.takeIf { isValueClass(it) }
        return ref to next
    }
    val (ref, first) = underlying(cls) ?: return null
    var current = first
    val seen = HashSet<KtClass>()
    while (current != null && seen.add(current)) {
        if (current === cls) return error(ref, "Value class cannot be recursive", KotlinDiagnosticCodes.VALUE_CLASS_CANNOT_BE_RECURSIVE)
        current = underlying(current)?.second
    }
    return null
}

private fun isValueClass(c: KtClass): Boolean = c.hasModifier(KtTokens.VALUE_KEYWORD) || c.hasModifier(KtTokens.INLINE_KEYWORD)

// --- FirEnumEntriesChecker-style abstract members ---

/**
 * ABSTRACT_MEMBER_NOT_IMPLEMENTED_BY_ENUM_ENTRY: an entry of an enum class that has abstract members (declared in
 * it, or left abstract from an interface of this file it implements) without a body overriding each of them.
 */
internal fun abstractMemberNotImplementedByEnumEntry(entry: KtEnumEntry): Diagnostic? {
    val enum = (entry.parent as? KtClassBody)?.parent as? KtClass ?: return null
    if (!enum.isEnum()) return null
    val file = entry.containingKtFile
    val abstract = LinkedHashSet<String>()
    val concrete = HashSet<String>()
    fun key(d: KtDeclaration): String? = when (d) {
        is KtNamedFunction -> d.name?.let { "f:$it/${d.valueParameters.size}" }
        is KtProperty -> d.name?.let { "p:$it" }
        else -> null
    }
    for (d in enum.declarations) {
        if (d is KtEnumEntry) continue
        val k = key(d) ?: continue
        if (d.hasModifier(KtTokens.ABSTRACT_KEYWORD)) abstract += k else concrete += k
    }
    for (entryRef in enum.superTypeListEntries) {
        val type = entryRef.typeReference?.typeElement as? KtUserType ?: return null
        val name = type.referencedName ?: return null
        val iface = file.declarations.filterIsInstance<KtClass>().singleOrNull { it.name == name }
        if (iface == null || !iface.isInterface() || iface.superTypeListEntries.isNotEmpty()) return null
        for (d in iface.declarations) {
            val k = key(d) ?: continue
            val isAbstract = when (d) {
                is KtNamedFunction -> d.bodyExpression == null
                is KtProperty -> d.initializer == null && d.getter == null && !d.hasDelegate()
                else -> false
            }
            if (isAbstract && k !in concrete) abstract += k
        }
    }
    if (abstract.isEmpty()) return null
    val implemented = entry.declarations.mapNotNull { if (it.hasModifier(KtTokens.OVERRIDE_KEYWORD)) key(it) else null }.toSet()
    if (abstract.all { it in implemented }) return null
    val at = entry.nameIdentifier ?: return null
    return error(at, "Enum entry '${entry.name}' does not implement all abstract members of its enum class", KotlinDiagnosticCodes.ABSTRACT_MEMBER_NOT_IMPLEMENTED_BY_ENUM_ENTRY)
}

// --- supertype calls on function types ---

/** NO_CONSTRUCTOR: a supertype entry that calls a function type (`() -> Int()`, `Function0<Int>()`,
 *  `SuspendFunction0<Int>()`): those are interfaces, with no constructor to call. Reported on the argument list. */
internal fun functionTypeSupertypeCall(entry: dev.ide.kotlin.syntax.psi.KtSuperTypeCallEntry): Diagnostic? {
    val args = entry.valueArgumentList ?: return null
    val ref = entry.typeReference ?: return null
    val el: Any? = ref.typeElement ?: ref.children.firstOrNull { it is KtTypeElement }
    val isFunction = when (el) {
        is dev.ide.kotlin.syntax.psi.KtFunctionType -> true
        is KtUserType -> {
            val name = el.referencedName ?: return null
            val q = el.qualifier?.text?.filterNot(Char::isWhitespace)
            SUPERTYPE_FUNCTION_NAME.matches(name) && (q == null || q == "kotlin" || q == "kotlin.coroutines") &&
                (q != null || !declaresClassifier(entry.containingKtFile, name))
        }
        else -> ref.text.contains("->") && ref.text.trim().let { it.startsWith("(") || it.startsWith("suspend") }
    }
    if (!isFunction) return null
    return error(args, "This class does not have a constructor", KotlinDiagnosticCodes.NO_CONSTRUCTOR)
}

private val SUPERTYPE_FUNCTION_NAME = Regex("""(Suspend)?Function\d+""")

// --- protected constructors ---

/**
 * PROTECTED_CONSTRUCTOR_NOT_IN_SUPER_CALL: `A()` from inside a subclass of `A` calling a `protected` constructor,
 * which only a supertype call or a delegation call may do. The class and its constructors are this file's; the
 * constructor is the only one of that arity, or the only one whose parameter types the literal arguments match.
 */
internal fun protectedConstructorNotInSuperCall(call: KtCallExpression): Diagnostic? {
    val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
    if (call.parent is KtQualifiedExpression && (call.parent as KtQualifiedExpression).selectorExpression === call) return null
    if (call.typeArgumentList != null) return null
    val name = callee.getReferencedName()
    if (name.firstOrNull()?.isUpperCase() != true) return null
    val file = call.containingKtFile
    if (file.importDirectives.any { (it.aliasName ?: it.importedFqName?.asString()?.substringAfterLast('.')) == name }) return null
    val top = file.declarations
    val named = top.filter { (it as? dev.ide.kotlin.syntax.psi.KtNamedDeclaration)?.name == name }
    val cls: KtClass = when (val d = named.singleOrNull()) {
        is KtClass -> d
        is KtTypeAlias -> {
            val rhs = d.typeReference?.typeElement as? KtUserType ?: return null
            if (rhs.qualifier != null || rhs.typeArgumentList != null) return null
            top.filter { (it as? dev.ide.kotlin.syntax.psi.KtNamedDeclaration)?.name == rhs.referencedName }.singleOrNull() as? KtClass ?: return null
        }
        else -> return null
    }
    if (cls.isInterface() || cls.isEnum() || cls.typeParameters.isNotEmpty()) return null
    val args = call.valueArguments
    if (args.any { it.getArgumentName() != null || it.isSpread }) return null
    val ctors: List<KtDeclaration> = listOfNotNull<KtDeclaration>(cls.primaryConstructor) + cls.secondaryConstructors
    fun params(d: KtDeclaration): List<dev.ide.kotlin.syntax.psi.KtParameter> = when (d) {
        is dev.ide.kotlin.syntax.psi.KtPrimaryConstructor -> d.valueParameters
        is dev.ide.kotlin.syntax.psi.KtSecondaryConstructor -> d.valueParameters
        else -> emptyList()
    }
    if (ctors.any { c -> params(c).any { it.isVarArg || it.defaultValue != null } }) return null
    var candidates = ctors.filter { params(it).size == args.size }
    if (candidates.size > 1) {
        val types = args.map { literalArgumentType(it.getArgumentExpression()) ?: return null }
        candidates = candidates.filter { c -> params(c).map { it.typeReference?.text?.filterNot(Char::isWhitespace) } == types }
    }
    val ctor = candidates.singleOrNull() ?: return null
    if (!ctor.hasModifier(KtTokens.PROTECTED_KEYWORD)) return null
    // `A(1)` may be a companion's `invoke`.
    if (cls.declarations.any { it is KtObjectDeclaration && it.isCompanion() } || declaresFunctionNamed(file, "invoke")) return null
    // Inside a subclass (by a direct supertype naming the class or the alias), not inside the class itself.
    val inSubclass = generateSequence(call.parent) { it.parent }.filterIsInstance<KtClassOrObject>().any { c ->
        c !== cls && c.superTypeListEntries.any { e ->
            val t = e.typeReference?.typeElement as? KtUserType
            t != null && t.qualifier == null && (t.referencedName == name || t.referencedName == cls.name)
        }
    }
    if (!inSubclass) return null
    if (generateSequence(call.parent) { it.parent }.any { it === cls }) return null
    return error(callee, "Protected constructor of '${cls.name}' can only be called from a super call", KotlinDiagnosticCodes.PROTECTED_CONSTRUCTOR_NOT_IN_SUPER_CALL)
}

/** The written type name of a literal argument: `1` Int, `1.0` Double, `""` String, `'c'` Char, `true` Boolean. */
private fun literalArgumentType(e: KtExpression?): String? = when (e) {
    is dev.ide.kotlin.syntax.psi.KtStringTemplateExpression -> "String"
    is dev.ide.kotlin.syntax.psi.KtConstantExpression -> {
        val t = e.text
        when {
            t == "true" || t == "false" -> "Boolean"
            t.startsWith("'") -> "Char"
            t.endsWith("L") -> "Long"
            t.endsWith("f") || t.endsWith("F") -> "Float"
            t.endsWith("u") || t.endsWith("U") || t.endsWith("uL") || t.endsWith("UL") -> null
            t.contains('.') || (t.contains('e') || t.contains('E')) && !t.startsWith("0x") && !t.startsWith("0X") -> "Double"
            t == "null" -> null
            else -> "Int"
        }
    }
    else -> null
}
