package dev.ide.lang.kotlin

import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtClassOrObject
import dev.ide.kotlin.syntax.psi.KtDeclaration
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtEnumEntry
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtProperty
import dev.ide.kotlin.syntax.psi.KtReturnExpression
import dev.ide.kotlin.syntax.psi.KtParameter
import dev.ide.kotlin.syntax.psi.KtSuperExpression
import dev.ide.kotlin.syntax.psi.KtTypeAlias
import dev.ide.kotlin.syntax.psi.KtTypeProjection
import dev.ide.kotlin.syntax.psi.KtUserType
import dev.ide.lang.kotlin.analysis.KotlinChecker

/**
 * A sixth round of rules ported from the K2 compiler's checkers (`compiler/fir/checkers`, Apache 2.0) and from
 * the diagnostics its resolution attaches. Each function names the K2 code and checker it follows; where K2
 * decides on resolution this editor does not have, the rule keeps to the cases it can decide and reports
 * nothing on the rest. Registered from [KotlinSemanticChecks.checkers], after the earlier rounds.
 */
internal fun KotlinSemanticChecks.round6PortedCheckers(): List<KotlinChecker> = listOf(
    KotlinChecker(KtCallExpression::class) { psi ->
        reportAll(projectionOnNonClassTypeArgument(psi as KtCallExpression))
        report(enumConstructorCall(psi))
        report(protectedConstructorNotInSuperCall(psi))
        if (resolveReady) report(recursionInInline(psi, resolver))
    },
    KotlinChecker(KtSuperExpression::class) { psi ->
        report(superCallFromPublicInline(psi as KtSuperExpression))
        report(notASupertype(psi))
    },
    KotlinChecker(KtNameReferenceExpression::class) { psi ->
        report(uninitializedEnumEntry(psi as KtNameReferenceExpression))
        report(typeParameterAsExpression(psi))
    },
    KotlinChecker(KtClassOrObject::class) { psi ->
        reportAll(funInterfaceShape(psi as KtClassOrObject))
        report(finiteBoundsViolation(psi))
        report(valueClassRecursive(psi))
    },
    KotlinChecker(dev.ide.kotlin.syntax.psi.KtTypeParameter::class) { psi ->
        report(upperBoundIsArray(psi as dev.ide.kotlin.syntax.psi.KtTypeParameter))
    },
    KotlinChecker(dev.ide.kotlin.syntax.psi.KtIntersectionType::class) { psi ->
        reportAll(definitelyNotNullComponents(psi as dev.ide.kotlin.syntax.psi.KtIntersectionType))
    },
    KotlinChecker(KtProperty::class) { psi ->
        report(constValType(psi as KtProperty))
        reportAll(accessorVisibility(psi))
        report(localVariableWithTypeParameters(psi))
        if (resolveReady) report(wrongSetterParameterType(psi, resolver))
        reportAll(accessorForDelegatedProperty(psi))
        report(varOverriddenByVal(psi))
        reportAll(delegateSpecialFunctionMissing(psi))
        if (resolveReady) reportAll(delegateSpecialFunctionNoneApplicable(psi, resolver))
    },
    KotlinChecker(dev.ide.kotlin.syntax.psi.KtBinaryExpression::class) { psi ->
        if (resolveReady) report(assignmentOperatorReturningValue(psi as dev.ide.kotlin.syntax.psi.KtBinaryExpression, resolver))
        report(capturedValInitialization(psi as dev.ide.kotlin.syntax.psi.KtBinaryExpression, resolver.takeIf { resolveReady }))
        if (resolveReady) report(assignOperatorAmbiguity(psi, resolver))
    },
    KotlinChecker(dev.ide.kotlin.syntax.psi.KtSuperTypeCallEntry::class) { psi ->
        report(functionTypeSupertypeCall(psi as dev.ide.kotlin.syntax.psi.KtSuperTypeCallEntry))
    },
    KotlinChecker(KtEnumEntry::class) { psi ->
        report(abstractMemberNotImplementedByEnumEntry(psi as KtEnumEntry))
    },
    KotlinChecker(KtNamedFunction::class) { psi ->
        reportAll(reifiedTypeParameterInOverride(psi as KtNamedFunction))
        report(localInlineFunction(psi))
        report(anonymousSuspendFunction(psi))
        report(anonymousFunctionWithoutBody(psi))
        reportAll(nullableInlineParameter(psi))
    },
    KotlinChecker(dev.ide.kotlin.syntax.psi.KtAnnotationEntry::class) { psi ->
        report(illegalJvmName(psi as dev.ide.kotlin.syntax.psi.KtAnnotationEntry))
        report(inapplicableFileTarget(psi))
        report(propertyUseSiteTarget(psi))
        report(wrongExtensionFunctionType(psi))
        report(illegalKotlinVersionString(psi))
        report(jvmExposeBoxedPrivate(psi))
    },
    KotlinChecker(dev.ide.kotlin.syntax.psi.KtAnnotation::class) { psi ->
        report(inapplicableFileTarget(psi))
        report(propertyUseSiteTarget(psi))
    },
    KotlinChecker(dev.ide.kotlin.syntax.psi.KtPrimaryConstructor::class) { psi ->
        report(missingConstructorKeyword(psi as dev.ide.kotlin.syntax.psi.KtPrimaryConstructor))
    },
    KotlinChecker(dev.ide.kotlin.syntax.psi.KtPostfixExpression::class) { psi ->
        if (resolveReady) report(incDecReturningUnit(psi as KtExpression, resolver))
    },
    KotlinChecker(dev.ide.kotlin.syntax.psi.KtPrefixExpression::class) { psi ->
        if (resolveReady) report(incDecReturningUnit(psi as KtExpression, resolver))
    },
    KotlinChecker(dev.ide.kotlin.syntax.psi.KtCallableReferenceExpression::class) { psi ->
        if (resolveReady) report(extensionInClassReference(psi as dev.ide.kotlin.syntax.psi.KtCallableReferenceExpression, resolver))
    },
    KotlinChecker(dev.ide.kotlin.syntax.psi.KtWhenExpression::class) { psi ->
        report(illegalWhenSubject(psi as dev.ide.kotlin.syntax.psi.KtWhenExpression))
    },
    KotlinChecker(dev.ide.kotlin.syntax.psi.KtParameter::class) { psi ->
        report(annotationDefaultNotConstant(psi as dev.ide.kotlin.syntax.psi.KtParameter))
        reportAll(illegalInlineParameterModifier(psi))
        report(underscoreIsReserved(psi))
        report(varOverriddenByValParameter(psi))
    },
    KotlinChecker(dev.ide.kotlin.syntax.psi.KtClassLiteralExpression::class) { psi ->
        report(emptyLhsClassLiteral(psi as dev.ide.kotlin.syntax.psi.KtClassLiteralExpression))
    },
    KotlinChecker(KtTypeAlias::class) { psi ->
        report(typeAliasExpandsToNoClass(psi as KtTypeAlias))
        reportAll(boundOnTypeAliasParameter(psi))
    },
    KotlinChecker(dev.ide.kotlin.syntax.psi.KtLabeledExpression::class) { psi ->
        report(underscoreIsReserved(psi))
    },
    KotlinChecker(KtUserType::class) { psi ->
        if (resolveReady) reportAll(conflictingProjectionInTypeAliasExpansion(psi as KtUserType, resolver))
        report(typeArgumentsOnTypeParameter(psi as KtUserType))
    },
    KotlinChecker(KtDeclaration::class) { psi ->
        reportAll(privateWithOpenOrAbstract(psi as KtDeclaration))
    },
    KotlinChecker(KtTypeProjection::class) { psi ->
        reportAll(inAndOutProjection(psi as KtTypeProjection))
    },
    KotlinChecker(KtEnumEntry::class) { psi ->
        reportAll(enumEntryNamedLikeEnumMember(psi as KtEnumEntry))
    },
    KotlinChecker(KtReturnExpression::class) { psi ->
        report(returnInExpressionBodyWithImplicitType(psi as KtReturnExpression, resolver.takeIf { resolveReady }))
    },
)

