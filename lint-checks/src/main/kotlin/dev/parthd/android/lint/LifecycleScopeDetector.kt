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
import com.intellij.psi.PsiField
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiType
import com.intellij.psi.PsiWildcardType
import java.util.EnumSet
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.uast.UArrayAccessExpression
import org.jetbrains.uast.UBinaryExpression
import org.jetbrains.uast.UBlockExpression
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UExpression
import org.jetbrains.uast.UImportStatement
import org.jetbrains.uast.ULambdaExpression
import org.jetbrains.uast.ULiteralExpression
import org.jetbrains.uast.ULocalVariable
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.UNamedExpression
import org.jetbrains.uast.UParenthesizedExpression
import org.jetbrains.uast.UQualifiedReferenceExpression
import org.jetbrains.uast.UReferenceExpression
import org.jetbrains.uast.UReturnExpression
import org.jetbrains.uast.USimpleNameReferenceExpression
import org.jetbrains.uast.UVariable
import org.jetbrains.uast.UastBinaryOperator
import org.jetbrains.uast.getParentOfType
import org.jetbrains.uast.skipParenthesizedExprDown
import org.jetbrains.uast.toUElement
import org.jetbrains.uast.visitor.AbstractUastVisitor

class LifecycleScopeDetector : Detector(), SourceCodeScanner {

    private sealed interface JobElement {
        /** Guaranteed bound to a non-null parent Job (e.g. `parent.coroutineContext`, `SupervisorJob(nonNullParent)`). */
        data object ParentBound : JobElement

        /** Detached/root Job or context variable whose cancellation requires cancelling one of [cancellableTargets] or the scope itself. */
        data class Unbound(val cancellableTargets: Set<PsiElement>) : JobElement
    }

    override fun getApplicableUastTypes(): List<Class<out UElement>> = listOf(
        UCallExpression::class.java,
        USimpleNameReferenceExpression::class.java,
    )

    override fun createUastHandler(context: JavaContext): UElementHandler = object : UElementHandler() {
        override fun visitSimpleNameReferenceExpression(node: USimpleNameReferenceExpression) {
            checkGlobalScope(context, node)
        }

        override fun visitCallExpression(node: UCallExpression) {
            checkDetachedScope(context, node)
            checkUnstructuredHold(context, node)
        }
    }

    private fun checkGlobalScope(context: JavaContext, node: USimpleNameReferenceExpression) {
        if (node.getParentOfType<UImportStatement>(strict = true) != null) return
        val resolved = node.resolve() ?: return
        val isGlobalScope = when (resolved) {
            is PsiClass -> resolved.qualifiedName == GLOBAL_SCOPE_FQN
            is PsiField -> resolved.containingClass?.qualifiedName == GLOBAL_SCOPE_FQN
            else -> false
        }
        if (!isGlobalScope) return
        context.report(
            DETACHED_SCOPE_ISSUE,
            node,
            context.getLocation(node),
            "Do not use GlobalScope: coroutines launched on it outlive their owner and leak resources. " +
                "Launch on an owner-bound CoroutineScope (or scope.launchHeld(hold) when holding a resource).",
        )
    }

    private fun checkDetachedScope(context: JavaContext, node: UCallExpression) {
        val resolved = node.resolve() ?: return
        val pkg = context.evaluator.getPackage(resolved)?.qualifiedName.orEmpty()
        if (pkg != COROUTINES_PKG) return
        val methodName = resolved.name
        if (methodName != "CoroutineScope" && methodName != "MainScope") return

        val contextArg = if (methodName == "CoroutineScope") {
            node.valueArguments.firstOrNull()?.let(::unwrapArg)
        } else {
            null
        }
        val effectiveJob = contextArg?.let { effectiveJobElement(context, it, HashSet()) }
        if (effectiveJob is JobElement.ParentBound) return

        val jobVarsInContext = (effectiveJob as? JobElement.Unbound)?.cancellableTargets.orEmpty()
        if (hasPairedCancelInOwner(context, node, jobVarsInContext)) return

        context.report(
            DETACHED_SCOPE_ISSUE,
            node,
            context.getLocation(node),
            "Detached $methodName has no parent Job and no paired .cancel() in its owner, so coroutines launched on it can outlive the owner and leak resources. " +
                "Bind it to a parent Job with SupervisorJob(parentScope.coroutineContext[Job]), call .cancel() when the owner closes, or pass an existing owner scope.",
        )
    }

