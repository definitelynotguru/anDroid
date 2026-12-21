package dev.parthd.android.lint

import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Context
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Incident
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Location
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiType
import java.util.EnumSet
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtModifierListOwner
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.uast.UBinaryExpression
import org.jetbrains.uast.UBlockExpression
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UExpression
import org.jetbrains.uast.UExpressionList
import org.jetbrains.uast.ULambdaExpression
import org.jetbrains.uast.ULiteralExpression
import org.jetbrains.uast.ULocalVariable
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.UNamedExpression
import org.jetbrains.uast.UParameter
import org.jetbrains.uast.UParenthesizedExpression
import org.jetbrains.uast.UQualifiedReferenceExpression
import org.jetbrains.uast.UReferenceExpression
import org.jetbrains.uast.UReturnExpression
import org.jetbrains.uast.USimpleNameReferenceExpression
import org.jetbrains.uast.UastBinaryOperator
import org.jetbrains.uast.getParentOfType
import org.jetbrains.uast.skipParenthesizedExprDown
import org.jetbrains.uast.toUElement
import org.jetbrains.uast.visitor.AbstractUastVisitor

class EntityKeyDetector : Detector(), SourceCodeScanner {

    private val methodsById = LinkedHashMap<String, ComposableMethod>()

    override fun beforeCheckEachProject(context: Context) {
        methodsById.clear()
    }

