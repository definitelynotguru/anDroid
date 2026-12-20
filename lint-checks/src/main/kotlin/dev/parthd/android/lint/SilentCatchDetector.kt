package dev.parthd.android.lint

import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiType
import com.intellij.psi.PsiWildcardType
import java.util.EnumSet
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.uast.UBinaryExpression
import org.jetbrains.uast.UBinaryExpressionWithType
import org.jetbrains.uast.UBlockExpression
import org.jetbrains.uast.UBreakExpression
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UContinueExpression
import org.jetbrains.uast.UDeclarationsExpression
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UExpression
import org.jetbrains.uast.UExpressionList
import org.jetbrains.uast.UIfExpression
import org.jetbrains.uast.ULambdaExpression
import org.jetbrains.uast.ULiteralExpression
import org.jetbrains.uast.ULocalVariable
import org.jetbrains.uast.ULoopExpression
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.UNamedExpression
import org.jetbrains.uast.UParameter
import org.jetbrains.uast.UParenthesizedExpression
import org.jetbrains.uast.UPrefixExpression
import org.jetbrains.uast.UQualifiedReferenceExpression
import org.jetbrains.uast.UReturnExpression
import org.jetbrains.uast.USimpleNameReferenceExpression
import org.jetbrains.uast.USwitchClauseExpressionWithBody
import org.jetbrains.uast.USwitchExpression
import org.jetbrains.uast.UThrowExpression
import org.jetbrains.uast.UTryExpression
import org.jetbrains.uast.UTypeReferenceExpression
import org.jetbrains.uast.UYieldExpression
import org.jetbrains.uast.UastBinaryExpressionWithTypeKind
import org.jetbrains.uast.UastBinaryOperator
import org.jetbrains.uast.UastPrefixOperator
import org.jetbrains.uast.getParameterForArgument
import org.jetbrains.uast.skipParenthesizedExprDown
import org.jetbrains.uast.toUElement
import org.jetbrains.uast.visitor.AbstractUastVisitor

class SilentCatchDetector : Detector(), SourceCodeScanner {

    private enum class PathOutcome {
        ALWAYS_THROWS,
        FALLS_THROUGH,
        MAY_EXIT,
    }

    override fun getApplicableUastTypes(): List<Class<out UElement>> = listOf(
        UTryExpression::class.java,
    )

    override fun createUastHandler(context: JavaContext): UElementHandler = object : UElementHandler() {
        override fun visitTryExpression(node: UTryExpression) {
            val inSuspend = isInSuspendContext(node)
            val pkg = context.uastFile?.packageName.orEmpty()
            val inAppPackage = pkg == APP_PKG || pkg.startsWith("$APP_PKG.")

            var cancellationRethrownEarlier = false
            for (clause in node.catchClauses) {
                val caughtTypes = clause.typeReferences
                val catchParam = clause.parameters.firstOrNull()
                if (caughtTypes.any(::isCancellationType) && alwaysThrows(clause.body, catchParam)) {
                    cancellationRethrownEarlier = true
                }
                val broadType = caughtTypes.firstOrNull(::isBroadExceptionType) ?: continue
                val typeName = simpleNameOf(broadType)

                if (inSuspend && !cancellationRethrownEarlier && !handlesCancellation(clause.body, catchParam)) {
                    context.report(
                        SWALLOWED_CANCELLATION_ISSUE,
                        clause,
                        context.getLocation(clause),
                        "Catching $typeName in a suspend context swallows CancellationException and breaks structured concurrency. " +
                            "Rethrow CancellationException before catching $typeName, or use callOutcome / runRpcOutcome.",
                    )
                }

                if (inAppPackage && isSilentBroadCatch(clause.body, inSuspend, catchParam)) {
                    context.report(
                        SILENT_BROAD_CATCH_ISSUE,
                        clause,
                        context.getLocation(clause),
                        "Silent broad catch of $typeName collapses failures into a sentinel value and hides transient vs permanent errors. " +
                            "Use callOutcome / runRpcOutcome with an exhaustive when on RpcOutcome, catch a specific exception type, or propagate a typed failure state.",
                    )
                }
            }
        }
    }

    private fun isBroadExceptionType(ref: UTypeReferenceExpression): Boolean {
        val fqn = resolveTypeFqn(ref) ?: return ref.sourcePsi?.text?.trim() in BROAD_SIMPLE_NAMES
        return fqn in BROAD_FQNS
    }

