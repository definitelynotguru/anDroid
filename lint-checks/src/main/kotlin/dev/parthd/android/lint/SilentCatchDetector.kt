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
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiType
import com.intellij.psi.PsiWildcardType
import java.util.EnumSet
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtWhenCondition
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.uast.UArrayAccessExpression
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
import org.jetbrains.uast.ULabeledExpression
import org.jetbrains.uast.ULambdaExpression
import org.jetbrains.uast.ULiteralExpression
import org.jetbrains.uast.ULocalVariable
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.UNamedExpression
import org.jetbrains.uast.UParameter
import org.jetbrains.uast.UParenthesizedExpression
import org.jetbrains.uast.UPolyadicExpression
import org.jetbrains.uast.UPostfixExpression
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

    private sealed interface PathOutcome {
        data object AlwaysThrows : PathOutcome
        data object FallsThrough : PathOutcome
        data class MayLocalReturn(val targets: Set<UElement>) : PathOutcome
        data object MayExit : PathOutcome
    }

    private sealed interface ConditionResult {
        data class Terminates(val outcome: PathOutcome) : ConditionResult
        data class Value(val truth: Boolean?) : ConditionResult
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
                if (caughtTypes.any(::isCancellationType) && handlesCancellation(clause.body, catchParam)) {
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
        while (parent is UParenthesizedExpression || parent is UNamedExpression || parent is ULabeledExpression) {
            parent = parent.uastParent
        }
        return parent as? UCallExpression
    }

    private fun unwrapArg(expr: UExpression): UExpression {
        var cur = expr.skipParenthesizedExprDown()
        while (cur is UNamedExpression) {
            cur = cur.expression.skipParenthesizedExprDown()
        }
        return cur
    }

    private fun lambdaScopeOf(arg: UExpression): Pair<UElement, ULambdaExpression>? {
        var cur = arg.skipParenthesizedExprDown()
        val scope: UElement = cur
        while (cur is ULabeledExpression) {
            cur = cur.expression.skipParenthesizedExprDown()
        }
        return (cur as? ULambdaExpression)?.let { scope to it }
    }

    private fun isSafeQualified(expr: UQualifiedReferenceExpression): Boolean =
        expr.sourcePsi is KtSafeQualifiedExpression || expr.accessType.name == "?."

    private fun isStdlibScopeCall(call: UCallExpression): Boolean {
        val resolved = call.resolve() ?: return false
        if (resolved.name !in STDLIB_SCOPE_FUNCTIONS) return false
        val owner = resolved.containingClass?.qualifiedName ?: return false
        return owner in STDLIB_SCOPE_OWNERS
    }

    private fun handlesCancellation(body: UExpression, catchParam: UParameter?): Boolean =
        evalCancellationOutcome(body, catchParam) == PathOutcome.AlwaysThrows

    private fun evalCancellationOutcome(
        expr: UExpression,
        catchParam: UParameter?,
        evalReceiver: Boolean = true,
        assumeCancellation: Boolean = true,
        localReturnScopes: List<UElement> = emptyList(),
    ): PathOutcome =
        when (val unwrapped = expr.skipParenthesizedExprDown()) {
            is UThrowExpression -> PathOutcome.AlwaysThrows
            is UYieldExpression -> unwrapped.expression?.let {
                evalCancellationOutcome(
                    it,
                    catchParam,
                    assumeCancellation = assumeCancellation,
                    localReturnScopes = localReturnScopes,
                )
            } ?: PathOutcome.FallsThrough
            is UReturnExpression -> {
                val ret = unwrapped.returnExpression?.let {
                    evalCancellationOutcome(
                        it,
                        catchParam,
                        assumeCancellation = assumeCancellation,
                        localReturnScopes = localReturnScopes,
                    )
                }
                val matchedScope = matchLocalReturnScope(unwrapped.jumpTarget, localReturnScopes)
                when {
                    ret == PathOutcome.AlwaysThrows -> PathOutcome.AlwaysThrows
                    ret == PathOutcome.MayExit -> PathOutcome.MayExit
                    matchedScope != null -> {
                        val targets = if (ret is PathOutcome.MayLocalReturn) ret.targets + matchedScope else setOf(matchedScope)
                        PathOutcome.MayLocalReturn(targets)
                    }
                    else -> PathOutcome.MayExit
                }
            }
            is UBreakExpression, is UContinueExpression -> PathOutcome.MayExit
            is UBlockExpression -> sequenceOutcome(unwrapped.expressions, catchParam, assumeCancellation, localReturnScopes)
            is UExpressionList -> sequenceOutcome(unwrapped.expressions, catchParam, assumeCancellation, localReturnScopes)
            is UIfExpression -> when (
                val cond = evalCondition(
                    unwrapped.condition,
                    assumeCancellation = assumeCancellation,
                    catchParam = catchParam,
                    localReturnScopes = localReturnScopes,
                )
            ) {
                is ConditionResult.Terminates -> when (cond.outcome) {
                    PathOutcome.AlwaysThrows, PathOutcome.MayExit -> cond.outcome
                    else -> joinOutcome(
                        listOf(
                            cond.outcome,
                            unwrapped.thenExpression?.let {
                                evalCancellationOutcome(
                                    it,
                                    catchParam,
                                    assumeCancellation = assumeCancellation,
                                    localReturnScopes = localReturnScopes,
                                )
                            } ?: PathOutcome.FallsThrough,
                            unwrapped.elseExpression?.let {
                                evalCancellationOutcome(
                                    it,
                                    catchParam,
                                    assumeCancellation = assumeCancellation,
                                    localReturnScopes = localReturnScopes,
                                )
                            } ?: PathOutcome.FallsThrough,
                        ),
                    )
                }
                is ConditionResult.Value -> when (cond.truth) {
                    true -> unwrapped.thenExpression?.let {
                        evalCancellationOutcome(
                            it,
                            catchParam,
                            assumeCancellation = assumeCancellation,
                            localReturnScopes = localReturnScopes,
                        )
                    } ?: PathOutcome.FallsThrough
                    false -> unwrapped.elseExpression?.let {
                        evalCancellationOutcome(
                            it,
                            catchParam,
                            assumeCancellation = assumeCancellation,
                            localReturnScopes = localReturnScopes,
                        )
                    } ?: PathOutcome.FallsThrough
                    null -> joinOutcome(
                        listOf(
                            unwrapped.thenExpression?.let {
                                evalCancellationOutcome(
                                    it,
                                    catchParam,
                                    assumeCancellation = assumeCancellation,
                                    localReturnScopes = localReturnScopes,
                                )
                            } ?: PathOutcome.FallsThrough,
                            unwrapped.elseExpression?.let {
                                evalCancellationOutcome(
                                    it,
                                    catchParam,
                                    assumeCancellation = assumeCancellation,
                                    localReturnScopes = localReturnScopes,
                                )
                            } ?: PathOutcome.FallsThrough,
                        ),
                    )
                }
            }
            is USwitchExpression -> {
                val subjectOut = unwrapped.expression?.let {
                    evalCancellationOutcome(
                        it,
                        catchParam,
                        assumeCancellation = assumeCancellation,
                        localReturnScopes = localReturnScopes,
                    )
                }
                if (subjectOut == PathOutcome.AlwaysThrows || subjectOut == PathOutcome.MayExit) {
                    subjectOut
                } else {
                    val hasSubject = unwrapped.expression != null
                    val clauses = unwrapped.body.expressions.filterIsInstance<USwitchClauseExpressionWithBody>()
                    val subjectMatchesCatch = unwrapped.expression?.let { matchesCatchParam(it, catchParam) } == true
                    val outcomes = mutableListOf<PathOutcome>()
                    if (subjectOut is PathOutcome.MayLocalReturn) {
                        outcomes += subjectOut
                    }
                    var definitelyMatched = false
                    for (clause in clauses) {
                        if (clause.caseValues.isEmpty()) {
                            outcomes += evalCancellationOutcome(
                                clause.body,
                                catchParam,
                                assumeCancellation = assumeCancellation,
                                localReturnScopes = localReturnScopes,
                            )
                            definitelyMatched = true
                            break
                        }
                        var clauseMatched = false
                        var allFalse = true
                        var clauseTerminated: PathOutcome? = null
                        for (caseVal in clause.caseValues) {
                            when (
                                val res = evalCaseCondition(
                                    caseVal,
                                    assumeCancellation = assumeCancellation,
                                    catchParam = catchParam,
                                    subjectMatchesCatch = subjectMatchesCatch,
                                    hasSubject = hasSubject,
                                    localReturnScopes = localReturnScopes,
                                )
                            ) {
                                is ConditionResult.Terminates -> {
                                    if (res.outcome is PathOutcome.MayLocalReturn) {
                                        outcomes += res.outcome
                                        allFalse = false
                                    } else {
                                        clauseTerminated = res.outcome
                                        break
                                    }
                                }
                                is ConditionResult.Value -> {
                                    if (res.truth == true) {
                                        clauseMatched = true
                                        allFalse = false
                                        break
                                    }
                                    if (res.truth != false) {
                                        allFalse = false
                                    }
                                }
                            }
                        }
                        if (clauseTerminated != null) {
                            outcomes += clauseTerminated
                            if (clauseTerminated == PathOutcome.AlwaysThrows && !allFalse) {
                                outcomes += evalCancellationOutcome(
                                    clause.body,
                                    catchParam,
                                    assumeCancellation = assumeCancellation,
                                    localReturnScopes = localReturnScopes,
                                )
                            }
                            definitelyMatched = true
                            break
                        }
                        if (clauseMatched) {
                            outcomes += evalCancellationOutcome(
                                clause.body,
                                catchParam,
                                assumeCancellation = assumeCancellation,
                                localReturnScopes = localReturnScopes,
                            )
                            definitelyMatched = true
                            break
                        }
                        if (allFalse) continue
                        outcomes += evalCancellationOutcome(
                            clause.body,
                            catchParam,
                            assumeCancellation = assumeCancellation,
                            localReturnScopes = localReturnScopes,
                        )
                    }
                    if (!definitelyMatched) outcomes += PathOutcome.FallsThrough
                    joinOutcome(outcomes)
                }
            }
            is UCallExpression -> {
                if (assumeCancellation && unwrapped.methodName in CANCELLATION_SAFE_HELPERS) {
                    PathOutcome.AlwaysThrows
                } else {
                    val unwrappedArgs = unwrapped.valueArguments.map(::unwrapArg)
                    val lambdaScopes = unwrappedArgs.mapNotNull(::lambdaScopeOf)
                    val evalParts = buildList {
                        if (evalReceiver) unwrapped.receiver?.let(::add)
                        unwrappedArgs.filter { lambdaScopeOf(it) == null }.forEach(::add)
                    }
                    val partOutcome = sequenceOutcome(evalParts, catchParam, assumeCancellation, localReturnScopes)
                    thenOutcome(partOutcome) {
                        when {
                            lambdaScopes.size == 1 && isStdlibScopeCall(unwrapped) -> {
                                val (scope, lambda) = lambdaScopes.first()
                                when (
                                    val bodyOut = evalCancellationOutcome(
                                        lambda.body,
                                        catchParam,
                                        assumeCancellation = assumeCancellation,
                                        localReturnScopes = localReturnScopes + scope,
                                    )
                                ) {
                                    PathOutcome.AlwaysThrows -> PathOutcome.AlwaysThrows
                                    PathOutcome.MayExit -> PathOutcome.MayExit
                                    is PathOutcome.MayLocalReturn -> {
                                        val remaining = bodyOut.targets - scope
                                        if (remaining.isEmpty()) PathOutcome.FallsThrough else PathOutcome.MayLocalReturn(remaining)
                                    }
                                    PathOutcome.FallsThrough -> PathOutcome.FallsThrough
                                }
                            }
                            lambdaScopes.isNotEmpty() -> joinOutcome(lambdaScopes.map { (scope, _) -> classifyEscapingReturns(scope, localReturnScopes) })
                            else -> PathOutcome.FallsThrough
                        }
                    }
                }
            }
            is UDeclarationsExpression -> {
                val initializers = unwrapped.declarations.mapNotNull { (it as? ULocalVariable)?.uastInitializer }
                sequenceOutcome(initializers, catchParam, assumeCancellation, localReturnScopes)
            }
            is ULabeledExpression -> if (lambdaScopeOf(unwrapped) != null) {
                classifyEscapingReturns(unwrapped, localReturnScopes)
            } else {
                evalCancellationOutcome(
                    unwrapped.expression,
                    catchParam,
                    assumeCancellation = assumeCancellation,
                    localReturnScopes = localReturnScopes,
                )
            }
            is UPolyadicExpression -> when {
                unwrapped.operator.text == "?:" ||
                    unwrapped.operator == UastBinaryOperator.LOGICAL_AND ||
                    unwrapped.operator == UastBinaryOperator.LOGICAL_OR -> {
                    val operands = unwrapped.operands
                    if (operands.isEmpty()) {
                        PathOutcome.FallsThrough
                    } else {
                        var acc = evalCancellationOutcome(
                            operands.first(),
                            catchParam,
                            assumeCancellation = assumeCancellation,
                            localReturnScopes = localReturnScopes,
                        )
                        if (acc == PathOutcome.AlwaysThrows || acc == PathOutcome.MayExit) {
                            acc
                        } else {
                            for (i in 1 until operands.size) {
                                val next = evalCancellationOutcome(
                                    operands[i],
                                    catchParam,
                                    assumeCancellation = assumeCancellation,
                                    localReturnScopes = localReturnScopes,
                                )
                                if (next == PathOutcome.MayExit) {
                                    acc = PathOutcome.MayExit
                                    break
                                }
                                if (next == PathOutcome.AlwaysThrows) {
                                    break
                                }
                                acc = joinOutcome(listOf(acc, next))
                            }
                            acc
                        }
                    }
                }
                else -> sequenceOutcome(
                    unwrapped.operands,
                    catchParam,
                    assumeCancellation,
                    localReturnScopes,
                )
            }
            is UBinaryExpressionWithType ->
                evalCancellationOutcome(
                    unwrapped.operand,
                    catchParam,
                    assumeCancellation = assumeCancellation,
                    localReturnScopes = localReturnScopes,
                )
            is UQualifiedReferenceExpression -> {
                val receiverOut = evalCancellationOutcome(
                    unwrapped.receiver,
                    catchParam,
                    assumeCancellation = assumeCancellation,
                    localReturnScopes = localReturnScopes,
                )
                thenOutcome(receiverOut) {
                    val selectorOut = evalCancellationOutcome(
                        unwrapped.selector,
                        catchParam,
                        evalReceiver = false,
                        assumeCancellation = assumeCancellation,
                        localReturnScopes = localReturnScopes,
                    )
                    if (isSafeQualified(unwrapped)) {
                        joinOutcome(listOf(PathOutcome.FallsThrough, selectorOut))
                    } else {
                        selectorOut
                    }
                }
            }
            is UTryExpression -> {
                val fin = unwrapped.finallyClause?.let {
                    evalCancellationOutcome(
                        it,
                        catchParam,
                        assumeCancellation = assumeCancellation,
                        localReturnScopes = localReturnScopes,
                    )
                } ?: PathOutcome.FallsThrough
                thenOutcome(fin) {
                    val tryOut = evalCancellationOutcome(
                        unwrapped.tryClause,
                        catchParam,
                        assumeCancellation = assumeCancellation,
                        localReturnScopes = localReturnScopes,
                    )
                    val catchOuts = unwrapped.catchClauses.map {
                        evalCancellationOutcome(
                            it.body,
                            catchParam,
                            assumeCancellation = assumeCancellation,
                            localReturnScopes = localReturnScopes,
                        )
                    }
                    if (catchOuts.isEmpty()) tryOut else joinOutcome(listOf(tryOut) + catchOuts)
                }
            }
            is UArrayAccessExpression -> sequenceOutcome(
                listOf(unwrapped.receiver) + unwrapped.indices,
                catchParam,
                assumeCancellation,
                localReturnScopes,
            )
            is UPrefixExpression -> evalCancellationOutcome(
                unwrapped.operand,
                catchParam,
                assumeCancellation = assumeCancellation,
                localReturnScopes = localReturnScopes,
            )
            is UPostfixExpression -> evalCancellationOutcome(
                unwrapped.operand,
                catchParam,
                assumeCancellation = assumeCancellation,
                localReturnScopes = localReturnScopes,
            )
            else -> classifyEscapingReturns(unwrapped, localReturnScopes)
        }

    private inline fun thenOutcome(first: PathOutcome, second: () -> PathOutcome): PathOutcome = when (first) {
        PathOutcome.AlwaysThrows -> PathOutcome.AlwaysThrows
        PathOutcome.MayExit -> PathOutcome.MayExit
        PathOutcome.FallsThrough -> second()
        is PathOutcome.MayLocalReturn -> when (val next = second()) {
            PathOutcome.MayExit -> PathOutcome.MayExit
            is PathOutcome.MayLocalReturn -> PathOutcome.MayLocalReturn(first.targets + next.targets)
            PathOutcome.AlwaysThrows, PathOutcome.FallsThrough -> first
        }
    }

    private fun sequenceOutcome(
        expressions: List<UExpression>,
        catchParam: UParameter?,
        assumeCancellation: Boolean = true,
        localReturnScopes: List<UElement> = emptyList(),
    ): PathOutcome {
        var acc: PathOutcome = PathOutcome.FallsThrough
        for (expr in expressions) {
            acc = thenOutcome(acc) {
                evalCancellationOutcome(
                    expr,
                    catchParam,
                    assumeCancellation = assumeCancellation,
                    localReturnScopes = localReturnScopes,
                )
            }
            if (acc == PathOutcome.AlwaysThrows || acc == PathOutcome.MayExit) return acc
        }
        return acc
    }

    private fun joinOutcome(outcomes: List<PathOutcome>): PathOutcome {
        if (outcomes.isEmpty()) return PathOutcome.FallsThrough
        if (outcomes.all { it == PathOutcome.AlwaysThrows }) return PathOutcome.AlwaysThrows
        if (outcomes.any { it == PathOutcome.MayExit }) return PathOutcome.MayExit
        val localTargets = outcomes
            .filterIsInstance<PathOutcome.MayLocalReturn>()
            .flatMapTo(LinkedHashSet()) { it.targets }
        if (localTargets.isNotEmpty()) return PathOutcome.MayLocalReturn(localTargets)
        return PathOutcome.FallsThrough
    }

    private fun matchLocalReturnScope(target: UElement?, localReturnScopes: List<UElement>): UElement? =
        target?.let { resolved -> localReturnScopes.lastOrNull { isInsideElement(resolved, it) } }

    private fun classifyEscapingReturns(scope: UElement, localReturnScopes: List<UElement>): PathOutcome {
        var nonLocal = false
        val localTargets = LinkedHashSet<UElement>()
        scope.accept(object : AbstractUastVisitor() {
            override fun visitElement(node: UElement): Boolean = nonLocal

            override fun visitReturnExpression(node: UReturnExpression): Boolean {
                if (nonLocal) return true
                val target = node.jumpTarget
                if (target != null && isInsideElement(target, scope)) {
                    return false
                }
                val matchedScope = matchLocalReturnScope(target, localReturnScopes)
                if (matchedScope != null) {
                    localTargets += matchedScope
                } else {
                    nonLocal = true
                    return true
                }
                return false
            }
        })
        return when {
            nonLocal -> PathOutcome.MayExit
            localTargets.isNotEmpty() -> PathOutcome.MayLocalReturn(localTargets)
            else -> PathOutcome.FallsThrough
        }
    }

    private fun isInsideElement(element: UElement, container: UElement): Boolean {
        var cur: UElement? = element
        while (cur != null) {
            if (cur === container || (cur.sourcePsi != null && cur.sourcePsi == container.sourcePsi)) return true
            cur = cur.uastParent
        }
        return false
    }

    private fun isWhenIsPattern(raw: UExpression, unwrapped: UExpression): Boolean {
        fun psiIsPattern(psi: PsiElement?): Boolean {
            var cur: PsiElement? = psi
            while (cur != null) {
                if (cur is KtWhenConditionIsPattern) return true
                if (cur is KtWhenCondition) return false
                cur = cur.parent
            }
            return false
        }
        return psiIsPattern(raw.sourcePsi) || psiIsPattern(unwrapped.sourcePsi)
    }

    private fun evalCaseValue(
        expr: UExpression,
        assumeCancellation: Boolean,
        catchParam: UParameter?,
        subjectMatchesCatch: Boolean,
        hasSubject: Boolean,
    ): Boolean? =
        (evalCaseCondition(expr, assumeCancellation, catchParam, subjectMatchesCatch, hasSubject) as? ConditionResult.Value)?.truth

    private fun evalCaseCondition(
        expr: UExpression,
        assumeCancellation: Boolean,
        catchParam: UParameter?,
        subjectMatchesCatch: Boolean,
        hasSubject: Boolean,
        localReturnScopes: List<UElement> = emptyList(),
    ): ConditionResult {
        val unwrapped = expr.skipParenthesizedExprDown()
        if (!hasSubject) {
            return evalCondition(
                unwrapped,
                assumeCancellation = assumeCancellation,
                catchParam = catchParam,
                localReturnScopes = localReturnScopes,
            )
        }
        if (isWhenIsPattern(expr, unwrapped)) {
            if (unwrapped is UTypeReferenceExpression) {
                if (!subjectMatchesCatch) return ConditionResult.Value(null)
                return ConditionResult.Value(evalTypeCheck(unwrapped, negated = false, assumeCancellation = assumeCancellation))
            }
            if (unwrapped is UBinaryExpressionWithType && subjectMatchesCatch) {
                val negated = instanceCheckNegated(unwrapped)
                if (negated != null) {
                    val opOut = evalCancellationOutcome(
                        unwrapped.operand,
                        catchParam,
                        assumeCancellation = assumeCancellation,
                        localReturnScopes = localReturnScopes,
                    )
                    if (opOut != PathOutcome.FallsThrough) return ConditionResult.Terminates(opOut)
                    val typeRef = unwrapped.typeReference ?: return ConditionResult.Value(null)
                    return ConditionResult.Value(evalTypeCheck(typeRef, negated = negated, assumeCancellation = assumeCancellation))
                }
            }
        }
        return outcomeToCondition(unwrapped, catchParam, assumeCancellation, localReturnScopes)
    }

    private fun instanceCheckNegated(expr: UBinaryExpressionWithType): Boolean? = when {
        expr.operationKind == UastBinaryExpressionWithTypeKind.InstanceCheck.INSTANCE -> false
        expr.operationKind is UastBinaryExpressionWithTypeKind.InstanceCheck && expr.operationKind.name == "!is" -> true
        else -> null
    }

    private fun evalPredicate(expr: UExpression, assumeCancellation: Boolean, catchParam: UParameter?): Boolean? =
        (evalCondition(expr, assumeCancellation, catchParam) as? ConditionResult.Value)?.truth

    private fun evalCondition(
        expr: UExpression,
        assumeCancellation: Boolean,
        catchParam: UParameter?,
        localReturnScopes: List<UElement> = emptyList(),
    ): ConditionResult =
        when (val unwrapped = expr.skipParenthesizedExprDown()) {
            is ULiteralExpression -> ConditionResult.Value(unwrapped.value as? Boolean)
            is UBinaryExpressionWithType -> {
                val opOut = evalCancellationOutcome(
                    unwrapped.operand,
                    catchParam,
                    assumeCancellation = assumeCancellation,
                    localReturnScopes = localReturnScopes,
                )
                if (opOut != PathOutcome.FallsThrough) {
                    ConditionResult.Terminates(opOut)
                } else {
                    val typeRef = unwrapped.typeReference
                    if (typeRef == null || !matchesCatchParam(unwrapped.operand, catchParam)) {
                        ConditionResult.Value(null)
                    } else {
                        ConditionResult.Value(
                            instanceCheckNegated(unwrapped)?.let {
                                evalTypeCheck(typeRef, negated = it, assumeCancellation = assumeCancellation)
                            },
                        )
                    }
                }
            }
            is UPrefixExpression -> {
                if (unwrapped.operator == UastPrefixOperator.LOGICAL_NOT) {
                    when (val inner = evalCondition(unwrapped.operand, assumeCancellation, catchParam, localReturnScopes)) {
                        is ConditionResult.Terminates -> inner
                        is ConditionResult.Value -> ConditionResult.Value(inner.truth?.let { !it })
                    }
                } else {
                    outcomeToCondition(unwrapped.operand, catchParam, assumeCancellation, localReturnScopes)
                }
            }
            is ULabeledExpression -> evalCondition(
                unwrapped.expression,
                assumeCancellation = assumeCancellation,
                catchParam = catchParam,
                localReturnScopes = localReturnScopes,
            )
            is UPolyadicExpression -> when (unwrapped.operator) {
                UastBinaryOperator.LOGICAL_AND -> evalShortCircuitCondition(
                    unwrapped.operands,
                    shortCircuitOn = false,
                    assumeCancellation = assumeCancellation,
                    catchParam = catchParam,
                    localReturnScopes = localReturnScopes,
                )
                UastBinaryOperator.LOGICAL_OR -> evalShortCircuitCondition(
                    unwrapped.operands,
                    shortCircuitOn = true,
                    assumeCancellation = assumeCancellation,
                    catchParam = catchParam,
                    localReturnScopes = localReturnScopes,
                )
                else -> outcomeToCondition(unwrapped, catchParam, assumeCancellation, localReturnScopes)
            }
            else -> outcomeToCondition(unwrapped, catchParam, assumeCancellation, localReturnScopes)
        }

    private fun outcomeToCondition(
        expr: UExpression,
        catchParam: UParameter?,
        assumeCancellation: Boolean = true,
        localReturnScopes: List<UElement> = emptyList(),
    ): ConditionResult =
        when (
            val out = evalCancellationOutcome(
                expr,
                catchParam,
                assumeCancellation = assumeCancellation,
                localReturnScopes = localReturnScopes,
            )
        ) {
            PathOutcome.FallsThrough -> ConditionResult.Value(null)
            else -> ConditionResult.Terminates(out)
        }

    private fun evalShortCircuitCondition(
        operands: List<UExpression>,
        shortCircuitOn: Boolean,
        assumeCancellation: Boolean,
        catchParam: UParameter?,
        localReturnScopes: List<UElement>,
    ): ConditionResult {
        if (operands.isEmpty()) return ConditionResult.Value(null)
        var acc = evalCondition(operands.first(), assumeCancellation, catchParam, localReturnScopes)
        for (i in 1 until operands.size) {
            if (acc is ConditionResult.Terminates) {
                if (acc.outcome == PathOutcome.AlwaysThrows || acc.outcome == PathOutcome.MayExit) return acc
                val right = evalCondition(operands[i], assumeCancellation, catchParam, localReturnScopes)
                when {
                    right is ConditionResult.Terminates && right.outcome == PathOutcome.MayExit -> return right
                    right is ConditionResult.Terminates && right.outcome == PathOutcome.AlwaysThrows -> return acc
                    right is ConditionResult.Terminates && right.outcome is PathOutcome.MayLocalReturn ->
                        acc = ConditionResult.Terminates(
                            PathOutcome.MayLocalReturn((acc.outcome as PathOutcome.MayLocalReturn).targets + right.outcome.targets),
                        )
                    right is ConditionResult.Value && right.truth == shortCircuitOn -> return acc
                }
                continue
            }
            val leftTruth = (acc as ConditionResult.Value).truth
            if (leftTruth == shortCircuitOn) return acc
            when (val right = evalCondition(operands[i], assumeCancellation, catchParam, localReturnScopes)) {
                is ConditionResult.Terminates -> when {
                    leftTruth == !shortCircuitOn -> {
                        if (right.outcome == PathOutcome.AlwaysThrows || right.outcome == PathOutcome.MayExit) return right
                        acc = right
                    }
                    right.outcome == PathOutcome.MayExit -> return right
                    right.outcome == PathOutcome.AlwaysThrows -> return ConditionResult.Value(null)
                    else -> acc = right
                }
                is ConditionResult.Value -> when {
                    right.truth == shortCircuitOn -> return ConditionResult.Value(shortCircuitOn)
                    leftTruth == !shortCircuitOn && right.truth == !shortCircuitOn -> acc = ConditionResult.Value(!shortCircuitOn)
                    else -> acc = ConditionResult.Value(null)
                }
            }
        }
        return acc
    }

    private fun evalTypeCheck(ref: UTypeReferenceExpression, negated: Boolean, assumeCancellation: Boolean): Boolean? {
        val base = when {
            isCancellationType(ref) -> assumeCancellation
            isTimeoutCancellationType(ref) -> false
            assumeCancellation && isDisjointFromCancellation(ref) -> false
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
        return false
    }

    private fun isCancellationOnlyGuard(stmt: UExpression, catchParam: UParameter?): Boolean {
        val unwrapped = stmt.skipParenthesizedExprDown()
        if (unwrapped is UIfExpression) {
            return unwrapped.elseExpression == null &&
                evalPredicate(unwrapped.condition, assumeCancellation = false, catchParam = catchParam) == false
        }
        if (unwrapped is USwitchExpression) {
            val hasSubject = unwrapped.expression != null
            val subjectMatchesCatch = unwrapped.expression?.let { matchesCatchParam(it, catchParam) } == true
            val clauses = unwrapped.body.expressions.filterIsInstance<USwitchClauseExpressionWithBody>()
            return clauses.isNotEmpty() && clauses.all { clause ->
                clause.caseValues.isNotEmpty() &&
                    clause.caseValues.all {
                        evalCaseValue(
                            it,
                            assumeCancellation = false,
                            catchParam = catchParam,
                            subjectMatchesCatch = subjectMatchesCatch,
                            hasSubject = hasSubject,
                        ) == false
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
                val hasSubject = target.expression != null
                val subjectMatchesCatch = target.expression?.let { matchesCatchParam(it, catchParam) } == true
                val clauses = target.body.expressions.filterIsInstance<USwitchClauseExpressionWithBody>()
                val hasCancellationClause = clauses.any { clause ->
                    clause.caseValues.isNotEmpty() && clause.caseValues.any {
                        evalCaseValue(
                            it,
                            assumeCancellation = false,
                            catchParam = catchParam,
                            subjectMatchesCatch = subjectMatchesCatch,
                            hasSubject = hasSubject,
                        ) != null
                    }
                }
                if (!hasCancellationClause) {
                    null
                } else {
                    val broadClause = clauses.firstOrNull { clause ->
                        clause.caseValues.isEmpty() ||
                            clause.caseValues.any {
                                evalCaseValue(
                                    it,
                                    assumeCancellation = false,
                                    catchParam = catchParam,
                                    subjectMatchesCatch = subjectMatchesCatch,
                                    hasSubject = hasSubject,
                                ) == true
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
        private val STDLIB_SCOPE_FUNCTIONS = setOf("let", "run", "apply", "also", "with")
        private val STDLIB_SCOPE_OWNERS = setOf("kotlin.StandardKt", "kotlin.StandardKt__StandardKt")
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