    private fun effectiveJobElement(
        context: JavaContext,
        expr: UExpression,
        visited: MutableSet<PsiElement>,
    ): JobElement? {
        var effective: JobElement? = null
        for (part in flattenPlus(expr)) {
            val partJob = classifyJobElement(context, part, visited)
            if (partJob != null) effective = partJob
        }
        return effective
    }

    private fun flattenPlus(expr: UExpression): List<UExpression> {
        val unwrapped = expr.skipParenthesizedExprDown()
        if (unwrapped is UBinaryExpression && unwrapped.operator == UastBinaryOperator.PLUS) {
            return flattenPlus(unwrapped.leftOperand) + flattenPlus(unwrapped.rightOperand)
        }
        if (unwrapped is UCallExpression && unwrapped.methodName == "plus" && unwrapped.receiver != null && unwrapped.valueArguments.size == 1) {
            return flattenPlus(unwrapped.receiver!!) + flattenPlus(unwrapArg(unwrapped.valueArguments.first()))
        }
        return listOf(unwrapped)
    }

    private fun classifyJobElement(
        context: JavaContext,
        expr: UExpression,
        visited: MutableSet<PsiElement>,
    ): JobElement? {
        val unwrapped = expr.skipParenthesizedExprDown()
        if (unwrapped is UCallExpression) {
            val resolved = unwrapped.resolve()
            if (resolved != null) {
                val pkg = context.evaluator.getPackage(resolved)?.qualifiedName.orEmpty()
                if (pkg == COROUTINES_PKG && (resolved.name == "SupervisorJob" || resolved.name == "Job")) {
                    val arg = unwrapped.valueArguments.firstOrNull()?.let(::unwrapArg)
                    return if (arg != null && isGuaranteedNonNullParentJob(context, arg, HashSet())) {
                        JobElement.ParentBound
                    } else {
                        JobElement.Unbound(emptySet())
                    }
                }
            }
            return classifyContextType(context, resolved?.returnType ?: unwrapped.getExpressionType(), emptySet())
        }
        if (unwrapped is UQualifiedReferenceExpression) {
            val selector = unwrapped.selector.skipParenthesizedExprDown()
            if (selector is USimpleNameReferenceExpression && selector.identifier == "coroutineContext") {
                return JobElement.ParentBound
            }
            return classifyJobElement(context, selector, visited)
        }
        if (unwrapped is UReferenceExpression) {
            if (unwrapped is USimpleNameReferenceExpression && unwrapped.identifier == "coroutineContext") {
                return JobElement.ParentBound
            }
            val target = unwrapped.resolve() ?: return classifyContextType(context, unwrapped.getExpressionType(), emptySet())
            val canon = canonicalTarget(target)
            if (!visited.add(canon)) return null
            try {
                val uTarget = target.toUElement()
                if (uTarget is UVariable) {
                    val init = uTarget.uastInitializer
                    if (init != null) {
                        return when (val inner = effectiveJobElement(context, init, visited)) {
                            is JobElement.ParentBound -> JobElement.ParentBound
                            is JobElement.Unbound -> JobElement.Unbound(inner.cancellableTargets + canon)
                            null -> classifyContextType(context, uTarget.type, setOf(canon))
                        }
                    }
                    return classifyContextType(context, uTarget.type, setOf(canon))
                }
                return classifyContextType(context, unwrapped.getExpressionType(), setOf(canon))
            } finally {
                visited.remove(canon)
            }
        }
        return classifyContextType(context, unwrapped.getExpressionType(), emptySet())
    }