    private fun isCancellationType(ref: UTypeReferenceExpression): Boolean {
        val fqn = resolveTypeFqn(ref) ?: return ref.sourcePsi?.text?.trim() in CANCELLATION_SIMPLE_NAMES
        return fqn in CANCELLATION_FQNS
    }

    private fun resolveTypeFqn(ref: UTypeReferenceExpression): String? {
        val resolved = (ref.type as? PsiClassType)?.resolve()?.qualifiedName
        if (resolved != null) return resolved
        val canonical = ref.type.canonicalText
        if (canonical.isNotBlank() && canonical != "<ErrorType>") return canonical
        return null
    }

    private fun simpleNameOf(ref: UTypeReferenceExpression): String {
        val fqn = resolveTypeFqn(ref) ?: return ref.sourcePsi?.text?.trim().orEmpty().ifEmpty { "Exception" }
        return fqn.substringAfterLast('.')
    }

    private fun isInSuspendContext(node: UElement): Boolean {
        var current: UElement? = node.uastParent
        while (current != null) {
            when (current) {
                is UMethod -> return isSuspendMethod(current)
                is ULambdaExpression -> {
                    if (isSuspendLambdaType(current)) return true
                    val call = enclosingCall(current)
                    val resolved = call?.resolve()
                    if (resolved != null && isSuspendPsiMethod(resolved)) return true
                    val name = resolved?.name ?: call?.methodName
                    if ((resolved != null && isInlinePsiMethod(resolved)) || (name != null && name in INLINE_PASSTHROUGH_FUNCTIONS)) {
                        current = call?.uastParent
                        continue
                    }
                    return false
                }
            }
            current = current.uastParent
        }
        return false
    }

    private fun isSuspendMethod(method: UMethod): Boolean {
        val ktFn = method.sourcePsi as? KtNamedFunction
        if (ktFn != null && ktFn.hasModifier(KtTokens.SUSPEND_KEYWORD)) return true
        return isSuspendPsiMethod(method.javaPsi)
    }

    private fun isSuspendPsiMethod(method: PsiMethod): Boolean {
        val ktFn = method.navigationElement as? KtNamedFunction
        if (ktFn != null && ktFn.hasModifier(KtTokens.SUSPEND_KEYWORD)) return true
        val lastParam = method.parameterList.parameters.lastOrNull()?.type ?: return false
        return isContinuationType(lastParam)
    }

    private fun isInlinePsiMethod(method: PsiMethod): Boolean {
        val ktFn = method.navigationElement as? KtNamedFunction ?: return false
        return ktFn.hasModifier(KtTokens.INLINE_KEYWORD)
    }

    private fun isSuspendLambdaType(lambda: ULambdaExpression): Boolean {
        val call = enclosingCall(lambda)
        val candidateTypes = buildList {
            lambda.functionalInterfaceType?.let(::add)
            lambda.getExpressionType()?.let(::add)
            call?.getParameterForArgument(lambda)?.type?.let(::add)
            call?.resolve()?.parameterList?.parameters?.forEach { add(it.type) }
        }
        return candidateTypes.any(::isSuspendFunctionPsiType)
    }

    private fun isSuspendFunctionPsiType(raw: PsiType): Boolean {
        val canonical = raw.canonicalText
        if (canonical.contains("SuspendFunction") || canonical.contains(CONTINUATION_FQN)) return true
        val type = ((raw as? PsiWildcardType)?.bound ?: raw) as? PsiClassType ?: return false
        val fqn = type.resolve()?.qualifiedName ?: type.canonicalText.substringBefore('<')
        if (fqn.startsWith("kotlin.coroutines.SuspendFunction")) return true
        val params = type.parameters
        if (fqn.startsWith("kotlin.jvm.functions.Function") && params.size >= 2) {
            return isContinuationType(params[params.size - 2])
        }
        return false
    }

    private fun isContinuationType(type: PsiType): Boolean {
        val unwrapped = (type as? PsiWildcardType)?.bound ?: type
        val classType = unwrapped as? PsiClassType ?: return false
        val fqn = classType.resolve()?.qualifiedName ?: classType.canonicalText.substringBefore('<')
        return fqn == CONTINUATION_FQN
    }

    private fun enclosingCall(lambda: ULambdaExpression): UCallExpression? {
        var parent: UElement? = lambda.uastParent
        while (parent is UParenthesizedExpression || parent is UNamedExpression) {
            parent = parent.uastParent
        }
        return parent as? UCallExpression
    }

