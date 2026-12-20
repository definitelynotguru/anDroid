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
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiType
import com.intellij.psi.PsiWildcardType
import java.util.EnumSet
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.uast.UBinaryExpression
import org.jetbrains.uast.UBinaryExpressionWithType
import org.jetbrains.uast.UBlockExpression
import org.jetbrains.uast.UBreakExpression
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UCatchClause
import org.jetbrains.uast.UContinueExpression
import org.jetbrains.uast.UDeclarationsExpression
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UExpression
import org.jetbrains.uast.UExpressionList
import org.jetbrains.uast.UIfExpression
import org.jetbrains.uast.ULambdaExpression
import org.jetbrains.uast.ULiteralExpression
import org.jetbrains.uast.ULocalVariable
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.UNamedExpression
import org.jetbrains.uast.UParenthesizedExpression
import org.jetbrains.uast.UPrefixExpression
import org.jetbrains.uast.UQualifiedReferenceExpression
import org.jetbrains.uast.UReturnExpression
import org.jetbrains.uast.USimpleNameReferenceExpression
import org.jetbrains.uast.USwitchClauseExpression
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
import org.jetbrains.uast.visitor.AbstractUastVisitor

class SilentCatchDetector : Detector(), SourceCodeScanner {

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
                if (caughtTypes.any(::isCancellationType) && alwaysThrows(clause.body)) {
                    cancellationRethrownEarlier = true
                }
                val broadType = caughtTypes.firstOrNull(::isBroadExceptionType) ?: continue
                val typeName = simpleNameOf(broadType)

                if (inSuspend && !cancellationRethrownEarlier && !handlesCancellation(clause.body)) {
                    context.report(
                        SWALLOWED_CANCELLATION_ISSUE,
                        clause,
                        context.getLocation(clause),
                        "Catching $typeName in a suspend context swallows CancellationException and breaks structured concurrency. " +
                            "Rethrow CancellationException before catching $typeName, or use callOutcome / runRpcOutcome.",
                    )
                }