    private fun isGuaranteedNonNullParentJob(
        context: JavaContext,
        arg: UExpression,
        visited: MutableSet<PsiElement>,
    ): Boolean {
        val unwrapped = arg.skipParenthesizedExprDown()
        if ((unwrapped as? ULiteralExpression)?.isNull == true) return false
        if (isCoroutineContextJobLookup(unwrapped)) return true
        return !isNullableExpression(context, unwrapped, visited)
    }

    private fun isCoroutineContextJobLookup(expr: UExpression): Boolean {
        val unwrapped = expr.skipParenthesizedExprDown()
        return when (unwrapped) {
            is UArrayAccessExpression ->
                isCoroutineContextExpr(unwrapped.receiver) &&
                    unwrapped.indices.singleOrNull()?.let(::isJobKeyExpr) == true
            is UCallExpression ->
                unwrapped.methodName == "get" &&
                    unwrapped.receiver?.let(::isCoroutineContextExpr) == true &&
                    unwrapped.valueArguments.singleOrNull()?.let(::unwrapArg)?.let(::isJobKeyExpr) == true
            is UQualifiedReferenceExpression -> {
                val sel = unwrapped.selector.skipParenthesizedExprDown() as? UCallExpression
                sel != null &&
                    sel.methodName == "get" &&
                    isCoroutineContextExpr(unwrapped.receiver) &&
                    sel.valueArguments.singleOrNull()?.let(::unwrapArg)?.let(::isJobKeyExpr) == true
            }
            else -> false
        }
    }

    private fun isCoroutineContextExpr(expr: UExpression): Boolean {
        val unwrapped = expr.skipParenthesizedExprDown()
        return when (unwrapped) {
            is USimpleNameReferenceExpression -> unwrapped.identifier == "coroutineContext"
            is UQualifiedReferenceExpression ->
                (unwrapped.selector.skipParenthesizedExprDown() as? USimpleNameReferenceExpression)?.identifier == "coroutineContext"
            else -> false
        }
    }

    private fun isJobKeyExpr(expr: UExpression): Boolean {
        val unwrapped = expr.skipParenthesizedExprDown()
        val resolved = when (unwrapped) {
            is UReferenceExpression -> unwrapped.resolve()
            is UQualifiedReferenceExpression -> (unwrapped.selector.skipParenthesizedExprDown() as? UReferenceExpression)?.resolve()
            else -> null
        }
        val fqn = when (resolved) {
            is PsiClass -> resolved.qualifiedName
            is PsiField -> resolved.containingClass?.qualifiedName
            else -> null
        }
        return fqn == JOB_FQN || fqn == "$JOB_FQN.Key"
    }

    private fun isNullableExpression(
        context: JavaContext,
        expr: UExpression,
        visited: MutableSet<PsiElement>,
    ): Boolean {
        val unwrapped = expr.skipParenthesizedExprDown()
        if ((unwrapped as? ULiteralExpression)?.isNull == true) return true
        if (unwrapped.sourcePsi is KtSafeQualifiedExpression) return true
        if (unwrapped.getExpressionType()?.annotations?.any { it.qualifiedName?.endsWith(".Nullable") == true } == true) {
            return true
        }
        if (unwrapped is UQualifiedReferenceExpression) {
            return isNullableExpression(context, unwrapped.selector, visited)
        }
        if (unwrapped is UReferenceExpression) {
            val target = unwrapped.resolve() ?: return false
            if (hasNullableAnnotation(context, target as? PsiModifierListOwner)) return true
            val nav = target.navigationElement ?: target
            if (nav is KtCallableDeclaration && nav.typeReference?.typeElement is KtNullableType) return true
            val uTarget = target.toUElement()
            if (uTarget is UVariable) {
                if (hasNullableAnnotation(context, uTarget.javaPsi as? PsiModifierListOwner)) return true
                if ((uTarget.sourcePsi as? KtCallableDeclaration)?.typeReference?.typeElement is KtNullableType) return true
                val init = uTarget.uastInitializer
                if (init != null) {
                    val canon = canonicalTarget(target)
                    if (visited.add(canon)) {
                        try {
                            if (isNullableExpression(context, init, visited)) return true
                        } finally {
                            visited.remove(canon)
                        }
                    }
                }
            }
            return false
        }
        if (unwrapped is UCallExpression) {
            val resolved = unwrapped.resolve() ?: return false
            if (hasNullableAnnotation(context, resolved)) return true
            if ((resolved.navigationElement as? KtCallableDeclaration)?.typeReference?.typeElement is KtNullableType) {
                return true
            }
        }
        return false
    }