    private fun unwrapArg(expr: UExpression): UExpression {
        val unwrapped = expr.skipParenthesizedExprDown()
        return if (unwrapped is UNamedExpression) unwrapped.expression.skipParenthesizedExprDown() else unwrapped
    }

    private fun isSafeQualifiedCall(call: UCallExpression): Boolean {
        val psi = call.sourcePsi ?: return false
        return psi is KtSafeQualifiedExpression || psi.parent is KtSafeQualifiedExpression
    }

    private fun handlesCancellation(body: UExpression, catchParam: UParameter?): Boolean =
        evalOutcome(body, assumeCancellation = true, catchParam = catchParam) == PathOutcome.ALWAYS_THROWS

    private fun alwaysThrows(expr: UExpression, catchParam: UParameter?): Boolean =
        evalOutcome(expr, assumeCancellation = false, catchParam = catchParam) == PathOutcome.ALWAYS_THROWS

    private fun evalOutcome(expr: UExpression, assumeCancellation: Boolean, catchParam: UParameter?): PathOutcome =
        when (val unwrapped = expr.skipParenthesizedExprDown()) {
            is UThrowExpression -> PathOutcome.ALWAYS_THROWS
            is UYieldExpression -> unwrapped.expression?.let { evalOutcome(it, assumeCancellation, catchParam) } ?: PathOutcome.FALLS_THROUGH
            is UReturnExpression -> {
                val ret = unwrapped.returnExpression?.let { evalOutcome(it, assumeCancellation, catchParam) }
                if (ret == PathOutcome.ALWAYS_THROWS) PathOutcome.ALWAYS_THROWS else PathOutcome.MAY_EXIT
            }
            is UBreakExpression, is UContinueExpression -> PathOutcome.MAY_EXIT
            is UBlockExpression -> sequenceOutcome(unwrapped.expressions, assumeCancellation, catchParam)
            is UExpressionList -> sequenceOutcome(unwrapped.expressions, assumeCancellation, catchParam)
            is UIfExpression -> {
                val cond = if (assumeCancellation) evalPredicate(unwrapped.condition, assumeCancellation = true, catchParam = catchParam) else null
                when (cond) {
                    true -> unwrapped.thenExpression?.let { evalOutcome(it, assumeCancellation, catchParam) } ?: PathOutcome.FALLS_THROUGH
                    false -> unwrapped.elseExpression?.let { evalOutcome(it, assumeCancellation, catchParam) } ?: PathOutcome.FALLS_THROUGH
                    null -> joinOutcome(
                        listOf(
                            unwrapped.thenExpression?.let { evalOutcome(it, assumeCancellation, catchParam) } ?: PathOutcome.FALLS_THROUGH,
                            unwrapped.elseExpression?.let { evalOutcome(it, assumeCancellation, catchParam) } ?: PathOutcome.FALLS_THROUGH,
                        ),
                    )
                }
            }
            is USwitchExpression -> {
                val clauses = unwrapped.body.expressions.filterIsInstance<USwitchClauseExpressionWithBody>()
                val subjectMatchesCatch = unwrapped.expression?.let { matchesCatchParam(it, catchParam) } == true
                val outcomes = mutableListOf<PathOutcome>()
                var definitelyMatched = false
                for (clause in clauses) {
                    if (clause.caseValues.isEmpty()) {
                        outcomes += evalOutcome(clause.body, assumeCancellation, catchParam)
                        definitelyMatched = true
                        break
                    }
                    if (!assumeCancellation) {
                        outcomes += evalOutcome(clause.body, assumeCancellation = false, catchParam = catchParam)
                        continue
                    }
                    val caseVals = clause.caseValues.map {
                        evalCaseValue(it, assumeCancellation = true, catchParam = catchParam, subjectMatchesCatch = subjectMatchesCatch)
                    }
                    if (caseVals.any { it == true }) {
                        outcomes += evalOutcome(clause.body, assumeCancellation = true, catchParam = catchParam)
                        definitelyMatched = true
                        break
                    }
                    if (caseVals.all { it == false }) continue
                    outcomes += evalOutcome(clause.body, assumeCancellation = true, catchParam = catchParam)
                }
                if (!definitelyMatched) outcomes += PathOutcome.FALLS_THROUGH
                joinOutcome(outcomes)
            }
            is UCallExpression -> {
                if (assumeCancellation && unwrapped.methodName in CANCELLATION_SAFE_HELPERS) {
                    PathOutcome.ALWAYS_THROWS
                } else {
                    val unwrappedArgs = unwrapped.valueArguments.map(::unwrapArg)
                    val lambdas = unwrappedArgs.filterIsInstance<ULambdaExpression>()
                    val evalParts = buildList {
                        unwrapped.receiver?.let(::add)
                        unwrappedArgs.filterNot { it is ULambdaExpression }.forEach(::add)
                    }
                    val partOutcome = sequenceOutcome(evalParts, assumeCancellation, catchParam)
                    when {
                        partOutcome != PathOutcome.FALLS_THROUGH -> partOutcome
                        lambdas.size == 1 &&
                            unwrapped.methodName in ONCE_INLINE_FUNCTIONS &&
                            !isSafeQualifiedCall(unwrapped) &&
                            evalOutcome(lambdas.first().body, assumeCancellation, catchParam) == PathOutcome.ALWAYS_THROWS ->
                            PathOutcome.ALWAYS_THROWS
                        lambdas.any(::hasNonLocalReturn) -> PathOutcome.MAY_EXIT
                        else -> PathOutcome.FALLS_THROUGH
                    }
                }
            }
            is UDeclarationsExpression -> {
                val initializers = unwrapped.declarations.mapNotNull { (it as? ULocalVariable)?.uastInitializer }
                sequenceOutcome(initializers, assumeCancellation, catchParam)
            }
            is UBinaryExpression -> when {
                unwrapped.operator is UastBinaryOperator.AssignOperator -> evalOutcome(unwrapped.rightOperand, assumeCancellation, catchParam)
                unwrapped.operator.text == "?:" ||
                    unwrapped.operator == UastBinaryOperator.LOGICAL_AND ||
                    unwrapped.operator == UastBinaryOperator.LOGICAL_OR -> {
                    val left = evalOutcome(unwrapped.leftOperand, assumeCancellation, catchParam)
                    if (left == PathOutcome.ALWAYS_THROWS) {
                        PathOutcome.ALWAYS_THROWS
                    } else {
                        val right = evalOutcome(unwrapped.rightOperand, assumeCancellation, catchParam)
                        if (left == PathOutcome.MAY_EXIT || right == PathOutcome.MAY_EXIT) PathOutcome.MAY_EXIT else PathOutcome.FALLS_THROUGH
                    }
                }
                else -> sequenceOutcome(listOf(unwrapped.leftOperand, unwrapped.rightOperand), assumeCancellation, catchParam)
            }
            is UQualifiedReferenceExpression -> sequenceOutcome(listOf(unwrapped.receiver, unwrapped.selector), assumeCancellation, catchParam)
            is UTryExpression -> {
                val fin = unwrapped.finallyClause?.let { evalOutcome(it, assumeCancellation, catchParam) }
                if (fin == PathOutcome.ALWAYS_THROWS) {
                    PathOutcome.ALWAYS_THROWS
                } else {
                    val tryOut = evalOutcome(unwrapped.tryClause, assumeCancellation, catchParam)
                    val catchOuts = unwrapped.catchClauses.map { evalOutcome(it.body, assumeCancellation, catchParam) }
                    val bodyOut = if (catchOuts.isEmpty()) tryOut else joinOutcome(listOf(tryOut) + catchOuts)
                    if (fin == PathOutcome.MAY_EXIT) PathOutcome.MAY_EXIT else bodyOut
                }
            }
            is ULoopExpression -> if (hasNonLocalReturn(unwrapped)) PathOutcome.MAY_EXIT else PathOutcome.FALLS_THROUGH
            else -> PathOutcome.FALLS_THROUGH
        }

