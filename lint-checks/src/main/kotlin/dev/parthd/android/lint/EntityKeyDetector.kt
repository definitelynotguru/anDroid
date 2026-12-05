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
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiType
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.uast.UBlockExpression
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UExpression
import org.jetbrains.uast.UExpressionList
import org.jetbrains.uast.UFile
import org.jetbrains.uast.ULambdaExpression
import org.jetbrains.uast.ULocalVariable
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.UNamedExpression
import org.jetbrains.uast.UParameter
import org.jetbrains.uast.UQualifiedReferenceExpression
import org.jetbrains.uast.UReferenceExpression
import org.jetbrains.uast.UReturnExpression
import org.jetbrains.uast.getContainingUFile
import org.jetbrains.uast.getParentOfType
import org.jetbrains.uast.skipParenthesizedExprDown
import org.jetbrains.uast.toUElement
import org.jetbrains.uast.visitor.AbstractUastVisitor

class EntityKeyDetector : Detector(), SourceCodeScanner {

    override fun getApplicableUastTypes(): List<Class<out UElement>> = listOf(UMethod::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler = object : UElementHandler() {
        override fun visitMethod(node: UMethod) {
            checkComposable(context, node)
        }
    }

    private enum class StateCallKind {
        REMEMBER_SAVEABLE,
        REMEMBER_MUTABLE,
        REMEMBER_HELPER,
    }

    private data class EntityScope(
        val rootName: String,
        val paramIndex: Int?,
        val requiredParts: List<String>,
        val declarationOffset: Int,
        val scopeBlock: UBlockExpression?,
    )

    private fun checkComposable(context: JavaContext, method: UMethod) {
        if (!isComposable(method)) return
        val body = method.uastBody ?: return
        val scopes = parameterScopes(method) + localScopes(body)
        if (scopes.isEmpty()) return

        val privateSatisfied = HashMap<EntityScope, Boolean>()
        val isPrivate = context.evaluator.isPrivate(method)

        body.accept(object : AbstractUastVisitor() {
            override fun visitCallExpression(node: UCallExpression): Boolean {
                val kind = classifyStateCall(context, node) ?: return false
                val callOffset = node.sourcePsi?.textOffset ?: Int.MAX_VALUE
                val active = scopes.filter { scope ->
                    scope.scopeBlock == null || (isDescendantOf(node, scope.scopeBlock) && callOffset > scope.declarationOffset)
                }
                if (active.isEmpty()) return false

                val enclosingKeys = collectEnclosingKeyArgs(context, node, method)
                val unsatisfied = active.filter { scope ->
                    if (isSatisfiedByKeys(scope.rootName, scope.requiredParts, enclosingKeys)) return@filter false
                    if (isPrivate && scope.paramIndex != null) {
                        val keyedByCallers = privateSatisfied.getOrPut(scope) {
                            allPrivateCallSitesKeyed(context, method, scope.paramIndex, scope.rootName, scope.requiredParts, HashSet())
                        }
                        if (keyedByCallers) return@filter false
                    }
                    true
                }
                if (unsatisfied.isEmpty()) return false

                val missingParts = unsatisfied.flatMap { it.requiredParts }.distinct()
                val keyExpr = missingParts.joinToString(", ")
                val positionalArgs = collectPositionalInputArgs(node)
                val passedAsPositionalInput = unsatisfied.all { scope ->
                    isSatisfiedByKeys(scope.rootName, scope.requiredParts, positionalArgs)
                }
                val message = formatMessage(kind, node.methodName.orEmpty(), keyExpr, passedAsPositionalInput)
                context.report(ISSUE, node, context.getLocation(node), message)
                return false
            }
        })
    }

    private fun formatMessage(
        kind: StateCallKind,
        callName: String,
        keyExpr: String,
        passedAsPositionalInput: Boolean,
    ): String = when (kind) {
        StateCallKind.REMEMBER_SAVEABLE -> if (passedAsPositionalInput) {
            "rememberSaveable($keyExpr) only resets while composed; SaveableStateHolder and Activity restore ignore positional inputs and leak prior state. Wrap it in key($keyExpr) { ... } instead."
        } else {
            "rememberSaveable holds state while $keyExpr is in scope without key($keyExpr). Wrap it in key($keyExpr) { ... } so switching or restoring another entity starts fresh."
        }
        StateCallKind.REMEMBER_MUTABLE -> if (passedAsPositionalInput) {
            "remember($keyExpr) resets only this variable and leaves sibling or child composable state behind on entity switch. Wrap the entity body in key($keyExpr) { ... } instead."
        } else {
            "remember holds mutable state while $keyExpr is in scope without key($keyExpr). Wrap it in key($keyExpr) { ... } so switching entities resets this state and its children."
        }
        StateCallKind.REMEMBER_HELPER ->
            "$callName holds state while $keyExpr is in scope without key($keyExpr). Wrap it in key($keyExpr) { ... } so switching or restoring another entity starts fresh."
    }

    private fun isComposable(method: UMethod): Boolean =
        method.uAnnotations.any { it.qualifiedName == COMPOSABLE_FQN }

    private fun parameterScopes(method: UMethod): List<EntityScope> {
        val params = method.uastParameters
        val hasEntityContextParam = params.any { paramMentionsEntityType(it.type) }
        val result = ArrayList<EntityScope>()
        for ((index, param) in params.withIndex()) {
            val scope = parameterScope(param, index, hasEntityContextParam)
            if (scope != null) result += scope
        }
        return result
    }

    private fun parameterScope(param: UParameter, index: Int, hasEntityContextParam: Boolean): EntityScope? {
        val name = param.name
        val type = param.type
        if (isIgnoredParameterType(type)) return null

        if (name in DIRECT_ENTITY_ID_NAMES) {
            return EntityScope(name, index, listOf(name), -1, null)
        }
        if (name == "id" && isStringType(type) && hasEntityContextParam) {
            return EntityScope(name, index, listOf(name), -1, null)
        }

        if (isNullableParam(param)) return null
        val psiClass = (type as? PsiClassType)?.resolve() ?: return null
        val qname = psiClass.qualifiedName ?: return null
        if (!qname.startsWith(DOMAIN_PACKAGE_PREFIX)) return null

        val parts = entityKeyPartsForClass(name, psiClass)
        if (parts.isEmpty()) return null
        return EntityScope(name, index, parts, -1, null)
    }

    private fun entityKeyPartsForClass(rootName: String, psiClass: PsiClass): List<String> {
        val hasMachineId = hasReadableProperty(psiClass, "machineId")
        val hasSessionId = hasReadableProperty(psiClass, "sessionId")
        if (hasMachineId && hasSessionId) {
            return listOf("$rootName.machineId", "$rootName.sessionId")
        }
        if (hasReadableProperty(psiClass, "requestId")) {
            return listOf("$rootName.requestId")
        }
        for (prop in listOf("machineId", "sessionId", "orchestratorId")) {
            if (hasReadableProperty(psiClass, prop)) {
                return listOf("$rootName.$prop")
            }
        }
        val simpleName = psiClass.name
        if ((simpleName == "Machine" || simpleName == "Workstream") && hasReadableProperty(psiClass, "id")) {
            return listOf("$rootName.id")
        }
        val machineGetter = findReadableGetter(psiClass, "machine")
        val machineClass = (machineGetter?.returnType as? PsiClassType)?.resolve()
        if (machineClass?.name == "Machine" && machineClass.qualifiedName?.startsWith(DOMAIN_PACKAGE_PREFIX) == true && hasReadableProperty(machineClass, "id")) {
            return listOf("$rootName.machine.id")
        }
        return emptyList()
    }

    private fun hasReadableProperty(psiClass: PsiClass, propertyName: String): Boolean =
        findReadableGetter(psiClass, propertyName) != null

    private fun findReadableGetter(psiClass: PsiClass, propertyName: String): PsiMethod? {
        val getter = "get${propertyName.replaceFirstChar(Char::uppercase)}"
        return psiClass.allMethods.firstOrNull { method ->
            (method.name == getter || method.name.startsWith("$getter$")) &&
                method.parameterList.isEmpty &&
                !method.hasModifierProperty(PsiModifier.PRIVATE) &&
                !method.hasModifierProperty(PsiModifier.STATIC)
        }
    }

    private fun localScopes(body: UExpression): List<EntityScope> {
        val scopes = ArrayList<EntityScope>()
        body.accept(object : AbstractUastVisitor() {
            override fun visitLocalVariable(node: ULocalVariable): Boolean {
                val name = node.name
                if (name !in DIRECT_ENTITY_ID_NAMES) return false
                if (!isReadOnlyLocal(node)) return false
                if (isIgnoredParameterType(node.type)) return false
                val block = node.getParentOfType<UBlockExpression>(strict = true) ?: return false
                val offset = node.sourcePsi?.textOffset ?: return false
                scopes += EntityScope(name, null, listOf(name), offset, block)
                return false
            }

            override fun visitMethod(node: UMethod): Boolean = true
        })
        return scopes
    }

    private fun classifyStateCall(context: JavaContext, call: UCallExpression): StateCallKind? {
        val name = call.methodName ?: return null
        val resolved = call.resolve() ?: return null
        val pkg = context.evaluator.getPackage(resolved)?.qualifiedName ?: return null
        return when {
            name == "rememberSaveable" && pkg == COMPOSE_SAVEABLE_PKG -> StateCallKind.REMEMBER_SAVEABLE
            name == "remember" && pkg == COMPOSE_RUNTIME_PKG && createsMutableUiState(call) -> StateCallKind.REMEMBER_MUTABLE
            name == "rememberTextFieldState" && pkg == COMPOSE_TEXT_INPUT_PKG -> StateCallKind.REMEMBER_HELPER
            name == "rememberLazyListState" && pkg == COMPOSE_LAZY_PKG -> StateCallKind.REMEMBER_HELPER
            name == "rememberScrollState" && pkg == COMPOSE_FOUNDATION_PKG -> StateCallKind.REMEMBER_HELPER
            else -> null
        }
    }

    private fun createsMutableUiState(call: UCallExpression): Boolean {
        val lambda = call.valueArguments.firstNotNullOfOrNull { arg ->
            val expr = if (arg is UNamedExpression) arg.expression else arg
            expr.skipParenthesizedExprDown() as? ULambdaExpression
        } ?: return false
        return expressionCreatesMutableState(lambda.body)
    }

    private fun expressionCreatesMutableState(expr: UExpression): Boolean {
        val unwrapped = expr.skipParenthesizedExprDown()
        return when (unwrapped) {
            is UBlockExpression -> {
                val last = unwrapped.expressions.lastOrNull() ?: return false
                expressionCreatesMutableState(last)
            }
            is UReturnExpression -> unwrapped.returnExpression?.let(::expressionCreatesMutableState) == true
            is UQualifiedReferenceExpression -> expressionCreatesMutableState(unwrapped.selector)
            is UCallExpression -> unwrapped.methodName in MUTABLE_STATE_CONSTRUCTORS
            else -> false
        }
    }

    private fun collectEnclosingKeyArgs(context: JavaContext, element: UElement, boundary: UMethod): Set<String> {
        val args = HashSet<String>()
        var current: UElement? = element.uastParent
        while (current != null && current !== boundary) {
            if (current is UCallExpression && isComposeKeyCall(context, current)) {
                addKeyArgs(current, args)
            }
            current = current.uastParent
        }
        return args
    }

    private fun isComposeKeyCall(context: JavaContext, call: UCallExpression): Boolean {
        if (call.methodName != "key") return false
        val resolved = call.resolve() ?: return false
        return context.evaluator.getPackage(resolved)?.qualifiedName == COMPOSE_RUNTIME_PKG
    }

    private fun addKeyArgs(call: UCallExpression, out: MutableSet<String>) {
        for (arg in call.valueArguments) {
            val expr = if (arg is UNamedExpression) arg.expression else arg
            if (expr.skipParenthesizedExprDown() is ULambdaExpression) continue
            addArgExpressions(expr, out)
        }
    }

    private fun collectPositionalInputArgs(call: UCallExpression): Set<String> {
        val args = HashSet<String>()
        for (arg in call.valueArguments) {
            val expr = if (arg is UNamedExpression) {
                if (arg.name in NON_INPUT_PARAM_NAMES) continue
                arg.expression
            } else {
                arg
            }
            if (expr.skipParenthesizedExprDown() is ULambdaExpression) continue
            addArgExpressions(expr, args)
        }
        return args
    }

    private fun addArgExpressions(expr: UExpression, out: MutableSet<String>) {
        val unwrapped = expr.skipParenthesizedExprDown()
        if (unwrapped is UExpressionList) {
            for (child in unwrapped.expressions) addArgExpressions(child, out)
            return
        }
        val text = normalizeExpr(unwrapped.sourcePsi?.text)
        if (text.isNotEmpty()) out += text
        val resolved = (unwrapped as? UReferenceExpression)?.resolve()?.toUElement()
        if (resolved is ULocalVariable && isReadOnlyLocal(resolved)) {
            val initText = normalizeExpr(resolved.uastInitializer?.sourcePsi?.text)
            if (initText.isNotEmpty()) out += initText
        }
    }

    private fun isSatisfiedByKeys(rootName: String, requiredParts: List<String>, keys: Set<String>): Boolean {
        if (keys.isEmpty()) return false
        if (rootName in keys) return true
        return requiredParts.all { it in keys }
    }

    private fun allPrivateCallSitesKeyed(
        context: JavaContext,
        target: UMethod,
        paramIndex: Int,
        rootName: String,
        requiredParts: List<String>,
        visited: MutableSet<PsiMethod>,
    ): Boolean {
        val targetPsi = target.javaPsi
        if (!visited.add(targetPsi)) return false
        try {
            val file: UFile = target.getContainingUFile() ?: return false
            val callSites = ArrayList<UCallExpression>()
            file.accept(object : AbstractUastVisitor() {
                override fun visitCallExpression(node: UCallExpression): Boolean {
                    if (node.methodName == target.name && node.resolve()?.isEquivalentTo(targetPsi) == true) {
                        callSites += node
                    }
                    return false
                }
            })
            if (callSites.isEmpty()) return false

            for (site in callSites) {
                val caller = site.getParentOfType<UMethod>(strict = true) ?: return false
                val argExpr = site.getArgumentForParameter(paramIndex) ?: return false
                val argText = normalizeExpr(argExpr.sourcePsi?.text)
                if (argText.isEmpty()) return false

                val mappedParts = requiredParts.map { part ->
                    if (part == rootName) argText else argText + part.removePrefix(rootName)
                }
                val enclosingKeys = collectEnclosingKeyArgs(context, site, caller)
                if (isSatisfiedByKeys(argText, mappedParts, enclosingKeys)) continue

                if (context.evaluator.isPrivate(caller)) {
                    val callerParamIndex = caller.uastParameters.indexOfFirst { it.name == argText }
                    if (callerParamIndex >= 0 && allPrivateCallSitesKeyed(context, caller, callerParamIndex, argText, mappedParts, visited)) {
                        continue
                    }
                }
                return false
            }
            return true
        } finally {
            visited.remove(targetPsi)
        }
    }

    private fun isDescendantOf(element: UElement, ancestor: UElement): Boolean {
        var current: UElement? = element
        while (current != null) {
            if (current === ancestor) return true
            current = current.uastParent
        }
        return false
    }

    private fun isIgnoredParameterType(type: PsiType): Boolean {
        val canonical = type.canonicalText
        if (canonical.startsWith("kotlin.jvm.functions.Function") || canonical.startsWith("kotlin.Function")) return true
        val psiClass = (type as? PsiClassType)?.resolve() ?: return false
        val qname = psiClass.qualifiedName ?: return false
        return qname in IGNORED_PARAM_TYPES
    }

    private fun isNullableParam(param: UParameter): Boolean {
        val ktParam = param.sourcePsi as? KtParameter
        if (ktParam != null) return ktParam.typeReference?.typeElement is KtNullableType
        return param.uAnnotations.any { it.qualifiedName?.endsWith(".Nullable") == true }
    }

    private fun isStringType(type: PsiType): Boolean {
        val qname = (type as? PsiClassType)?.resolve()?.qualifiedName
        return qname == "java.lang.String" || qname == "kotlin.String" || type.canonicalText.endsWith("String")
    }

    private fun isReadOnlyLocal(variable: ULocalVariable): Boolean {
        val ktProp = variable.sourcePsi as? KtProperty
        return if (ktProp != null) !ktProp.isVar else variable.isFinal
    }

    private fun paramMentionsEntityType(type: PsiType): Boolean =
        type.canonicalText.split(NON_IDENT).any { it in ENTITY_TYPE_HINTS }

    private fun normalizeExpr(raw: String?): String =
        raw.orEmpty().replace(WHITESPACE, "").replace("?.", ".").replace("!!", "")

    companion object {
        private const val COMPOSABLE_FQN = "androidx.compose.runtime.Composable"
        private const val COMPOSE_RUNTIME_PKG = "androidx.compose.runtime"
        private const val COMPOSE_SAVEABLE_PKG = "androidx.compose.runtime.saveable"
        private const val COMPOSE_FOUNDATION_PKG = "androidx.compose.foundation"
        private const val COMPOSE_TEXT_INPUT_PKG = "androidx.compose.foundation.text.input"
        private const val COMPOSE_LAZY_PKG = "androidx.compose.foundation.lazy"
        private const val DOMAIN_PACKAGE_PREFIX = "dev.parthd."
        private val WHITESPACE = Regex("\\s+")
        private val NON_IDENT = Regex("[^A-Za-z0-9_]+")

        private val DIRECT_ENTITY_ID_NAMES = setOf(
            "machineId",
            "sessionId",
            "requestId",
            "orchestratorId",
        )

        private val NON_INPUT_PARAM_NAMES = setOf(
            "saver",
            "stateSaver",
            "key",
            "init",
            "calculation",
        )

        private val ENTITY_TYPE_HINTS = setOf(
            "Workstream",
            "Machine",
            "MachineUi",
            "Session",
            "SessionSummary",
            "AskUserRequest",
            "PermissionRequest",
            "PendingRequest",
            "MissionRow",
            "MissionSnapshot",
            "ChatController",
        )

        private val MUTABLE_STATE_CONSTRUCTORS = setOf(
            "mutableStateOf",
            "mutableIntStateOf",
            "mutableLongStateOf",
            "mutableFloatStateOf",
            "mutableDoubleStateOf",
            "mutableStateListOf",
            "mutableStateMapOf",
            "TextFieldState",
            "LazyListState",
            "ScrollState",
            "PagerState",
        )

        private val IGNORED_PARAM_TYPES = setOf(
            "java.util.List",
            "java.util.Set",
            "java.util.Map",
            "java.util.Collection",
            "java.lang.Iterable",
            "kotlin.collections.List",
            "kotlin.collections.Set",
            "kotlin.collections.Map",
            "kotlin.collections.Collection",
            "kotlin.collections.Iterable",
            "kotlin.sequences.Sequence",
            "kotlinx.coroutines.flow.Flow",
            "kotlinx.coroutines.flow.StateFlow",
            "kotlinx.coroutines.flow.SharedFlow",
            "androidx.compose.ui.Modifier",
        )

        val ISSUE: Issue = Issue.create(
            id = "UnkeyedEntityState",
            briefDescription = "Compose state not keyed by entity identity",
            explanation = "Mutable Compose state (`rememberSaveable`, `remember`, `rememberTextFieldState`, `rememberLazyListState`, `rememberScrollState`) " +
                "declared while an entity identity (`machineId`, `sessionId`, `requestId`, `orchestratorId`, or an entity model carrying one) " +
                "is in scope leaks picks, answers, or drafts when the composable switches to another entity or restores from saved state. " +
                "Wrap the entity body in `key(<entityId>) { ... }` instead of relying on positional `rememberSaveable` inputs (which `SaveableStateHolder` " +
                "and Activity recreation ignore on restore) or single-variable `remember` keys (which leave child composables stale).",
            category = Category.CORRECTNESS,
            priority = 8,
            severity = Severity.ERROR,
            implementation = Implementation(EntityKeyDetector::class.java, Scope.JAVA_FILE_SCOPE),
        )
    }
}