    private fun hasNullableAnnotation(context: JavaContext, owner: PsiModifierListOwner?): Boolean {
        if (owner == null) return false
        if (owner.annotations.any { it.qualifiedName?.endsWith(".Nullable") == true }) return true
        return context.evaluator.getAnnotations(owner, inHierarchy = false)
            .any { it.qualifiedName?.endsWith(".Nullable") == true }
    }

    private fun classifyContextType(
        context: JavaContext,
        type: PsiType?,
        targets: Set<PsiElement>,
    ): JobElement? {
        if (type == null || isKnownNonJobContextType(context, type)) return null
        return if (isJobOrContextType(context, type)) JobElement.Unbound(targets) else null
    }

    private fun isKnownNonJobContextType(context: JavaContext, type: PsiType): Boolean {
        val psiClass = (type as? PsiClassType)?.resolve() ?: return false
        if (psiClass.qualifiedName == EMPTY_COROUTINE_CONTEXT_FQN) return true
        return KNOWN_NON_JOB_CONTEXT_TYPES.any { context.evaluator.inheritsFrom(psiClass, it, false) }
    }

    private fun isJobOrContextType(context: JavaContext, type: PsiType): Boolean {
        val psiClass = (type as? PsiClassType)?.resolve() ?: return false
        return context.evaluator.inheritsFrom(psiClass, JOB_FQN, false) ||
            context.evaluator.inheritsFrom(psiClass, COROUTINE_CONTEXT_FQN, false)
    }

    private fun hasPairedCancelInOwner(
        context: JavaContext,
        call: UCallExpression,
        jobVarsInContext: Set<PsiElement>,
    ): Boolean {
        val ownerTarget = findOwnerVariable(call)
        val targets = HashSet<PsiElement>(jobVarsInContext)
        if (ownerTarget != null) targets += canonicalTarget(ownerTarget)
        if (targets.isEmpty()) return false

        val searchRoot: UElement = when (ownerTarget?.toUElement()) {
            is ULocalVariable -> call.getParentOfType<UMethod>(strict = true)
                ?: call.getParentOfType<UClass>(strict = true)
                ?: return false
            else -> call.getParentOfType<UClass>(strict = true) ?: return false
        }

        // Collect local aliases that directly hold one of the target scopes/jobs (e.g., `val ended = session.also { ... }`),
        // never child jobs created from it like `val deferred = stepScope.async { ... }`.
        val aliases = HashSet<PsiElement>(targets)
        var added: Boolean
        do {
            added = false
            searchRoot.accept(object : AbstractUastVisitor() {
                override fun visitLocalVariable(node: ULocalVariable): Boolean {
                    val psi = node.javaPsi ?: return false
                    val canon = canonicalTarget(psi)
                    if (canon in aliases) return false
                    val init = node.uastInitializer ?: return false
                    if (isDirectAliasOf(init, aliases)) {
                        aliases += canon
                        added = true
                    }
                    return false
                }
            })
        } while (added)

        var foundCancel = false
        searchRoot.accept(object : AbstractUastVisitor() {
            override fun visitCallExpression(node: UCallExpression): Boolean {
                if (foundCancel) return true
                if (node.methodName != "cancel") return false
                val targetExpr = cancelTargetExpression(node) ?: return false
                if (resolvesToAny(targetExpr, aliases)) {
                    foundCancel = true
                    return true
                }
                return false
            }
        })
        return foundCancel
    }