    private fun sequenceOutcome(expressions: List<UExpression>, assumeCancellation: Boolean, catchParam: UParameter?): PathOutcome {
        for (expr in expressions) {
            when (evalOutcome(expr, assumeCancellation, catchParam)) {
                PathOutcome.ALWAYS_THROWS -> return PathOutcome.ALWAYS_THROWS
                PathOutcome.MAY_EXIT -> return PathOutcome.MAY_EXIT
                PathOutcome.FALLS_THROUGH -> continue
            }
        }
        return PathOutcome.FALLS_THROUGH
    }

    private fun joinOutcome(outcomes: List<PathOutcome>): PathOutcome = when {
        outcomes.isEmpty() -> PathOutcome.FALLS_THROUGH
        outcomes.all { it == PathOutcome.ALWAYS_THROWS } -> PathOutcome.ALWAYS_THROWS
        outcomes.any { it == PathOutcome.MAY_EXIT } -> PathOutcome.MAY_EXIT
        else -> PathOutcome.FALLS_THROUGH
    }

    private fun hasNonLocalReturn(scope: UElement): Boolean {
        var found = false
        scope.accept(object : AbstractUastVisitor() {
            override fun visitReturnExpression(node: UReturnExpression): Boolean {
                val target = node.jumpTarget
                if (target == null || !isInsideElement(target, scope)) {
                    found = true
                    return true
                }
                return false
            }
        })
        return found
    }