    override fun getApplicableUastTypes(): List<Class<out UElement>> = listOf(UMethod::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler = object : UElementHandler() {
        override fun visitMethod(node: UMethod) {
            recordComposable(context, node)
        }
    }

    override fun afterCheckEachProject(context: Context) {
        try {
            analyzeProject(context)
        } finally {
            methodsById.clear()
        }
    }

    private enum class StateCallKind {
        REMEMBER_SAVEABLE,
        REMEMBER_MUTABLE,
        REMEMBER_HELPER,
    }

    private data class ScopeKey(
        val rootName: String,
        val paramIndex: Int?,
        val requiredParts: List<String>,
    )

    private data class EntityScope(
        val key: ScopeKey,
        val declarationOffset: Int,
        val scopeBlock: UBlockExpression?,
    )

    private data class ProjectParam(
        val methodId: String,
        val paramIndex: Int,
    )

    private sealed interface LambdaHop {
        data object AlwaysInPlace : LambdaHop
        data class Project(val param: ProjectParam) : LambdaHop
        data object Escaping : LambdaHop
    }

    private data class KeyLayer(
        val keys: Set<String>,
        val requiredParams: Set<ProjectParam>,
    )

    private data class StateCallRecord(
        val kind: StateCallKind,
        val callName: String,
        val location: Location,
        val suppressed: Boolean,
        val activeScopes: List<ScopeKey>,
        val keyLayers: List<KeyLayer>,
        val positionalArgs: Set<String>,
    )

    private data class ChildCallRecord(
        val callerId: String,
        val calleeId: String,
        val calleeName: String,
        val location: Location,
        val suppressed: Boolean,
        val activeScopes: List<ScopeKey>,
        val keyLayers: List<KeyLayer>,
        val argTexts: List<String?>,
    )

    private data class ComposableMethod(
        val id: String,
        val name: String,
        val isPrivate: Boolean,
        val paramNames: List<String>,
        val inPlaceParamDeps: Map<Int, Set<ProjectParam>>,
        val stateCalls: List<StateCallRecord>,
        val childCalls: List<ChildCallRecord>,
    )

    private data class ReportKey(
        val filePath: String,
        val startOffset: Int,
        val keyExpr: String,
    )

    private data class PendingReport(
        val filePath: String,
        val startOffset: Int,
        val location: Location,
        val message: String,
    )

    private fun recordComposable(context: JavaContext, method: UMethod) {
        if (!isComposable(method)) return
        val body = method.uastBody ?: return
        val id = methodId(context, method.javaPsi) ?: return
        val scopes = parameterScopes(method) + localScopes(body)
        val stateCalls = ArrayList<StateCallRecord>()
        val childCalls = ArrayList<ChildCallRecord>()

        body.accept(object : AbstractUastVisitor() {
            override fun visitCallExpression(node: UCallExpression): Boolean {
                val kind = classifyStateCall(context, node)
                if (kind != null) {
                    val active = activeScopesAt(node, scopes)
                    val keyLayers = collectKeyLayers(context, node, method)
                    val suppressed = context.driver.isSuppressed(context, ISSUE, node)
                    stateCalls += StateCallRecord(
                        kind = kind,
                        callName = node.methodName.orEmpty(),
                        location = context.getLocation(node),
                        suppressed = suppressed,
                        activeScopes = active,
                        keyLayers = keyLayers,
                        positionalArgs = collectPositionalInputArgs(node),
                    )
                    return false
                }

                if (isComposeKeyCall(context, node)) return false
                val resolved = node.resolve() ?: return false
                if (!isProjectComposable(context, resolved)) return false
                val calleeId = methodId(context, resolved) ?: return false
                val paramCount = resolved.parameterList.parametersCount
                val argTexts = (0 until paramCount).map { idx ->
                    node.getArgumentForParameter(idx)?.let { normalizeExpr(it.sourcePsi?.text) }?.takeIf { it.isNotEmpty() }
                }
                childCalls += ChildCallRecord(
                    callerId = id,
                    calleeId = calleeId,
                    calleeName = node.methodName ?: resolved.name.substringBefore('-'),
                    location = context.getLocation(node),
                    suppressed = context.driver.isSuppressed(context, ISSUE, node),
                    activeScopes = activeScopesAt(node, scopes),
                    keyLayers = collectKeyLayers(context, node, method),
                    argTexts = argTexts,
                )
                return false
            }

            override fun visitMethod(node: UMethod): Boolean = node !== method
        })

        methodsById[id] = ComposableMethod(
            id = id,
            name = method.name.substringBefore('-'),
            isPrivate = isPrivateMethod(context, method),
            paramNames = method.uastParameters.map { it.name },
            inPlaceParamDeps = analyzeInPlaceParams(context, method, body),
            stateCalls = stateCalls,
            childCalls = childCalls,
        )
    }

    private fun analyzeProject(context: Context) {
        if (methodsById.isEmpty()) return

        val candidateDeps = methodsById.values.flatMap { m ->
            m.inPlaceParamDeps.entries.map { ProjectParam(m.id, it.key) to it.value }
        }.toMap()
        val inPlaceParams = HashSet(candidateDeps.keys)
        while (inPlaceParams.removeIf { p -> candidateDeps[p].orEmpty().any { it !in inPlaceParams } }) {}

        fun resolveKeys(layers: List<KeyLayer>): Set<String> =
            layers.filter { it.requiredParams.all { p -> p in inPlaceParams } }.flatMapTo(HashSet()) { it.keys }

        val incomingCalls = HashMap<String, MutableList<ChildCallRecord>>()
        for (method in methodsById.values) {
            for (call in method.childCalls) {
                if (call.calleeId in methodsById) {
                    incomingCalls.getOrPut(call.calleeId) { ArrayList() } += call
                }
            }
        }

        val reportedKeys = HashSet<ReportKey>()
        val pending = ArrayList<PendingReport>()

        fun addReport(location: Location, keyExpr: String, message: String) {
            val filePath = location.file.path
            val startOffset = location.start?.offset ?: -1
            if (reportedKeys.add(ReportKey(filePath, startOffset, keyExpr))) {
                pending += PendingReport(filePath, startOffset, location, message)
            }
        }

        fun allPrivateCallersSatisfy(
            methodId: String,
            paramIndex: Int,
            rootName: String,
            remainingParts: List<String>,
            visited: MutableSet<String>,
        ): Boolean {
            if (remainingParts.isEmpty()) return true
            if (!visited.add(methodId)) return false
            try {
                val callSites = incomingCalls[methodId].orEmpty()
                if (callSites.isEmpty()) return false
                for (site in callSites) {
                    val caller = methodsById[site.callerId] ?: return false
                    val argText = site.argTexts.getOrNull(paramIndex) ?: return false
                    val mappedParts = mapParts(rootName, remainingParts, argText)
                    val callerRoot = argText.substringBefore('.')
                    val stillRemaining = unsatisfiedParts(argText, callerRoot, mappedParts, resolveKeys(site.keyLayers))
                    if (stillRemaining.isEmpty()) continue

                    if (caller.isPrivate) {
                        val callerParamIndex = caller.paramNames.indexOf(callerRoot)
                        if (callerParamIndex >= 0 && allPrivateCallersSatisfy(caller.id, callerParamIndex, callerRoot, stillRemaining, visited)) {
                            continue
                        }
                    }
                    return false
                }
                return true
            } finally {
                visited.remove(methodId)
            }
        }

        fun unsatisfiedScopesAt(
            method: ComposableMethod,
            activeScopes: List<ScopeKey>,
            effectiveKeys: Set<String>,
        ): List<ScopeKey> = activeScopes.filter { scope ->
            val remaining = unsatisfiedParts(scope.rootName, scope.rootName, scope.requiredParts, effectiveKeys)
            if (remaining.isEmpty()) return@filter false
            if (method.isPrivate && scope.paramIndex != null) {
                if (allPrivateCallersSatisfy(method.id, scope.paramIndex, scope.rootName, remaining, HashSet())) {
                    return@filter false
                }
            }
            true
        }

        fun propagateEntitylessStateUpward(
            originMethod: ComposableMethod,
            stateCall: StateCallRecord,
            currentMethod: ComposableMethod,
            keysProvidedBelow: Set<String>,
            path: MutableSet<String>,
            seen: MutableSet<Pair<String, Set<String>>>,
        ) {
            if (!path.add(currentMethod.id)) return
            try {
                if (!seen.add(currentMethod.id to keysProvidedBelow)) return
                for (site in incomingCalls[currentMethod.id].orEmpty()) {
                    if (site.suppressed) continue
                    val caller = methodsById[site.callerId] ?: continue
                    val effectiveKeys = resolveKeys(site.keyLayers) + translateKeysForCaller(keysProvidedBelow, currentMethod.paramNames, site.argTexts)
                    if (site.activeScopes.isNotEmpty()) {
                        val unsatisfied = unsatisfiedScopesAt(caller, site.activeScopes, effectiveKeys)
                        if (unsatisfied.isNotEmpty()) {
                            val keyExpr = unsatisfied.flatMap { it.requiredParts }.distinct().joinToString(", ")
                            val originDetail = if (originMethod.id == currentMethod.id) {
                                stateCall.callName
                            } else {
                                "${stateCall.callName} in ${originMethod.name}"
                            }
                            val message = "${site.calleeName} holds state ($originDetail) while $keyExpr is in scope without key($keyExpr). " +
                                "Wrap it in key($keyExpr) { ... } so switching or restoring another entity starts fresh."
                            addReport(site.location, keyExpr, message)
                        }
                    } else {
                        propagateEntitylessStateUpward(originMethod, stateCall, caller, effectiveKeys, path, seen)
                    }
                }
            } finally {
                path.remove(currentMethod.id)
            }
        }

        for (method in methodsById.values) {
            for (st in method.stateCalls) {
                if (st.suppressed) continue
                val enclosingKeys = resolveKeys(st.keyLayers)
                if (st.activeScopes.isNotEmpty()) {
                    val unsatisfied = unsatisfiedScopesAt(method, st.activeScopes, enclosingKeys)
                    if (unsatisfied.isNotEmpty()) {
                        val keyExpr = unsatisfied.flatMap { it.requiredParts }.distinct().joinToString(", ")
                        val passedAsPositionalInput = unsatisfied.all { scope ->
                            unsatisfiedParts(scope.rootName, scope.rootName, scope.requiredParts, st.positionalArgs).isEmpty()
                        }
                        addReport(st.location, keyExpr, formatMessage(st.kind, st.callName, keyExpr, passedAsPositionalInput))
                    }
                } else {
                    propagateEntitylessStateUpward(
                        originMethod = method,
                        stateCall = st,
                        currentMethod = method,
                        keysProvidedBelow = enclosingKeys,
                        path = HashSet(),
                        seen = HashSet(),
                    )
                }
            }
        }

        pending.sortWith(compareBy<PendingReport> { it.filePath }.thenBy { it.startOffset })
        for (report in pending) {
            context.report(Incident(ISSUE, report.location, report.message))
        }
    }

    private fun activeScopesAt(node: UElement, scopes: List<EntityScope>): List<ScopeKey> {
        if (scopes.isEmpty()) return emptyList()
        val callOffset = node.sourcePsi?.textOffset ?: Int.MAX_VALUE
        return scopes.mapNotNull { scope ->
            if (scope.scopeBlock == null || (isDescendantOf(node, scope.scopeBlock) && callOffset > scope.declarationOffset)) {
                scope.key
            } else {
                null
            }
        }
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

    private fun isComposablePsi(context: JavaContext, method: PsiMethod): Boolean =
        context.evaluator.getAnnotation(method, COMPOSABLE_FQN) != null ||
            (method.toUElement() as? UMethod)?.let(::isComposable) == true

    private fun isExternalPackage(context: JavaContext, method: PsiMethod): Boolean {
        val pkg = context.evaluator.getPackage(method)?.qualifiedName.orEmpty()
        return pkg.isNotEmpty() && EXTERNAL_PKG_PREFIXES.any { pkg == it || pkg.startsWith("$it.") }
    }

    private fun isProjectComposable(context: JavaContext, method: PsiMethod): Boolean =
        !isExternalPackage(context, method) && isComposablePsi(context, method)

    private fun methodId(context: JavaContext, method: PsiMethod): String? {
        val owner = method.containingClass?.qualifiedName ?: return null
        val desc = context.evaluator.getMethodDescription(method, includeName = true, includeReturn = false) ?: method.name
        return "$owner#$desc"
    }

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
            return EntityScope(ScopeKey(name, index, listOf(name)), -1, null)
        }
        if (name == "id" && isStringType(type) && hasEntityContextParam) {
            return EntityScope(ScopeKey(name, index, listOf(name)), -1, null)
        }

        if (isNullableParam(param)) return null
        if (isMachineIdParam(param)) {
            return EntityScope(ScopeKey(name, index, listOf(name)), -1, null)
        }
        val psiClass = (type as? PsiClassType)?.resolve() ?: return null
        val qname = psiClass.qualifiedName ?: return null
        if (!qname.startsWith(DOMAIN_PACKAGE_PREFIX)) return null

        val parts = entityKeyPartsForClass(name, psiClass)
        if (parts.isEmpty()) return null
        return EntityScope(ScopeKey(name, index, parts), -1, null)
    }