    private fun findOwnerVariable(call: UCallExpression): PsiElement? {
        var current: UElement = call
        var parent: UElement? = call.uastParent
        while (parent != null) {
            when (parent) {
                is UParenthesizedExpression -> {
                    current = parent
                    parent = parent.uastParent
                }
                is UQualifiedReferenceExpression -> {
                    if (sameUast(parent.selector.skipParenthesizedExprDown(), current)) {
                        current = parent
                        parent = parent.uastParent
                    } else {
                        val sel = parent.selector.skipParenthesizedExprDown() as? UCallExpression
                        if (sameUast(parent.receiver.skipParenthesizedExprDown(), current) && sel?.methodName in SCOPE_PASSTHROUGH_FUNCTIONS) {
                            current = parent
                            parent = parent.uastParent
                        } else {
                            return null
                        }
                    }
                }
                is UCallExpression -> {
                    if (parent.methodName in SCOPE_PASSTHROUGH_FUNCTIONS && sameUast(parent.receiver?.skipParenthesizedExprDown(), current)) {
                        current = parent
                        parent = parent.uastParent
                    } else {
                        return null
                    }
                }
                is UVariable -> return parent.javaPsi
                is UBinaryExpression -> {
                    if (parent.operator == UastBinaryOperator.ASSIGN && sameUast(parent.rightOperand.skipParenthesizedExprDown(), current)) {
                        return (parent.leftOperand.skipParenthesizedExprDown() as? UReferenceExpression)?.resolve()
                    }
                    // Handle elvis `session ?: CoroutineScope(...)` assigned to a variable/field.
                    if (parent.operator.text == "?:" || parent.operator == UastBinaryOperator.OTHER) {
                        current = parent
                        parent = parent.uastParent
                    } else {
                        return null
                    }
                }
                else -> return null
            }
        }
        return null
    }

    private fun cancelTargetExpression(call: UCallExpression): UExpression? {
        val receiver = call.receiver?.skipParenthesizedExprDown()
        if (receiver != null) return receiver
        // Kotlin extension functions (`CoroutineScope.cancel()`) sometimes expose the receiver as arg 0 in UAST.
        return call.valueArguments.firstOrNull()?.let(::unwrapArg)
    }

    private fun resolvesToAny(expr: UExpression, targets: Set<PsiElement>): Boolean {
        val unwrapped = expr.skipParenthesizedExprDown()
        if (unwrapped is UReferenceExpression) {
            val resolved = unwrapped.resolve() ?: return false
            if (canonicalTarget(resolved) in targets) return true
        }
        if (unwrapped is UQualifiedReferenceExpression) {
            val sel = unwrapped.selector.skipParenthesizedExprDown()
            if (sel is UReferenceExpression) {
                val resolved = sel.resolve()
                if (resolved != null && canonicalTarget(resolved) in targets) return true
            }
        }
        return false
    }

    private fun isDirectAliasOf(expr: UExpression, targets: Set<PsiElement>): Boolean {
        val unwrapped = expr.skipParenthesizedExprDown()
        if (resolvesToAny(unwrapped, targets)) return true
        return when (unwrapped) {
            is UQualifiedReferenceExpression -> {
                val sel = unwrapped.selector.skipParenthesizedExprDown() as? UCallExpression
                sel != null && sel.methodName in SCOPE_PASSTHROUGH_FUNCTIONS && isDirectAliasOf(unwrapped.receiver, targets)
            }
            is UCallExpression -> when {
                unwrapped.methodName in SCOPE_PASSTHROUGH_FUNCTIONS && unwrapped.receiver != null ->
                    isDirectAliasOf(unwrapped.receiver!!, targets)
                unwrapped.methodName == "synchronized" -> {
                    val lambda = unwrapped.valueArguments.lastOrNull()?.let(::unwrapArg) as? ULambdaExpression
                    val last = (lambda?.body as? UBlockExpression)?.expressions?.lastOrNull()
                    val returned = (last as? UReturnExpression)?.returnExpression ?: last
                    returned != null && isDirectAliasOf(returned, targets)
                }
                else -> false
            }
            is UBinaryExpression -> unwrapped.operator.text == "?:" && isDirectAliasOf(unwrapped.leftOperand, targets)
            else -> false
        }
    }