    private fun isInsideElement(element: UElement, container: UElement): Boolean {
        var cur: UElement? = element
        while (cur != null) {
            if (cur === container || (cur.sourcePsi != null && cur.sourcePsi == container.sourcePsi)) return true
            cur = cur.uastParent
        }
        return false
    }

    private fun evalCaseValue(
        expr: UExpression,
        assumeCancellation: Boolean,
        catchParam: UParameter?,
        subjectMatchesCatch: Boolean,
    ): Boolean? {
        val unwrapped = expr.skipParenthesizedExprDown()
        if (unwrapped is UTypeReferenceExpression) {
            if (!subjectMatchesCatch) return null
            return evalTypeCheck(unwrapped, negated = false, assumeCancellation = assumeCancellation)
        }
        if (unwrapped is UBinaryExpressionWithType && subjectMatchesCatch) {
            val typeRef = unwrapped.typeReference ?: return null
            val negated = instanceCheckNegated(unwrapped) ?: return null
            return evalTypeCheck(typeRef, negated = negated, assumeCancellation = assumeCancellation)
        }
        return evalPredicate(unwrapped, assumeCancellation = assumeCancellation, catchParam = catchParam)
    }

    private fun instanceCheckNegated(expr: UBinaryExpressionWithType): Boolean? = when {
        expr.operationKind == UastBinaryExpressionWithTypeKind.InstanceCheck.INSTANCE -> false
        expr.operationKind is UastBinaryExpressionWithTypeKind.InstanceCheck && expr.operationKind.name == "!is" -> true
        else -> null
    }

    private fun evalPredicate(expr: UExpression, assumeCancellation: Boolean, catchParam: UParameter?): Boolean? =
        when (val unwrapped = expr.skipParenthesizedExprDown()) {
            is UBinaryExpressionWithType -> {
                val typeRef = unwrapped.typeReference
                if (typeRef == null || !matchesCatchParam(unwrapped.operand, catchParam)) {
                    null
                } else {
                    instanceCheckNegated(unwrapped)?.let {
                        evalTypeCheck(typeRef, negated = it, assumeCancellation = assumeCancellation)
                    }
                }
            }
            is UPrefixExpression -> {
                if (unwrapped.operator == UastPrefixOperator.LOGICAL_NOT) {
                    evalPredicate(unwrapped.operand, assumeCancellation, catchParam)?.let { !it }
                } else {
                    null
                }
            }
            is UBinaryExpression -> when (unwrapped.operator) {
                UastBinaryOperator.LOGICAL_AND -> {
                    val left = evalPredicate(unwrapped.leftOperand, assumeCancellation, catchParam)
                    val right = evalPredicate(unwrapped.rightOperand, assumeCancellation, catchParam)
                    when {
                        left == false || right == false -> false
                        left == true && right == true -> true
                        else -> null
                    }
                }
                UastBinaryOperator.LOGICAL_OR -> {
                    val left = evalPredicate(unwrapped.leftOperand, assumeCancellation, catchParam)
                    val right = evalPredicate(unwrapped.rightOperand, assumeCancellation, catchParam)
                    when {
                        left == true || right == true -> true
                        left == false && right == false -> false
                        else -> null
                    }
                }
                else -> null
            }
            else -> null
        }

    private fun evalTypeCheck(ref: UTypeReferenceExpression, negated: Boolean, assumeCancellation: Boolean): Boolean? {
        val base = when {
            isCancellationType(ref) -> assumeCancellation
            isTimeoutCancellationType(ref) -> false
            assumeCancellation && !negated && isDisjointFromCancellation(ref) -> false
            else -> return null
        }
        return if (negated) !base else base
    }