    private fun isMachineIdParam(param: UParameter): Boolean {
        val resolvedQname = (param.type as? PsiClassType)?.resolve()?.qualifiedName
        if (resolvedQname == MACHINE_ID_FQN) return true
        val ktParam = param.sourcePsi as? KtParameter ?: return false
        return analyze(ktParam) {
            ktParam.returnType.expandedSymbol?.classId?.asFqNameString() == MACHINE_ID_FQN
        }
    }

    private fun isPrivateMethod(context: JavaContext, method: UMethod): Boolean =
        context.evaluator.isPrivate(method) ||
            (method.sourcePsi as? KtModifierListOwner)?.hasModifier(KtTokens.PRIVATE_KEYWORD) == true

    private fun entityKeyPartsForClass(rootName: String, psiClass: PsiClass): List<String> {
        val hasMachineId = hasReadableProperty(psiClass, "machineId")
        val hasRequestId = hasReadableProperty(psiClass, "requestId")
        if (hasMachineId && hasRequestId) {
            return listOf("$rootName.machineId", "$rootName.requestId")
        }
        val hasSessionId = hasReadableProperty(psiClass, "sessionId")
        if (hasMachineId && hasSessionId) {
            return listOf("$rootName.machineId", "$rootName.sessionId")
        }
        if (hasMachineId && hasReadableProperty(psiClass, "id")) {
            return listOf("$rootName.machineId", "$rootName.id")
        }
        if (hasMachineId && hasReadableProperty(psiClass, "path")) {
            return listOf("$rootName.machineId", "$rootName.path")
        }
        if (hasRequestId) {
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
        findReadableGetter(psiClass, propertyName) != null || hasKotlinReadableProperty(psiClass, propertyName, HashSet())

    private fun hasKotlinReadableProperty(psiClass: PsiClass, propertyName: String, visited: MutableSet<PsiClass>): Boolean {
        if (!visited.add(psiClass)) return false
        val ktClass = psiClass.navigationElement as? KtClassOrObject
        if (ktClass != null) {
            if (ktClass.primaryConstructorParameters.any { it.hasValOrVar() && it.name == propertyName && !it.hasModifier(KtTokens.PRIVATE_KEYWORD) }) {
                return true
            }
            if (ktClass.declarations.any { it is KtProperty && it.name == propertyName && !it.hasModifier(KtTokens.PRIVATE_KEYWORD) }) {
                return true
            }
        }
        return psiClass.supers.any { hasKotlinReadableProperty(it, propertyName, visited) }
    }

    private fun findReadableGetter(psiClass: PsiClass, propertyName: String): PsiMethod? {
        val getter = "get${propertyName.replaceFirstChar(Char::uppercase)}"
        return psiClass.allMethods.firstOrNull { method ->
            (method.name == getter || method.name.startsWith("$getter$") || method.name.startsWith("$getter-")) &&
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
                scopes += EntityScope(ScopeKey(name, null, listOf(name)), offset, block)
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
            unwrapArg(arg) as? ULambdaExpression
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

    private fun collectKeyLayers(context: JavaContext, element: UElement, boundary: UMethod): List<KeyLayer> {
        val layers = ArrayList<KeyLayer>()
        walkEnclosingLambdas(context, element, boundary) { call, pendingParams ->
            val keys = HashSet<String>()
            addKeyArgs(call, keys)
            if (keys.isNotEmpty()) layers += KeyLayer(keys = keys, requiredParams = pendingParams.toSet())
        }
        return layers
    }

    private fun walkEnclosingLambdas(
        context: JavaContext,
        element: UElement,
        boundary: UMethod,
        onKey: ((UCallExpression, Set<ProjectParam>) -> Unit)? = null,
    ): Set<ProjectParam>? {
        val deps = HashSet<ProjectParam>()
        var child: UElement = element
        var current: UElement? = element.uastParent
        while (current != null && current !== boundary) {
            if (current is UMethod || current is UClass) return null
            if (child is ULambdaExpression) {
                val call = enclosingCallForArgument(child) ?: return null
                if (isComposeKeyCall(context, call)) {
                    if (!isKeyBlockArgument(context, call, child)) return null
                    onKey?.invoke(call, deps)
                } else {
                    when (val hop = classifyLambdaHop(context, call, child)) {
                        LambdaHop.AlwaysInPlace -> {}
                        is LambdaHop.Project -> deps += hop.param
                        LambdaHop.Escaping -> return null
                    }
                }
                child = call
                current = call.uastParent
                continue
            }
            child = current
            current = current.uastParent
        }
        return if (current === boundary) deps else null
    }

    private fun analyzeInPlaceParams(context: JavaContext, method: UMethod, body: UExpression): Map<Int, Set<ProjectParam>> {
        if (isExternalPackage(context, method.javaPsi)) return emptyMap()
        class ParamState(val index: Int, val param: UParameter) {
            var used = false
            var disqualified = false
            val deps = HashSet<ProjectParam>()
        }

        val candidates = method.uastParameters.mapIndexedNotNull { index, param ->
            if (!isFunctionType(param.type)) return@mapIndexedNotNull null
            val psiParam = param.javaPsi as? PsiParameter
            if (psiParam != null && isNoInlineOrCrossInline(context, psiParam)) return@mapIndexedNotNull null
            ParamState(index, param)
        }
        if (candidates.isEmpty()) return emptyMap()

        fun matchCandidate(resolved: com.intellij.psi.PsiElement?): ParamState? {
            if (resolved == null) return null
            val nav = resolved.navigationElement
            return candidates.firstOrNull { it.param.javaPsi == resolved || (it.param.sourcePsi != null && it.param.sourcePsi == nav) }
        }

        fun recordUse(site: UElement, state: ParamState, extra: ProjectParam? = null) {
            val enclosingDeps = walkEnclosingLambdas(context, site, method)
            if (enclosingDeps == null) {
                state.disqualified = true
            } else {
                state.deps += enclosingDeps
                if (extra != null) state.deps += extra
                state.used = true
            }
        }

        val visitor = object : AbstractUastVisitor() {
            override fun visitCallExpression(node: UCallExpression): Boolean {
                if (node.methodName != "invoke") return false
                val receiverRef = node.receiver?.skipParenthesizedExprDown() as? UReferenceExpression ?: return false
                val state = matchCandidate(receiverRef.resolve()) ?: return false
                if (!state.disqualified) recordUse(node, state)
                return false
            }

            override fun visitSimpleNameReferenceExpression(node: USimpleNameReferenceExpression): Boolean {
                val state = matchCandidate(node.resolve()) ?: return false
                if (state.disqualified) return false
                var expr: UElement = node
                var parent: UElement? = node.uastParent
                while (parent is UParenthesizedExpression) {
                    expr = parent
                    parent = parent.uastParent
                }
                if (parent is UBinaryExpression && parent.operator in NULL_CHECK_OPERATORS) {
                    val other = if (parent.leftOperand === expr) parent.rightOperand else parent.leftOperand
                    if ((other.skipParenthesizedExprDown() as? ULiteralExpression)?.isNull == true) return false
                }
                val invocation: UElement? = when {
                    parent is UCallExpression && parent.methodName == "invoke" && sameUast(parent.receiver?.skipParenthesizedExprDown(), node) -> parent
                    parent is UCallExpression && parent.receiver == null && parent.methodIdentifier?.sourcePsi == node.sourcePsi -> parent
                    parent is UQualifiedReferenceExpression &&
                        sameUast(parent.receiver.skipParenthesizedExprDown(), node) &&
                        (parent.selector.skipParenthesizedExprDown() as? UCallExpression)?.methodName == "invoke" -> parent
                    else -> null
                }
                if (invocation != null) {
                    recordUse(invocation, state)
                    return false
                }
                val call = enclosingCallForArgument(node)
                if (call != null) {
                    when (val hop = classifyLambdaHop(context, call, node)) {
                        LambdaHop.AlwaysInPlace -> recordUse(call, state)
                        is LambdaHop.Project -> recordUse(call, state, hop.param)
                        LambdaHop.Escaping -> state.disqualified = true
                    }
                    return false
                }
                state.disqualified = true
                return false
            }
        }
        body.accept(visitor)
        for (param in method.uastParameters) {
            param.uastInitializer?.accept(visitor)
        }

        return candidates.filter { !it.disqualified && it.used }.associate { it.index to it.deps }
    }

    private fun enclosingCallForArgument(argExpr: UExpression): UCallExpression? {
        var current: UElement = argExpr
        var parent: UElement? = argExpr.uastParent
        while (parent is UParenthesizedExpression || parent is UNamedExpression) {
            current = parent
            parent = parent.uastParent
        }
        val call = parent as? UCallExpression ?: return null
        return call.takeIf { it.valueArguments.any { arg -> sameUast(arg, current) || sameUast(unwrapArg(arg), argExpr) } }
    }

    private fun isKeyBlockArgument(context: JavaContext, keyCall: UCallExpression, lambda: ULambdaExpression): Boolean {
        val resolved = keyCall.resolve()
        if (resolved != null) {
            val param = findParameterForArg(context, keyCall, resolved, lambda)
            if (param != null) {
                return param.name == "block" || param == lastNonSyntheticParam(resolved)
            }
        }
        return sameUast(keyCall.valueArguments.lastOrNull()?.let(::unwrapArg), lambda)
    }

    private fun classifyLambdaHop(context: JavaContext, call: UCallExpression, argExpr: UExpression): LambdaHop {
        val resolved = call.resolve() ?: return LambdaHop.Escaping
        val param = findParameterForArg(context, call, resolved, argExpr)
        if (isComposeInPlaceApi(context, resolved, param)) {
            return LambdaHop.AlwaysInPlace
        }
        if (param != null && isNoInlineOrCrossInline(context, param)) {
            return LambdaHop.Escaping
        }
        if (isProjectComposable(context, resolved)) {
            if (param == null) return LambdaHop.Escaping
            val paramIndex = resolved.parameterList.parameters.indexOf(param)
            if (paramIndex < 0) return LambdaHop.Escaping
            val calleeId = methodId(context, resolved) ?: return LambdaHop.Escaping
            return LambdaHop.Project(ProjectParam(calleeId, paramIndex))
        }
        if (isComposablePsi(context, resolved)) {
            return LambdaHop.Escaping
        }
        val pkg = context.evaluator.getPackage(resolved)?.qualifiedName.orEmpty()
        if (pkg in KOTLIN_STDLIB_INLINE_PACKAGES && resolved.name in KOTLIN_STDLIB_INLINE_FUNCTIONS) {
            return LambdaHop.AlwaysInPlace
        }
        if (context.evaluator.isInline(resolved)) {
            return if (param != null) LambdaHop.AlwaysInPlace else LambdaHop.Escaping
        }
        return LambdaHop.Escaping
    }

    private fun isComposeInPlaceApi(context: JavaContext, resolved: PsiMethod, param: PsiParameter?): Boolean {
        if (param == null) return false
        val name = resolved.name.substringBefore('-')
        val pkg = context.evaluator.getPackage(resolved)?.qualifiedName.orEmpty()
        val owner = resolved.containingClass?.qualifiedName.orEmpty()
        val matched = (pkg.isNotEmpty() && "$pkg.$name" in COMPOSE_IN_PLACE_APIS) ||
            (owner.isNotEmpty() && "$owner.$name" in COMPOSE_IN_PLACE_APIS)
        return matched && (param.name in COMPOSE_CONTENT_PARAM_NAMES || param == lastNonSyntheticParam(resolved))
    }

    private fun lastNonSyntheticParam(method: PsiMethod): PsiParameter? =
        method.parameterList.parameters
            .takeWhile { (it.type as? PsiClassType)?.resolve()?.qualifiedName != COMPOSER_FQN }
            .lastOrNull { !it.name.startsWith('$') }

    private fun isNoInlineOrCrossInline(context: JavaContext, param: PsiParameter): Boolean {
        if (context.evaluator.isNoInline(param) || context.evaluator.isCrossInline(param)) return true
        val ktParam = param.navigationElement as? KtParameter ?: return false
        return ktParam.hasModifier(KtTokens.NOINLINE_KEYWORD) || ktParam.hasModifier(KtTokens.CROSSINLINE_KEYWORD)
    }

    private fun isFunctionType(type: PsiType): Boolean {
        val canonical = type.canonicalText
        return canonical.startsWith("kotlin.jvm.functions.Function") || canonical.startsWith("kotlin.Function")
    }

    private fun sameUast(a: UElement?, b: UElement?): Boolean {
        if (a == null || b == null) return false
        if (a === b) return true
        val aPsi = a.sourcePsi
        val bPsi = b.sourcePsi
        return aPsi != null && aPsi == bPsi
    }

    private fun findParameterForArg(
        context: JavaContext,
        call: UCallExpression,
        resolved: PsiMethod,
        argExpr: UExpression,
    ): PsiParameter? {
        val mapping = context.evaluator.computeArgumentMapping(call, resolved)
        mapping.entries.firstOrNull { (expr, _) -> sameUast(unwrapArg(expr), argExpr) }?.value?.let { return it }
        val params = resolved.parameterList.parameters
        for (idx in params.indices) {
            val mapped = call.getArgumentForParameter(idx) ?: continue
            if (sameUast(unwrapArg(mapped), argExpr)) return params[idx]
        }
        return null
    }

    private fun unwrapArg(arg: UExpression): UExpression {
        var expr = arg.skipParenthesizedExprDown()
        while (expr is UNamedExpression) {
            expr = expr.expression.skipParenthesizedExprDown()
        }
        return expr
    }

    private fun isComposeKeyCall(context: JavaContext, call: UCallExpression): Boolean {
        if (call.methodName != "key") return false
        val resolved = call.resolve() ?: return false
        return context.evaluator.getPackage(resolved)?.qualifiedName == COMPOSE_RUNTIME_PKG
    }

    private fun addKeyArgs(call: UCallExpression, out: MutableSet<String>) {
        for (arg in call.valueArguments) {
            val expr = unwrapArg(arg)
            if (expr is ULambdaExpression) continue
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

    private fun mapParts(rootName: String, parts: List<String>, argText: String): List<String> =
        parts.map { part -> if (part == rootName) argText else argText + part.removePrefix(rootName) }

    private fun unsatisfiedParts(
        rootExpr: String,
        outerRoot: String,
        requiredParts: List<String>,
        keys: Set<String>,
    ): List<String> {
        if (keys.isEmpty()) return requiredParts
        if (rootExpr in keys || outerRoot in keys) return emptyList()
        return requiredParts.filter { it !in keys }
    }

    private fun translateKeysForCaller(
        calleeKeys: Set<String>,
        calleeParams: List<String>,
        callerArgs: List<String?>,
    ): Set<String> {
        if (calleeKeys.isEmpty()) return emptySet()
        val result = HashSet<String>()
        for (key in calleeKeys) {
            val root = key.substringBefore('.')
            val paramIndex = calleeParams.indexOf(root)
            if (paramIndex < 0) continue
            val argText = callerArgs.getOrNull(paramIndex) ?: continue
            result += if (key == root) argText else argText + key.removePrefix(root)
        }
        return result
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
        if (isFunctionType(type)) return true
        val psiClass = (type as? PsiClassType)?.resolve() ?: return false
        val qname = psiClass.qualifiedName ?: return false
        return qname in IGNORED_PARAM_TYPES
    }

    private fun isNullableParam(param: UParameter): Boolean {
        val ktParam = param.sourcePsi as? KtParameter
        if (ktParam != null) {
            return ktParam.typeReference?.typeElement is KtNullableType ||
                analyze(ktParam) { ktParam.returnType.isMarkedNullable }
        }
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
        private const val COMPOSER_FQN = "androidx.compose.runtime.Composer"
        private const val COMPOSE_RUNTIME_PKG = "androidx.compose.runtime"
        private const val COMPOSE_SAVEABLE_PKG = "androidx.compose.runtime.saveable"
        private const val COMPOSE_FOUNDATION_PKG = "androidx.compose.foundation"
        private const val COMPOSE_TEXT_INPUT_PKG = "androidx.compose.foundation.text.input"
        private const val COMPOSE_LAZY_PKG = "androidx.compose.foundation.lazy"
        private const val DOMAIN_PACKAGE_PREFIX = "dev.parthd."
        private const val MACHINE_ID_FQN = "dev.parthd.android.MachineId"
        private val EXTERNAL_PKG_PREFIXES = listOf("androidx", "kotlin", "kotlinx", "java", "android")
        private val KOTLIN_STDLIB_INLINE_PACKAGES = setOf(
            "kotlin",
            "kotlin.collections",
            "kotlin.text",
            "kotlin.ranges",
            "kotlin.io",
        )
        private val COMPOSE_IN_PLACE_APIS = setOf(
            "androidx.compose.runtime.CompositionLocalProvider",
            "androidx.compose.runtime.saveable.SaveableStateHolder.SaveableStateProvider",
            "androidx.compose.foundation.layout.Column",
            "androidx.compose.foundation.layout.Row",
            "androidx.compose.foundation.layout.Box",
            "androidx.compose.foundation.layout.BoxWithConstraints",
            "androidx.compose.foundation.layout.FlowRow",
            "androidx.compose.foundation.layout.FlowColumn",
            "androidx.compose.foundation.lazy.LazyColumn",
            "androidx.compose.foundation.lazy.LazyRow",
            "androidx.compose.foundation.lazy.items",
            "androidx.compose.foundation.lazy.itemsIndexed",
            "androidx.compose.foundation.lazy.LazyListScope.item",
            "androidx.compose.foundation.lazy.LazyListScope.items",
            "androidx.compose.foundation.lazy.LazyListScope.stickyHeader",
            "androidx.compose.foundation.lazy.grid.LazyVerticalGrid",
            "androidx.compose.foundation.lazy.grid.LazyHorizontalGrid",
            "androidx.compose.foundation.lazy.grid.items",
            "androidx.compose.foundation.lazy.grid.itemsIndexed",
            "androidx.compose.foundation.lazy.grid.LazyGridScope.item",
            "androidx.compose.foundation.lazy.grid.LazyGridScope.items",
            "androidx.compose.foundation.text.BasicTextField",
            "androidx.compose.foundation.text.BasicSecureTextField",
            "androidx.compose.foundation.text.selection.SelectionContainer",
            "androidx.compose.animation.AnimatedVisibility",
            "androidx.compose.animation.AnimatedContent",
            "androidx.compose.animation.Crossfade",
            "androidx.compose.ui.layout.Layout",
            "androidx.compose.ui.window.Dialog",
            "androidx.compose.ui.window.Popup",
        )
        private val COMPOSE_CONTENT_PARAM_NAMES = setOf(
            "content",
            "itemContent",
            "block",
            "decorator",
        )
        private val NULL_CHECK_OPERATORS = setOf(
            UastBinaryOperator.EQUALS,
            UastBinaryOperator.NOT_EQUALS,
            UastBinaryOperator.IDENTITY_EQUALS,
            UastBinaryOperator.IDENTITY_NOT_EQUALS,
        )
        private val KOTLIN_STDLIB_INLINE_FUNCTIONS = setOf(
            "let",
            "run",
            "with",
            "apply",
            "also",
            "repeat",
            "takeIf",
            "takeUnless",
            "forEach",
            "forEachIndexed",
            "use",
        )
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
            "MachineId",
            "MachineUi",
            "Session",
            "SessionKey",
            "SessionSummary",
            "SearchMatch",
            "OpenSession",
            "RequestKey",
            "FolderKey",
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
                "declared directly or in a stateful child composable while an entity identity (`machineId`, `sessionId`, `requestId`, `orchestratorId`, or an entity model carrying one) " +
                "is in scope leaks picks, answers, or drafts when the composable switches to another entity or restores from saved state. " +
                "Wrap the entity body in `key(<entityId>) { ... }` instead of relying on positional `rememberSaveable` inputs (which `SaveableStateHolder` " +
                "and Activity recreation ignore on restore) or single-variable `remember` keys (which leave child composables stale).",
            category = Category.CORRECTNESS,
            priority = 8,
            severity = Severity.ERROR,
            implementation = Implementation(EntityKeyDetector::class.java, EnumSet.of(Scope.ALL_JAVA_FILES)),
        )
    }
}