    private fun checkUnstructuredHold(context: JavaContext, node: UCallExpression) {
        val resolved = node.resolve() ?: return
        val returnType = (resolved.returnType as? PsiClassType)?.resolve()?.qualifiedName
        if (returnType == HOLD_FQN && isDiscardedResult(node)) {
            context.report(
                UNSTRUCTURED_HOLD_ISSUE,
                node,
                context.getLocation(node),
                "Hold acquired but discarded without closing or handing to scope.launchHeld(hold) or hold.use { ... }. " +
                    "Bind the Hold to launchHeld or AutoCloseable.use so it cannot leak.",
            )
            return
        }

        if (node.methodName != "close" && node.methodName != "use") return
        val receiver = (
            node.receiver?.skipParenthesizedExprDown()
                ?: if (node.methodName == "use") node.valueArguments.firstOrNull()?.let(::unwrapArg) else null
            ) ?: return
        val receiverType = (receiver.getExpressionType() as? PsiClassType)?.resolve()?.qualifiedName
        if (receiverType != HOLD_FQN) return

        val enclosingLaunchLambda = findEnclosingRawLaunchLambda(context, node) ?: return
        if (isLocallyConstructedHold(receiver, enclosingLaunchLambda, HashSet())) return

        context.report(
            UNSTRUCTURED_HOLD_ISSUE,
            node,
            context.getLocation(node),
            "Releasing Hold inside a launch/async body leaks the hold if the coroutine is cancelled before it starts. " +
                "Pass the Hold to scope.launchHeld(hold) { ... } instead.",
        )
    }

    private fun isLocallyConstructedHold(
        expr: UExpression,
        enclosingLaunchLambda: ULambdaExpression,
        visited: MutableSet<PsiElement>,
    ): Boolean {
        val unwrapped = expr.skipParenthesizedExprDown()
        if (isDirectHoldFactoryExpr(unwrapped)) return true
        if (unwrapped is UReferenceExpression) {
            val target = unwrapped.resolve() ?: return false
            val canon = canonicalTarget(target)
            if (!isDeclaredInside(canon, enclosingLaunchLambda)) return false
            if (!visited.add(canon)) return false
            try {
                val local = (target.toUElement() ?: canon.toUElement()) as? ULocalVariable ?: return false
                val ktProp = local.sourcePsi as? KtProperty
                val immutable = if (ktProp != null) !ktProp.isVar else local.isFinal
                if (!immutable) return false
                val init = local.uastInitializer ?: return false
                return isLocallyConstructedHold(init, enclosingLaunchLambda, visited)
            } finally {
                visited.remove(canon)
            }
        }
        return false
    }

    private fun isDirectHoldFactoryExpr(expr: UExpression): Boolean {
        val unwrapped = expr.skipParenthesizedExprDown()
        return when (unwrapped) {
            is UCallExpression -> {
                val resolved = unwrapped.resolve() ?: return false
                resolved.name == "once" && isHoldOwnerClass(resolved.containingClass)
            }
            is UQualifiedReferenceExpression -> {
                when (val sel = unwrapped.selector.skipParenthesizedExprDown()) {
                    is UCallExpression -> isDirectHoldFactoryExpr(sel)
                    is UReferenceExpression -> isHoldNoOpRef(sel)
                    else -> false
                }
            }
            is UReferenceExpression -> isHoldNoOpRef(unwrapped)
            else -> false
        }
    }

    private fun isHoldNoOpRef(ref: UReferenceExpression): Boolean {
        val resolved = ref.resolve() ?: return false
        val (name, owner) = when (resolved) {
            is PsiField -> resolved.name to resolved.containingClass
            is PsiMethod -> resolved.name to resolved.containingClass
            else -> return false
        }
        return (name == "NoOp" || name == "getNoOp") && isHoldOwnerClass(owner)
    }

    private fun isHoldOwnerClass(psiClass: PsiClass?): Boolean {
        val fqn = psiClass?.qualifiedName ?: return false
        return fqn == HOLD_FQN || fqn == "$HOLD_FQN.Companion"
    }