    private fun isTimeoutCancellationType(ref: UTypeReferenceExpression): Boolean {
        val fqn = resolveTypeFqn(ref) ?: return ref.sourcePsi?.text?.trim() == TIMEOUT_CANCELLATION_SIMPLE_NAME
        return fqn == TIMEOUT_CANCELLATION_FQN
    }

    private fun isDisjointFromCancellation(ref: UTypeReferenceExpression): Boolean {
        val psiClass = (ref.type as? PsiClassType)?.resolve() ?: return false
        if (psiClass.isInterface) return false
        val fqn = psiClass.qualifiedName ?: return false
        if (fqn in CANCELLATION_SUPER_FQNS || fqn in CANCELLATION_FQNS) return false
        var cur: PsiClass? = psiClass
        while (cur != null) {
            if (cur.qualifiedName in CANCELLATION_FQNS) return false
            cur = cur.superClass
        }
        return true
    }

    private fun matchesCatchParam(
        expr: UExpression,
        catchParam: UParameter?,
        visited: MutableSet<PsiElement> = HashSet(),
    ): Boolean {
        if (catchParam == null) return false
        val ref = expr.skipParenthesizedExprDown() as? USimpleNameReferenceExpression ?: return false
        val resolved = ref.resolve() ?: return ref.identifier == catchParam.name
        val targetPsi = resolved.toUElement()?.sourcePsi ?: resolved.navigationElement
        val paramPsi = catchParam.sourcePsi
        if (resolved == catchParam.javaPsi || (paramPsi != null && (targetPsi == paramPsi || resolved == paramPsi))) {
            return true
        }
        val local = resolved.toUElement() as? ULocalVariable
        if (local != null) {
            val ktProp = local.sourcePsi as? KtProperty
            val immutable = if (ktProp != null) !ktProp.isVar else local.isFinal
            val init = local.uastInitializer
            val key = local.sourcePsi ?: resolved
            if (immutable && init != null && visited.add(key)) {
                return try {
                    matchesCatchParam(init, catchParam, visited)
                } finally {
                    visited.remove(key)
                }
            }
        }
        return ref.identifier == catchParam.name && (resolved is PsiParameter || resolved is PsiLocalVariable)
    }

    private fun isCancellationOnlyGuard(stmt: UExpression, catchParam: UParameter?): Boolean {
        val unwrapped = stmt.skipParenthesizedExprDown()
        if (unwrapped is UIfExpression) {
            return unwrapped.elseExpression == null &&
                evalPredicate(unwrapped.condition, assumeCancellation = false, catchParam = catchParam) == false
        }
        if (unwrapped is USwitchExpression) {
            val subjectMatchesCatch = unwrapped.expression?.let { matchesCatchParam(it, catchParam) } == true
            val clauses = unwrapped.body.expressions.filterIsInstance<USwitchClauseExpressionWithBody>()
            return clauses.isNotEmpty() && clauses.all { clause ->
                clause.caseValues.isNotEmpty() &&
                    clause.caseValues.all {
                        evalCaseValue(it, assumeCancellation = false, catchParam = catchParam, subjectMatchesCatch = subjectMatchesCatch) == false
                    }
            }
        }
        return false
    }

    private fun nonCancellationStatements(body: UExpression, catchParam: UParameter?): List<UExpression> {
        val statements = blockStatements(body).filterNot { isCancellationOnlyGuard(it, catchParam) }
        if (statements.isEmpty()) return emptyList()
        val last = statements.last().skipParenthesizedExprDown()
        val prefix = statements.dropLast(1)
        val target = (last as? UReturnExpression)?.returnExpression?.skipParenthesizedExprDown() ?: last
        val branch = when (target) {
            is UIfExpression -> when (evalPredicate(target.condition, assumeCancellation = false, catchParam = catchParam)) {
                false -> target.elseExpression
                true -> target.thenExpression
                null -> null
            }
            is USwitchExpression -> {
                val subjectMatchesCatch = target.expression?.let { matchesCatchParam(it, catchParam) } == true
                val clauses = target.body.expressions.filterIsInstance<USwitchClauseExpressionWithBody>()
                val hasCancellationClause = clauses.any { clause ->
                    clause.caseValues.isNotEmpty() && clause.caseValues.any {
                        evalCaseValue(it, assumeCancellation = false, catchParam = catchParam, subjectMatchesCatch = subjectMatchesCatch) != null
                    }
                }
                if (!hasCancellationClause) {
                    null
                } else {
                    val broadClause = clauses.firstOrNull { clause ->
                        clause.caseValues.isEmpty() ||
                            clause.caseValues.any {
                                evalCaseValue(it, assumeCancellation = false, catchParam = catchParam, subjectMatchesCatch = subjectMatchesCatch) == true
                            }
                    }
                    broadClause?.body
                }
            }
            else -> null
        }
        return if (branch != null) {
            prefix + nonCancellationStatements(branch, catchParam)
        } else {
            statements
        }
    }