/** The K2 names each code of this file stands for, merged into [KotlinSuppression.K2_NAMES]. */
internal val ROUND6_K2_NAMES: Map<String, Set<String>> = mapOf(
    KotlinDiagnosticCodes.PROJECTION_ON_NON_CLASS_TYPE_ARGUMENT to setOf("PROJECTION_ON_NON_CLASS_TYPE_ARGUMENT"),
    KotlinDiagnosticCodes.SUPER_CALL_FROM_PUBLIC_INLINE to setOf("SUPER_CALL_FROM_PUBLIC_INLINE"),
    KotlinDiagnosticCodes.CONFLICTING_PROJECTION_IN_TYPEALIAS_EXPANSION to setOf("CONFLICTING_PROJECTION_IN_TYPEALIAS_EXPANSION"),
    KotlinDiagnosticCodes.RETURN_IN_FUNCTION_WITH_EXPRESSION_BODY_AND_IMPLICIT_TYPE to setOf("RETURN_IN_FUNCTION_WITH_EXPRESSION_BODY_AND_IMPLICIT_TYPE"),
    KotlinDiagnosticCodes.UNINITIALIZED_ENUM_ENTRY to setOf("UNINITIALIZED_ENUM_ENTRY"),
    KotlinDiagnosticCodes.FUN_INTERFACE_SHAPE to setOf(
        "FUN_INTERFACE_WRONG_COUNT_OF_ABSTRACT_MEMBERS", "FUN_INTERFACE_CANNOT_HAVE_ABSTRACT_PROPERTIES",
        "FUN_INTERFACE_ABSTRACT_METHOD_WITH_TYPE_PARAMETERS", "FUN_INTERFACE_ABSTRACT_METHOD_WITH_DEFAULT_VALUE",
    ),
    KotlinDiagnosticCodes.UPPER_BOUND_CANNOT_BE_ARRAY to setOf("UPPER_BOUND_CANNOT_BE_ARRAY"),
    KotlinDiagnosticCodes.DEFINITELY_NOT_NULL_COMPONENT to setOf("INCORRECT_LEFT_COMPONENT_OF_INTERSECTION", "INCORRECT_RIGHT_COMPONENT_OF_INTERSECTION"),
    KotlinDiagnosticCodes.FINITE_BOUNDS_VIOLATION to setOf("FINITE_BOUNDS_VIOLATION"),
    KotlinDiagnosticCodes.NOT_A_SUPERTYPE to setOf("NOT_A_SUPERTYPE"),
    KotlinDiagnosticCodes.TYPE_PARAMETER_IS_NOT_AN_EXPRESSION to setOf("TYPE_PARAMETER_IS_NOT_AN_EXPRESSION"),
    KotlinDiagnosticCodes.REIFIED_TYPE_PARAMETER_IN_OVERRIDE to setOf("REIFIED_TYPE_PARAMETER_IN_OVERRIDE"),
    KotlinDiagnosticCodes.ILLEGAL_JVM_NAME to setOf("ILLEGAL_JVM_NAME"),
    KotlinDiagnosticCodes.MISSING_CONSTRUCTOR_KEYWORD to setOf("MISSING_CONSTRUCTOR_KEYWORD"),
    KotlinDiagnosticCodes.INAPPLICABLE_FILE_TARGET to setOf("INAPPLICABLE_FILE_TARGET"),
    KotlinDiagnosticCodes.INC_DEC_SHOULD_NOT_RETURN_UNIT to setOf("INC_DEC_SHOULD_NOT_RETURN_UNIT"),
    KotlinDiagnosticCodes.EXTENSION_IN_CLASS_REFERENCE_NOT_ALLOWED to setOf("EXTENSION_IN_CLASS_REFERENCE_NOT_ALLOWED"),
    KotlinDiagnosticCodes.ACCESSOR_VISIBILITY to setOf("GETTER_VISIBILITY_DIFFERS_FROM_PROPERTY_VISIBILITY", "SETTER_VISIBILITY_INCONSISTENT_WITH_PROPERTY_VISIBILITY"),
    KotlinDiagnosticCodes.LOCAL_DECLARATION_SHAPE to setOf("LOCAL_VARIABLE_WITH_TYPE_PARAMETERS", "NOT_YET_SUPPORTED_LOCAL_INLINE_FUNCTION"),
    KotlinDiagnosticCodes.ILLEGAL_DECLARATION_IN_WHEN_SUBJECT to setOf("ILLEGAL_DECLARATION_IN_WHEN_SUBJECT"),
    KotlinDiagnosticCodes.ENUM_CLASS_CONSTRUCTOR_CALL to setOf("ENUM_CLASS_CONSTRUCTOR_CALL"),
    KotlinDiagnosticCodes.RECURSION_IN_INLINE to setOf("RECURSION_IN_INLINE"),
    KotlinDiagnosticCodes.VALUE_CLASS_CANNOT_BE_RECURSIVE to setOf("VALUE_CLASS_CANNOT_BE_RECURSIVE"),
    KotlinDiagnosticCodes.ANNOTATION_PARAMETER_DEFAULT_VALUE_MUST_BE_CONSTANT to setOf("ANNOTATION_PARAMETER_DEFAULT_VALUE_MUST_BE_CONSTANT"),
    KotlinDiagnosticCodes.ANONYMOUS_SUSPEND_FUNCTION to setOf("ANONYMOUS_SUSPEND_FUNCTION"),
    KotlinDiagnosticCodes.ILLEGAL_INLINE_PARAMETER_MODIFIER to setOf("ILLEGAL_INLINE_PARAMETER_MODIFIER"),
    KotlinDiagnosticCodes.PROPERTY_USE_SITE_TARGET to setOf(
        "INAPPLICABLE_TARGET_ON_PROPERTY", "INAPPLICABLE_TARGET_PROPERTY_IMMUTABLE", "INAPPLICABLE_TARGET_PROPERTY_HAS_NO_DELEGATE",
    ),
    KotlinDiagnosticCodes.ASSIGNMENT_OPERATOR_SHOULD_RETURN_UNIT to setOf("ASSIGNMENT_OPERATOR_SHOULD_RETURN_UNIT"),
    KotlinDiagnosticCodes.WRONG_SETTER_PARAMETER_TYPE to setOf("WRONG_SETTER_PARAMETER_TYPE"),
    KotlinDiagnosticCodes.ABSTRACT_MEMBER_NOT_IMPLEMENTED_BY_ENUM_ENTRY to setOf("ABSTRACT_MEMBER_NOT_IMPLEMENTED_BY_ENUM_ENTRY"),
    KotlinDiagnosticCodes.INCOMPATIBLE_MODIFIERS to setOf("INCOMPATIBLE_MODIFIERS"),
    KotlinDiagnosticCodes.UNSUPPORTED_CLASS_LITERALS_WITH_EMPTY_LHS to setOf("UNSUPPORTED_CLASS_LITERALS_WITH_EMPTY_LHS"),
    KotlinDiagnosticCodes.TYPEALIAS_SHOULD_EXPAND_TO_CLASS to setOf("TYPEALIAS_SHOULD_EXPAND_TO_CLASS"),
    KotlinDiagnosticCodes.BOUND_ON_TYPE_ALIAS_PARAMETER_NOT_ALLOWED to setOf("BOUND_ON_TYPE_ALIAS_PARAMETER_NOT_ALLOWED"),
    KotlinDiagnosticCodes.NON_MEMBER_FUNCTION_NO_BODY to setOf("NON_MEMBER_FUNCTION_NO_BODY"),
    KotlinDiagnosticCodes.ACCESSOR_FOR_DELEGATED_PROPERTY to setOf("ACCESSOR_FOR_DELEGATED_PROPERTY"),
    KotlinDiagnosticCodes.NULLABLE_INLINE_PARAMETER to setOf("NULLABLE_INLINE_PARAMETER"),
    KotlinDiagnosticCodes.TYPE_ARGUMENTS_NOT_ALLOWED to setOf("TYPE_ARGUMENTS_NOT_ALLOWED"),
    KotlinDiagnosticCodes.UNDERSCORE_IS_RESERVED to setOf("UNDERSCORE_IS_RESERVED"),
    KotlinDiagnosticCodes.WRONG_EXTENSION_FUNCTION_TYPE to setOf("WRONG_EXTENSION_FUNCTION_TYPE"),
    KotlinDiagnosticCodes.VAR_OVERRIDDEN_BY_VAL to setOf("VAR_OVERRIDDEN_BY_VAL"),
    KotlinDiagnosticCodes.ILLEGAL_KOTLIN_VERSION_STRING_VALUE to setOf("ILLEGAL_KOTLIN_VERSION_STRING_VALUE"),
    KotlinDiagnosticCodes.JVM_EXPOSE_BOXED_CANNOT_EXPOSE_PRIVATE to setOf("JVM_EXPOSE_BOXED_CANNOT_EXPOSE_PRIVATE"),
    KotlinDiagnosticCodes.NO_CONSTRUCTOR to setOf("NO_CONSTRUCTOR"),
    KotlinDiagnosticCodes.DELEGATE_SPECIAL_FUNCTION_MISSING to setOf("DELEGATE_SPECIAL_FUNCTION_MISSING"),
    KotlinDiagnosticCodes.DELEGATE_SPECIAL_FUNCTION_NONE_APPLICABLE to setOf("DELEGATE_SPECIAL_FUNCTION_NONE_APPLICABLE"),
    KotlinDiagnosticCodes.CAPTURED_VAL_INITIALIZATION to setOf("CAPTURED_VAL_INITIALIZATION"),
    KotlinDiagnosticCodes.ASSIGN_OPERATOR_AMBIGUITY to setOf("ASSIGN_OPERATOR_AMBIGUITY"),
    KotlinDiagnosticCodes.PROTECTED_CONSTRUCTOR_NOT_IN_SUPER_CALL to setOf("PROTECTED_CONSTRUCTOR_NOT_IN_SUPER_CALL"),
)