                if (inAppPackage && isSilentBroadCatch(clause.body, inSuspend)) {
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

    private fun handlesCancellation(body: UExpression): Boolean {
        if (swallowsCancellation(body)) return false
        val statements = blockStatements(body)
        if (statements.lastOrNull()?.skipParenthesizedExprDown() is UThrowExpression) return true
        var handled = false
        body.accept(object : AbstractUastVisitor() {
            override fun visitCallExpression(node: UCallExpression): Boolean {
                if (handled) return true
                if (node.methodName in CANCELLATION_SAFE_HELPERS) {
                    handled = true
                    return true
                }
                return false
            }

            override fun visitIfExpression(node: UIfExpression): Boolean {
                if (handled) return true
                val polarity = cancellationCheckPolarity(node.condition)
                if (polarity == true && node.thenExpression?.let(::alwaysThrows) == true) {
                    handled = true
                    return true
                }
                if (polarity == false && node.elseExpression?.let(::alwaysThrows) == true) {
                    handled = true
                    return true
                }
                return false
            }

            override fun visitSwitchClauseExpression(node: USwitchClauseExpression): Boolean {
                if (handled) return true
                val matchesCancel = node.caseValues.any { cancellationCheckPolarity(it) == true }
                val clauseBody = (node as? USwitchClauseExpressionWithBody)?.body
                if (matchesCancel && clauseBody != null && alwaysThrows(clauseBody)) {
                    handled = true
                    return true
                }
                return false
            }
        })
        return handled
    }

    private fun swallowsCancellation(body: UExpression): Boolean {
        var swallowed = false
        body.accept(object : AbstractUastVisitor() {
            override fun visitIfExpression(node: UIfExpression): Boolean {
                if (swallowed) return true
                when (cancellationCheckPolarity(node.condition)) {
                    true -> {
                        val thenExpr = node.thenExpression
                        if (thenExpr == null || !alwaysThrows(thenExpr)) {
                            swallowed = true
                            return true
                        }
                    }
                    false -> {
                        val elseExpr = node.elseExpression
                        if (elseExpr != null && !alwaysThrows(elseExpr)) {
                            swallowed = true
                            return true
                        }
                    }
                    null -> Unit
                }
                return false
            }

            override fun visitSwitchClauseExpression(node: USwitchClauseExpression): Boolean {
                if (swallowed) return true
                val matchesCancel = node.caseValues.any { cancellationCheckPolarity(it) == true }
                if (matchesCancel) {
                    val clauseBody = (node as? USwitchClauseExpressionWithBody)?.body
                    if (clauseBody == null || !alwaysThrows(clauseBody)) {
                        swallowed = true
                        return true
                    }
                }
                return false
            }
        })
        return swallowed
    }

    private fun cancellationCheckPolarity(expr: UExpression): Boolean? = when (val unwrapped = expr.skipParenthesizedExprDown()) {
        is UBinaryExpressionWithType -> {
            if (unwrapped.typeReference?.let(::isCancellationType) != true) {
                null
            } else {
                when {
                    unwrapped.operationKind == UastBinaryExpressionWithTypeKind.InstanceCheck.INSTANCE -> true
                    unwrapped.operationKind is UastBinaryExpressionWithTypeKind.InstanceCheck && unwrapped.operationKind.name == "!is" -> false
                    else -> null
                }
            }
        }
        is UTypeReferenceExpression -> if (isCancellationType(unwrapped)) true else null
        is UPrefixExpression -> {
            if (unwrapped.operator == UastPrefixOperator.LOGICAL_NOT) {
                cancellationCheckPolarity(unwrapped.operand)?.let { !it }
            } else {
                null
            }
        }
        is UBinaryExpression -> {
            if (unwrapped.operator == UastBinaryOperator.LOGICAL_AND || unwrapped.operator == UastBinaryOperator.LOGICAL_OR) {
                cancellationCheckPolarity(unwrapped.leftOperand) ?: cancellationCheckPolarity(unwrapped.rightOperand)
            } else {
                null
            }
        }
        else -> null
    }

    private fun alwaysThrows(expr: UExpression): Boolean = when (val unwrapped = expr.skipParenthesizedExprDown()) {
        is UThrowExpression -> true
        is UYieldExpression -> unwrapped.expression?.let(::alwaysThrows) == true
        is UReturnExpression -> unwrapped.returnExpression?.let(::alwaysThrows) == true
        is UBlockExpression -> unwrapped.expressions.any(::alwaysThrows)
        is UExpressionList -> unwrapped.expressions.any(::alwaysThrows)
        is UIfExpression -> {
            val thenExpr = unwrapped.thenExpression
            val elseExpr = unwrapped.elseExpression
            thenExpr != null && elseExpr != null && alwaysThrows(thenExpr) && alwaysThrows(elseExpr)
        }
        else -> false
    }

    private fun isCancellationRethrowGuard(stmt: UExpression): Boolean {
        val unwrapped = stmt.skipParenthesizedExprDown()
        if (unwrapped is UIfExpression) {
            return unwrapped.elseExpression == null &&
                cancellationCheckPolarity(unwrapped.condition) == true &&
                unwrapped.thenExpression?.let(::alwaysThrows) == true
        }
        if (unwrapped is USwitchExpression) {
            val clauses = unwrapped.body.expressions.filterIsInstance<USwitchClauseExpressionWithBody>()
            return clauses.isNotEmpty() && clauses.all { clause ->
                clause.caseValues.isNotEmpty() &&
                    clause.caseValues.all { cancellationCheckPolarity(it) == true } &&
                    alwaysThrows(clause.body)
            }
        }
        return false
    }

    private fun nonCancellationStatements(body: UExpression): List<UExpression> {
        val statements = blockStatements(body)
        if (statements.size == 1) {
            val single = statements.single().skipParenthesizedExprDown()
            val ifExpr = when (single) {
                is UIfExpression -> single
                is UReturnExpression -> single.returnExpression?.skipParenthesizedExprDown() as? UIfExpression
                else -> null
            }
            if (ifExpr != null &&
                cancellationCheckPolarity(ifExpr.condition) == true &&
                ifExpr.thenExpression?.let(::alwaysThrows) == true &&
                ifExpr.elseExpression != null
            ) {
                return nonCancellationStatements(ifExpr.elseExpression!!)
            }
        }
        return statements.filterNot(::isCancellationRethrowGuard)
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

    private fun isSilentBroadCatch(body: UExpression, inSuspend: Boolean): Boolean {
        val statements = nonCancellationStatements(body)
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

    private fun blockStatements(expr: UExpression): List<UExpression> {
        val unwrapped = expr.skipParenthesizedExprDown()
        return if (unwrapped is UBlockExpression) unwrapped.expressions else listOf(unwrapped)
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