    private fun containsThrow(expr: UExpression): Boolean {
        var found = false
        expr.accept(object : AbstractUastVisitor() {
            override fun visitThrowExpression(node: UThrowExpression): Boolean {
                found = true
                return true
            }
        })
        return found
    }

    private fun isSilentBroadCatch(body: UExpression, inSuspend: Boolean, catchParam: UParameter?): Boolean {
        val statements = nonCancellationStatements(body, catchParam)
        if (statements.any(::containsThrow)) return false
        if (statements.isEmpty()) return true

        val last = statements.last().skipParenthesizedExprDown()
        val prefix = statements.dropLast(1)

        // Bare sentinel catch (in any function): only sentinel expression(s), no logging or failure handling.
        if (prefix.isEmpty() && isSentinelStatement(last)) return true

        // In suspend functions/lambdas, logging and then collapsing to a sentinel (or Unit) still hides
        // transient vs permanent RPC failure from callers.
        if (inSuspend && prefix.all(::isLogOrPureLocal) && (isSentinelStatement(last) || isLogCall(last))) {
            return true
        }
        return false
    }

    private fun blockStatements(expr: UExpression): List<UExpression> = when (val unwrapped = expr.skipParenthesizedExprDown()) {
        is UBlockExpression -> unwrapped.expressions.flatMap(::flattenYield)
        is UExpressionList -> unwrapped.expressions.flatMap(::flattenYield)
        is UYieldExpression -> unwrapped.expression?.let(::blockStatements).orEmpty()
        else -> listOf(unwrapped)
    }

    private fun flattenYield(expr: UExpression): List<UExpression> {
        val unwrapped = expr.skipParenthesizedExprDown()
        return if (unwrapped is UYieldExpression) {
            unwrapped.expression?.let(::blockStatements).orEmpty()
        } else {
            listOf(unwrapped)
        }
    }

    private fun isSentinelStatement(expr: UExpression): Boolean {
        val unwrapped = expr.skipParenthesizedExprDown()
        return when (unwrapped) {
            is UReturnExpression -> unwrapped.returnExpression?.let(::isSentinelValue) ?: true
            is UBreakExpression, is UContinueExpression -> true
            else -> isSentinelValue(unwrapped)
        }
    }

    private fun isSentinelValue(expr: UExpression): Boolean {
        val unwrapped = expr.skipParenthesizedExprDown()
        return when (unwrapped) {
            is ULiteralExpression -> unwrapped.isNull || unwrapped.value is Boolean || unwrapped.value == "" || unwrapped.value == 0 || unwrapped.value == 0L
            is USimpleNameReferenceExpression -> unwrapped.identifier == "Unit"
            is UCallExpression -> unwrapped.methodName in EMPTY_COLLECTION_FACTORIES && unwrapped.valueArguments.isEmpty()
            is UQualifiedReferenceExpression -> {
                val sel = unwrapped.selector.skipParenthesizedExprDown()
                sel is UCallExpression && sel.methodName in EMPTY_COLLECTION_FACTORIES && sel.valueArguments.isEmpty()
            }
            else -> false
        }
    }

    private fun isLogOrPureLocal(expr: UExpression): Boolean {
        val unwrapped = expr.skipParenthesizedExprDown()
        if (isLogCall(unwrapped)) return true
        if (unwrapped is UDeclarationsExpression) {
            return unwrapped.declarations.all { decl ->
                decl is ULocalVariable && decl.uastInitializer?.let(::hasNoStateSideEffect) != false
            }
        }
        return false
    }

    private fun hasNoStateSideEffect(expr: UExpression): Boolean {
        var mutates = false
        expr.accept(object : AbstractUastVisitor() {
            override fun visitBinaryExpression(node: UBinaryExpression): Boolean {
                if (node.operator is UastBinaryOperator.AssignOperator) {
                    mutates = true
                    return true
                }
                return false
            }

            override fun visitCallExpression(node: UCallExpression): Boolean {
                val name = node.methodName.orEmpty()
                if (name !in PURE_FORMAT_HELPERS) {
                    mutates = true
                    return true
                }
                return false
            }
        })
        return !mutates
    }