    private fun isDiscardedResult(call: UCallExpression): Boolean {
        var expr: UElement = call
        var parent: UElement? = call.uastParent
        while (parent is UParenthesizedExpression || parent is UQualifiedReferenceExpression) {
            if (parent is UQualifiedReferenceExpression && !sameUast(parent.selector.skipParenthesizedExprDown(), expr)) {
                return false
            }
            expr = parent
            parent = parent.uastParent
        }
        if (parent is UReturnExpression) {
            val jumpTarget = parent.jumpTarget
            if (jumpTarget is ULambdaExpression) {
                return isUnitReturningLambda(jumpTarget)
            }
            val returnParent = parent.uastParent
            if (returnParent is UBlockExpression && returnParent.uastParent is ULambdaExpression) {
                return isUnitReturningLambda(returnParent.uastParent as ULambdaExpression)
            }
            return false
        }
        if (parent is ULambdaExpression) {
            return isUnitReturningLambda(parent)
        }
        val block = parent as? UBlockExpression ?: return false
        val isLastInBlock = block.expressions.lastOrNull()?.let { sameUast(it, expr) } == true
        if (!isLastInBlock) return true
        // Last expression of a block might be an implicit return value of a non-Unit lambda or method.
        val blockParent = block.uastParent
        return when (blockParent) {
            is UMethod -> blockParent.returnType?.canonicalText in UNIT_RETURN_TYPES
            is ULambdaExpression -> isUnitReturningLambda(blockParent)
            else -> true
        }
    }

    private fun isUnitReturningLambda(lambda: ULambdaExpression): Boolean {
        val type = (lambda.functionalInterfaceType ?: lambda.getExpressionType()) as? PsiClassType ?: return false
        val resolved = type.resolve() ?: return false
        val fqn = resolved.qualifiedName.orEmpty()
        if (fqn.startsWith("kotlin.jvm.functions.Function") || fqn.startsWith("kotlin.coroutines.SuspendFunction")) {
            val params = type.parameters
            val last = params.lastOrNull() ?: return false
            if (isUnitType(last)) return true
            // Suspend lambdas lower to FunctionN<..., ? super Continuation<? super R>, Object>.
            if (params.size >= 2) {
                val contRaw = params[params.size - 2]
                val continuation = ((contRaw as? PsiWildcardType)?.bound ?: contRaw) as? PsiClassType
                if (continuation?.resolve()?.qualifiedName == "kotlin.coroutines.Continuation") {
                    val contArg = continuation.parameters.singleOrNull()
                    if (contArg != null && isUnitType(contArg)) return true
                }
            }
            return false
        }
        val sam = resolved.methods.singleOrNull { it.hasModifierProperty(PsiModifier.ABSTRACT) }
        return sam?.returnType?.let(::isUnitType) == true
    }

    private fun isUnitType(type: PsiType): Boolean {
        val unwrapped = (type as? PsiWildcardType)?.bound ?: type
        return unwrapped.canonicalText in UNIT_RETURN_TYPES
    }

    private fun findEnclosingRawLaunchLambda(context: JavaContext, node: UElement): ULambdaExpression? {
        var current: UElement? = node.uastParent
        while (current != null && current !is UMethod && current !is UClass) {
            if (current is ULambdaExpression) {
                val call = enclosingCall(current)
                if (call != null && isRawLaunchOrAsync(context, call)) {
                    return current
                }
            }
            current = current.uastParent
        }
        return null
    }

    private fun enclosingCall(lambda: ULambdaExpression): UCallExpression? {
        var parent: UElement? = lambda.uastParent
        while (parent is UParenthesizedExpression || parent is UNamedExpression) {
            parent = parent.uastParent
        }
        return parent as? UCallExpression
    }

    private fun isRawLaunchOrAsync(context: JavaContext, call: UCallExpression): Boolean {
        val resolved = call.resolve() ?: return false
        val pkg = context.evaluator.getPackage(resolved)?.qualifiedName.orEmpty()
        return pkg == COROUTINES_PKG && (resolved.name == "launch" || resolved.name == "async")
    }

