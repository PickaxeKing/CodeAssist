package dev.ide.lang.kotlin

import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtClassOrObject
import dev.ide.kotlin.syntax.psi.KtDeclaration
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtEnumEntry
import dev.ide.kotlin.syntax.psi.KtFile
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtObjectDeclaration
import dev.ide.kotlin.syntax.psi.KtProperty
import dev.ide.kotlin.syntax.psi.KtPropertyAccessor
import dev.ide.kotlin.syntax.psi.KtQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtLambdaExpression
import dev.ide.kotlin.syntax.psi.KtParameter
import dev.ide.kotlin.syntax.psi.KtClass
import dev.ide.kotlin.syntax.psi.KtTokens
import dev.ide.kotlin.syntax.psi.KtUserType
import dev.ide.lang.dom.Diagnostic

// Round 6 of the K2 ports (see KotlinRound6PortedChecks.kt): annotations, their targets and their arguments.

// --- FirJvmNameChecker / FirJvmExposeBoxedChecker ---

/** ILLEGAL_JVM_NAME: `@JvmName("with.dot")` (or `@JvmExposeBoxed`) naming something the JVM cannot call a method:
 *  empty, or holding `.`, `;`, `[`, `/`, `<`, `>`, `:` or `\`. */
internal fun illegalJvmName(entry: dev.ide.kotlin.syntax.psi.KtAnnotationEntry): Diagnostic? {
    val short = entry.shortName?.asString() ?: return null
    if (short != "JvmName" && short != "JvmExposeBoxed") return null
    if (fileDeclaresClass(entry.containingKtFile, short)) return null
    val arg = entry.valueArguments.singleOrNull() ?: return null
    val str = arg.getArgumentExpression() as? dev.ide.kotlin.syntax.psi.KtStringTemplateExpression ?: return null
    if (str.entries.any { it !is dev.ide.kotlin.syntax.psi.KtLiteralStringTemplateEntry }) return null
    val value = str.entries.joinToString("") { it.text }
    if (short == "JvmExposeBoxed" && value.isEmpty()) return null
    if (value.isNotEmpty() && value.none { it in ILLEGAL_JVM_NAME_CHARS }) return null
    return error(entry, "Illegal JVM name", KotlinDiagnosticCodes.ILLEGAL_JVM_NAME)
}

private val ILLEGAL_JVM_NAME_CHARS = setOf('.', ';', '[', '/', '<', '>', ':', '\\')

// --- FirAnnotationChecker (file use-site target) ---

/** INAPPLICABLE_FILE_TARGET: `@file:` on an annotation that is not among the file's own, which come before the
 *  `package` directive; anywhere else it lands on a declaration. Reported on the `file` target. */
internal fun inapplicableFileTarget(e: KtElement): Diagnostic? {
    if (e !is dev.ide.kotlin.syntax.psi.KtAnnotationEntry && e !is dev.ide.kotlin.syntax.psi.KtAnnotation) return null
    // On a type, `@file:` is a use-site target the type cannot have: WRONG_ANNOTATION_TARGET_WITH_USE_SITE_TARGET.
    if ((e.parent as? dev.ide.kotlin.syntax.psi.KtModifierList)?.parent is dev.ide.kotlin.syntax.psi.KtTypeReference) return null
    var p = e.parent
    while (p != null && p !is KtFile) {
        if (p is dev.ide.kotlin.syntax.psi.KtFileAnnotationList) return null
        if (p is dev.ide.kotlin.syntax.psi.KtAnnotation) return null // the group carries the target
        p = p.parent
    }
    var c = e.firstChild
    while (c != null) {
        if (c is dev.ide.kotlin.syntax.psi.KtAnnotationUseSiteTarget) {
            return if (c.text.trim() == "file") error(c, "'@file:' annotations can only be applied before package declaration", KotlinDiagnosticCodes.INAPPLICABLE_FILE_TARGET) else null
        }
        if (c is dev.ide.kotlin.syntax.psi.KtAnnotationEntry) return null
        c = c.nextSibling
    }
    return null
}

// --- FirAnnotationClassDeclarationChecker (default values) ---