    private fun isLogCall(expr: UExpression): Boolean {
        val unwrapped = expr.skipParenthesizedExprDown()
        val call = when (unwrapped) {
            is UCallExpression -> unwrapped
            is UQualifiedReferenceExpression -> unwrapped.selector.skipParenthesizedExprDown() as? UCallExpression
            else -> null
        } ?: return false
        return call.methodName in LOG_METHODS
    }

    companion object {
        private const val APP_PKG = "dev.parthd.android"
        private const val CONTINUATION_FQN = "kotlin.coroutines.Continuation"
        private val BROAD_FQNS = setOf(
            "java.lang.Exception",
            "kotlin.Exception",
            "java.lang.Throwable",
            "kotlin.Throwable",
        )
        private val BROAD_SIMPLE_NAMES = setOf("Exception", "Throwable")
        private val CANCELLATION_FQNS = setOf(
            "kotlinx.coroutines.CancellationException",
            "java.util.concurrent.CancellationException",
            "kotlin.coroutines.cancellation.CancellationException",
        )
        private val CANCELLATION_SIMPLE_NAMES = setOf("CancellationException")
        private const val TIMEOUT_CANCELLATION_FQN = "kotlinx.coroutines.TimeoutCancellationException"
        private const val TIMEOUT_CANCELLATION_SIMPLE_NAME = "TimeoutCancellationException"
        private val CANCELLATION_SUPER_FQNS = setOf(
            "java.lang.IllegalStateException",
            "kotlin.IllegalStateException",
            "java.lang.RuntimeException",
            "kotlin.RuntimeException",
            "java.lang.Exception",
            "kotlin.Exception",
            "java.lang.Throwable",
            "kotlin.Throwable",
            "java.lang.Object",
            "kotlin.Any",
        )
        private val CANCELLATION_SAFE_HELPERS = setOf("classifyDaemonFailure")
        private val EMPTY_COLLECTION_FACTORIES = setOf(
            "emptyList",
            "emptyMap",
            "emptySet",
            "listOf",
            "mapOf",
            "setOf",
        )
        private val LOG_METHODS = setOf("record", "d", "e", "i", "v", "w", "wtf", "println")
        private val PURE_FORMAT_HELPERS = setOf("describe", "toString", "orEmpty", "take", "trim")
        private val ONCE_INLINE_FUNCTIONS = setOf(
            "let",
            "run",
            "apply",
            "also",
            "with",
            "use",
            "synchronized",
        )
        private val INLINE_PASSTHROUGH_FUNCTIONS = setOf(
            "let",
            "run",
            "apply",
            "also",
            "with",
            "use",
            "forEach",
            "map",
            "filter",
            "flatMap",
        )

        val SWALLOWED_CANCELLATION_ISSUE: Issue = Issue.create(
            id = "SwallowedCancellation",
            briefDescription = "Broad catch in suspend context swallows CancellationException",
            explanation = "Catching Exception or Throwable inside a suspend function or coroutine lambda without rethrowing CancellationException " +
                "silently cancels cooperative cancellation and lets stopped work leak across screen/account boundaries. " +
                "Add `catch (e: CancellationException) { throw e }` before catching Exception, or use callOutcome / runRpcOutcome.",
            category = Category.CORRECTNESS,
            priority = 8,
            severity = Severity.ERROR,
            implementation = Implementation(SilentCatchDetector::class.java, EnumSet.of(Scope.JAVA_FILE)),
        )

        val SILENT_BROAD_CATCH_ISSUE: Issue = Issue.create(
            id = "SilentBroadCatch",
            briefDescription = "Broad catch silently collapses failure to a sentinel",
            explanation = "Catching Exception or Throwable and collapsing to null, false, emptyList(), or Unit hides whether the failure was " +
                "permanent absence, auth rejection, refusal, or a transient transport drop. " +
                "Use callOutcome / runRpcOutcome with an exhaustive when on RpcOutcome, catch a specific exception type, or propagate a typed failure state.",
            category = Category.CORRECTNESS,
            priority = 8,
            severity = Severity.ERROR,
            implementation = Implementation(SilentCatchDetector::class.java, EnumSet.of(Scope.JAVA_FILE)),
        )
    }
}