    private fun isDeclaredInside(target: PsiElement, container: UElement): Boolean {
        var curU: UElement? = target.toUElement()
        while (curU != null) {
            if (sameUast(curU, container)) return true
            curU = curU.uastParent
        }
        val containerPsi = container.sourcePsi ?: return false
        for (start in listOfNotNull(target.toUElement()?.sourcePsi, target.navigationElement, target)) {
            var cur: PsiElement? = start
            while (cur != null) {
                if (cur == containerPsi) return true
                cur = cur.parent
            }
        }
        return false
    }

    private fun canonicalTarget(element: PsiElement): PsiElement = element.navigationElement ?: element

    private fun unwrapArg(arg: UExpression): UExpression {
        var expr = arg.skipParenthesizedExprDown()
        while (expr is UNamedExpression) {
            expr = expr.expression.skipParenthesizedExprDown()
        }
        return expr
    }

    private fun sameUast(a: UElement?, b: UElement?): Boolean {
        if (a == null || b == null) return false
        if (a === b) return true
        val aPsi = a.sourcePsi
        val bPsi = b.sourcePsi
        return aPsi != null && aPsi == bPsi
    }

    companion object {
        private const val COROUTINES_PKG = "kotlinx.coroutines"
        private const val COROUTINE_CONTEXT_FQN = "kotlin.coroutines.CoroutineContext"
        private const val EMPTY_COROUTINE_CONTEXT_FQN = "kotlin.coroutines.EmptyCoroutineContext"
        private const val GLOBAL_SCOPE_FQN = "kotlinx.coroutines.GlobalScope"
        private const val JOB_FQN = "kotlinx.coroutines.Job"
        private const val HOLD_FQN = "dev.parthd.android.Hold"
        private val KNOWN_NON_JOB_CONTEXT_TYPES = listOf(
            "kotlinx.coroutines.CoroutineDispatcher",
            "kotlin.coroutines.ContinuationInterceptor",
            "kotlinx.coroutines.CoroutineName",
            "kotlinx.coroutines.CoroutineExceptionHandler",
        )
        private val SCOPE_PASSTHROUGH_FUNCTIONS = setOf("also", "apply")
        private val UNIT_RETURN_TYPES = setOf("void", "kotlin.Unit", "Unit")

        val DETACHED_SCOPE_ISSUE: Issue = Issue.create(
            id = "DetachedCoroutineScope",
            briefDescription = "Detached CoroutineScope without parent Job or paired cancel()",
            explanation = "Creating a CoroutineScope without a parent Job and without a paired .cancel() in its owner (or using GlobalScope / uncancelled MainScope) " +
                "lets coroutines outlive the screen, session, or helper that started them and leak resources. " +
                "Bind child scopes with SupervisorJob(parentScope.coroutineContext[Job]), cancel owned root scopes in close()/onDestroy(), " +
                "or pass an existing owner scope instead of allocating a detached one.",
            category = Category.CORRECTNESS,
            priority = 8,
            severity = Severity.ERROR,
            implementation = Implementation(LifecycleScopeDetector::class.java, EnumSet.of(Scope.JAVA_FILE)),
        )

        val UNSTRUCTURED_HOLD_ISSUE: Issue = Issue.create(
            id = "UnstructuredHoldRelease",
            briefDescription = "Hold discarded or released inside a raw launch/async body",
            explanation = "Releasing a dev.parthd.android.Hold inside a launch or async body (even in a finally block) leaks the hold whenever the coroutine is cancelled " +
                "before its body begins executing. Discarding a Hold return value leaks it immediately. " +
                "Pass the Hold to scope.launchHeld(hold) { ... } or scope it synchronously with hold.use { ... }.",
            category = Category.CORRECTNESS,
            priority = 8,
            severity = Severity.ERROR,
            implementation = Implementation(LifecycleScopeDetector::class.java, EnumSet.of(Scope.JAVA_FILE)),
        )
    }
}