/**
 * ANNOTATION_PARAMETER_DEFAULT_VALUE_MUST_BE_CONSTANT: an annotation class parameter whose default value reads a
 * non-`const` property or calls a function of this file (`= iVal`, `= 1 + iFun()`, `= arrayOf(*x)`). Only names
 * this file declares at the top level or in a named object are judged; anything else may be a constant.
 */
internal fun annotationDefaultNotConstant(p: dev.ide.kotlin.syntax.psi.KtParameter): Diagnostic? {
    val ctor = p.parent?.parent as? dev.ide.kotlin.syntax.psi.KtPrimaryConstructor ?: return null
    val cls = ctor.parent as? KtClass ?: return null
    if (!cls.isAnnotation()) return null
    val default = p.defaultValue ?: return null
    val file = p.containingKtFile
    val topLevel = file.declarations
    var bad = false
    fun nonConstProperty(d: KtElement?): Boolean = d is KtProperty && !d.hasModifier(KtTokens.CONST_KEYWORD)
    fun visit(e: KtElement) {
        if (bad) return
        when (e) {
            is dev.ide.kotlin.syntax.psi.KtLambdaExpression, is KtObjectDeclaration -> return
            is KtNameReferenceExpression -> {
                val name = e.getReferencedName()
                val parent = e.parent
                if (parent is KtUserType || parent is dev.ide.kotlin.syntax.psi.KtValueArgumentName) return
                if (parent is KtCallExpression && parent.calleeExpression === e) {
                    val fns = topLevel.filter { it is KtNamedFunction && it.name == name }
                    if (parent.parent !is KtQualifiedExpression && fns.isNotEmpty() &&
                        topLevel.none { it !is KtNamedFunction && (it as? dev.ide.kotlin.syntax.psi.KtNamedDeclaration)?.name == name }
                    ) bad = true
                    return
                }
                if (parent is KtQualifiedExpression && parent.selectorExpression === e) {
                    val owner = (parent.receiverExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return
                    val obj = topLevel.filterIsInstance<KtObjectDeclaration>().singleOrNull { it.name == owner } ?: return
                    if (topLevel.count { (it as? dev.ide.kotlin.syntax.psi.KtNamedDeclaration)?.name == owner } != 1) return
                    val member = obj.declarations.filter { (it as? dev.ide.kotlin.syntax.psi.KtNamedDeclaration)?.name == name }
                    if (member.size == 1 && nonConstProperty(member.single())) bad = true
                    return
                }
                if (parent is KtQualifiedExpression) return
                if (cls.primaryConstructorParameters.any { it.name == name }) return
                val decls = topLevel.filter { (it as? dev.ide.kotlin.syntax.psi.KtNamedDeclaration)?.name == name }
                if (decls.size == 1 && nonConstProperty(decls.single()) && (decls.single() as KtProperty).receiverTypeReference == null) bad = true
                return
            }
            else -> {}
        }
        var c = e.firstChild
        while (c != null) { visit(c); c = c.nextSibling }
    }
    visit(default)
    if (!bad) return null
    if (file.importDirectives.any { it.isAllUnder }) return null
    return error(default, "Default value of annotation parameter must be a compile-time constant", KotlinDiagnosticCodes.ANNOTATION_PARAMETER_DEFAULT_VALUE_MUST_BE_CONSTANT)
}

// --- FirAnnotationChecker (property use-site targets) ---

/**
 * The property use-site targets put where they cannot apply: `@get:`/`@set:`/`@setparam:`/`@property:` on
 * anything but a member or top-level property (INAPPLICABLE_TARGET_ON_PROPERTY: an accessor, a function, a class,
 * a local variable, a plain parameter), `@set:`/`@setparam:` on a `val` (INAPPLICABLE_TARGET_PROPERTY_IMMUTABLE),
 * and `@delegate:` on a property with no delegate (INAPPLICABLE_TARGET_PROPERTY_HAS_NO_DELEGATE).
 */
internal fun propertyUseSiteTarget(e: KtElement): Diagnostic? {
    if (e !is dev.ide.kotlin.syntax.psi.KtAnnotationEntry && e !is dev.ide.kotlin.syntax.psi.KtAnnotation) return null
    if (e is dev.ide.kotlin.syntax.psi.KtAnnotationEntry && e.parent is dev.ide.kotlin.syntax.psi.KtAnnotation) return null
    var target: String? = null
    var c = e.firstChild
    while (c != null) {
        if (c is dev.ide.kotlin.syntax.psi.KtAnnotationUseSiteTarget) { target = c.text.trim(); break }
        if (c is dev.ide.kotlin.syntax.psi.KtAnnotationEntry) break
        c = c.nextSibling
    }
    target ?: return null
    if (target !in PROPERTY_TARGETS) return null
    val ml = e.parent as? dev.ide.kotlin.syntax.psi.KtModifierList ?: return null
    val owner = ml.parent
    val ctorProperty = owner is dev.ide.kotlin.syntax.psi.KtParameter && owner.valOrVarKeyword != null &&
        owner.parent?.parent is dev.ide.kotlin.syntax.psi.KtPrimaryConstructor
    val memberProperty = owner is KtProperty && owner.parent !is dev.ide.kotlin.syntax.psi.KtBlockExpression
    val isProperty = ctorProperty || memberProperty
    if (!isProperty) {
        if (target == "delegate" || target == "field") return null // WRONG_ANNOTATION_TARGET_WITH_USE_SITE_TARGET's business
        val known = owner is KtNamedFunction || owner is KtClassOrObject || owner is KtPropertyAccessor ||
            (owner is KtProperty) || (owner is dev.ide.kotlin.syntax.psi.KtParameter && owner.parent?.parent !is KtPropertyAccessor) ||
            owner is dev.ide.kotlin.syntax.psi.KtSecondaryConstructor
        if (!known || owner is KtEnumEntry) return null
        return error(e, "'@$target:' annotations could be applied only to property declarations", KotlinDiagnosticCodes.PROPERTY_USE_SITE_TARGET)
    }
    when (target) {
        "set", "setparam" -> {
            val isVar = if (owner is KtProperty) owner.isVar else (owner as dev.ide.kotlin.syntax.psi.KtParameter).valOrVarKeyword?.text == "var"
            val lateinit = (owner as? KtProperty)?.hasModifier(KtTokens.LATEINIT_KEYWORD) == true
            if (!isVar && !lateinit) {
                return error(e, "'@$target:' annotations could be applied only to mutable properties", KotlinDiagnosticCodes.PROPERTY_USE_SITE_TARGET)
            }
        }
        "delegate" -> {
            if (owner is dev.ide.kotlin.syntax.psi.KtParameter || (owner as KtProperty).hasDelegate().not()) {
                return error(e, "'@delegate:' annotations could be applied only to delegated properties", KotlinDiagnosticCodes.PROPERTY_USE_SITE_TARGET)
            }
        }
    }
    return null
}

private val PROPERTY_TARGETS = setOf("get", "set", "setparam", "property", "delegate", "field")

/** WRONG_EXTENSION_FUNCTION_TYPE: `@ExtensionFunctionType` on a type that has no parameter to become the receiver
 *  (`() -> Int`, `Function0<Int>`) or is no function type at all (`Int`). */
internal fun wrongExtensionFunctionType(entry: dev.ide.kotlin.syntax.psi.KtAnnotationEntry): Diagnostic? {
    if (entry.shortName?.asString() != "ExtensionFunctionType") return null
    if (fileDeclaresClass(entry.containingKtFile, "ExtensionFunctionType")) return null
    val ml = entry.parent as? dev.ide.kotlin.syntax.psi.KtModifierList ?: return null
    val ref = ml.parent as? dev.ide.kotlin.syntax.psi.KtTypeReference ?: return null
    val bad = when (val el = ref.typeElement) {
        is dev.ide.kotlin.syntax.psi.KtFunctionType -> el.receiverTypeReference == null && el.parameters.isEmpty() && el.text.trimStart().startsWith("(")
        is KtUserType -> {
            val name = el.referencedName ?: return null
            if (el.qualifier != null || declaresClassifier(entry.containingKtFile, name)) return null
            name == "Function0" || name in PLAIN_VALUE_TYPE_NAMES
        }
        else -> false
    }
    return if (bad) error(entry, "ExtensionFunctionType is only applicable to function types with at least one parameter", KotlinDiagnosticCodes.WRONG_EXTENSION_FUNCTION_TYPE) else null
}

// --- FirAnnotationExpressionChecker (version strings) ---

/** ILLEGAL_KOTLIN_VERSION_STRING_VALUE: `@SinceKotlin("1")` / `@RequireKotlin("1.0-beta")`, a version that is not
 *  `major.minor` or `major.minor.patch` written without leading zeros. */
internal fun illegalKotlinVersionString(entry: dev.ide.kotlin.syntax.psi.KtAnnotationEntry): Diagnostic? {
    val short = entry.shortName?.asString() ?: return null
    if (short != "SinceKotlin" && short != "RequireKotlin") return null
    if (fileDeclaresClass(entry.containingKtFile, short)) return null
    val arg = entry.valueArguments.firstOrNull { it.getArgumentName()?.text?.trim().let { n -> n == null || n == "version" } } ?: return null
    if (arg.getArgumentName() == null && entry.valueArguments.indexOf(arg) != 0) return null
    val str = arg.getArgumentExpression() as? dev.ide.kotlin.syntax.psi.KtStringTemplateExpression ?: return null
    if (str.entries.any { it !is dev.ide.kotlin.syntax.psi.KtLiteralStringTemplateEntry }) return null
    val value = str.entries.joinToString("") { it.text }
    if (VERSION_REGEX.matches(value)) return null
    return error(str, "Invalid version: it should consist of up to three non-negative integers separated by dots", KotlinDiagnosticCodes.ILLEGAL_KOTLIN_VERSION_STRING_VALUE)
}

private val VERSION_REGEX = "(0|[1-9][0-9]*)".let { n -> Regex("$n\\.$n(\\.$n)?") }

// --- FirJvmExposeBoxedChecker (visibility) ---

/**
 * JVM_EXPOSE_BOXED_CANNOT_EXPOSE_PRIVATE: `@JvmExposeBoxed` on something no other class can call: a private
 * function, class, constructor or accessor (`@get:`/`@set:` reach the accessor), or anything inside a private class.
 */
internal fun jvmExposeBoxedPrivate(entry: dev.ide.kotlin.syntax.psi.KtAnnotationEntry): Diagnostic? {
    if (entry.shortName?.asString() != "JvmExposeBoxed") return null
    if (fileDeclaresClass(entry.containingKtFile, "JvmExposeBoxed")) return null
    val ml = entry.parent as? dev.ide.kotlin.syntax.psi.KtModifierList ?: return null
    val owner = ml.parent as? KtDeclaration ?: return null
    val target = entry.useSiteTarget?.trim()
    fun private(d: dev.ide.kotlin.syntax.psi.KtModifierListOwner?) = d?.hasModifier(KtTokens.PRIVATE_KEYWORD) == true
    val itself = when (owner) {
        is KtProperty -> when (target) {
            "get" -> private(owner) || private(owner.getter)
            "set" -> private(owner) || private(owner.accessors.firstOrNull { !it.isGetter })
            else -> return null
        }
        is KtPropertyAccessor -> private(owner) || private(owner.property)
        is KtNamedFunction, is KtClassOrObject, is dev.ide.kotlin.syntax.psi.KtPrimaryConstructor,
        is dev.ide.kotlin.syntax.psi.KtSecondaryConstructor -> private(owner)
        else -> return null
    }
    // An enclosing private class hides everything in it.
    val inPrivateClass = generateSequence(owner.parent) { it.parent }.any { it is KtClassOrObject && private(it) }
    if (!itself && !inPrivateClass) return null
    if (generateSequence(owner.parent) { it.parent }.any { it is dev.ide.kotlin.syntax.psi.KtBlockExpression }) return null
    return error(entry, "'@JvmExposeBoxed' cannot be applied to private declarations", KotlinDiagnosticCodes.JVM_EXPOSE_BOXED_CANNOT_EXPOSE_PRIVATE)
}
