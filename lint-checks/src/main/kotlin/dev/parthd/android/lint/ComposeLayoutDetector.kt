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
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiMethod
import java.util.ArrayDeque
import java.util.EnumSet
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UExpression
import org.jetbrains.uast.UIfExpression
import org.jetbrains.uast.ULambdaExpression
import org.jetbrains.uast.ULiteralExpression
import org.jetbrains.uast.ULocalVariable
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.UNamedExpression
import org.jetbrains.uast.UQualifiedReferenceExpression
import org.jetbrains.uast.USimpleNameReferenceExpression
import org.jetbrains.uast.USwitchExpression
import org.jetbrains.uast.skipParenthesizedExprDown
import org.jetbrains.uast.toUElement
import org.jetbrains.uast.visitor.AbstractUastVisitor

class ComposeLayoutDetector : Detector(), SourceCodeScanner {

    private val composablesById = LinkedHashMap<String, ComposableSummary>()
    private val intrinsicSites = ArrayList<IntrinsicSite>()
    private val scrollHostSites = ArrayList<ScrollHostSite>()

    override fun beforeCheckEachProject(context: Context) {
        clearState()
    }

    override fun getApplicableUastTypes(): List<Class<out UElement>> = listOf(UMethod::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler = object : UElementHandler() {
        override fun visitMethod(node: UMethod) {
            recordMethod(context, node)
        }
    }

    override fun afterCheckEachProject(context: Context) {
        try {
            analyzeProject(context)
        } finally {
            clearState()
        }
    }

    private fun clearState() {
        composablesById.clear()
        intrinsicSites.clear()
        scrollHostSites.clear()
    }

    private enum class ScrollHostKind {
        BOTTOM_SHEET,
        VERTICAL_SCROLL,
        LAZY_LIST,
    }

    private data class CalleeRef(
        val id: String,
        val name: String,
    )

    private data class DirectHit(
        val name: String,
        val location: Location,
        val suppressed: Boolean,
    )

    private data class ComposableSummary(
        val id: String,
        val name: String,
        val directSubcompose: String?,
        val directUnboundedScroll: String?,
        val subcomposeCalls: List<CalleeRef>,
        val unboundedScrollCalls: List<CalleeRef>,
    )

    private data class IntrinsicSite(
        val location: Location,
        val intrinsicLabel: String,
        val suppressed: Boolean,
        val directSubcompose: List<DirectHit>,
        val calledComposables: List<CalleeRef>,
    )

    private data class ScrollHostSite(
        val kind: ScrollHostKind,
        val hostLabel: String,
        val location: Location,
        val suppressed: Boolean,
        val directScrollables: List<DirectHit>,
        val calledComposables: List<CalleeRef>,
    )

    private data class PendingReport(
        val issue: Issue,
        val filePath: String,
        val startOffset: Int,
        val location: Location,
        val message: String,
    )

    private fun recordMethod(context: JavaContext, method: UMethod) {
        val body = method.uastBody ?: return
        val composable = isComposable(method)
        val id = if (composable) methodId(context, method.javaPsi) else null

        var directSubcompose: String? = null
        var directUnboundedScroll: String? = null
        val subcomposeCalls = ArrayList<CalleeRef>()
        val unboundedScrollCalls = ArrayList<CalleeRef>()

        fun scanBody(element: UElement, heightBounded: Boolean, recordSummary: Boolean) {
            element.accept(object : AbstractUastVisitor() {
                override fun visitCallExpression(node: UCallExpression): Boolean {
                    if (isWindowOverlay(context, node)) {
                        return true
                    }

                    val subcomposeName = subcomposeLayoutName(context, node)
                    if (subcomposeName != null && recordSummary && directSubcompose == null) {
                        directSubcompose = subcomposeName
                    }

                    val intrinsicLabel = findIntrinsicSizeInArgs(context, node)
                    if (intrinsicLabel != null) {
                        recordIntrinsicSite(context, node, intrinsicLabel)
                    }

                    val hostKind = classifyScrollHost(context, node)
                    if (hostKind != null) {
                        recordScrollHostSite(context, node, hostKind)
                    }

                    val nodeBoundsHeight = hasBoundedHeightInArgs(context, node)
                    val selfBounded = heightBounded || nodeBoundsHeight

                    if (recordSummary && !heightBounded) {
                        val scrollName = unboundedScrollName(context, node)
                        if (scrollName != null && directUnboundedScroll == null) {
                            directUnboundedScroll = scrollName
                        }
                    }

                    val resolved = node.resolve()
                    if (recordSummary && resolved != null && isProjectComposable(context, resolved)) {
                        val calleeId = methodId(context, resolved)
                        if (calleeId != null) {
                            val ref = CalleeRef(calleeId, node.methodName ?: resolved.name)
                            subcomposeCalls += ref
                            if (!selfBounded && !isBottomSheetCall(context, node)) {
                                unboundedScrollCalls += ref
                            }
                        }
                    }

                    if (!heightBounded && nodeBoundsHeight) {
                        for (arg in node.valueArguments) {
                            val unwrapped = unwrapArg(arg)
                            if (unwrapped is ULambdaExpression) {
                                scanBody(unwrapped.body, heightBounded = true, recordSummary = recordSummary)
                            } else {
                                scanBody(unwrapped, heightBounded = false, recordSummary = recordSummary)
                            }
                        }
                        node.receiver?.let { scanBody(it, heightBounded = false, recordSummary = recordSummary) }
                        return true
                    }

                    return false
                }

                override fun visitMethod(node: UMethod): Boolean = node !== method
            })
        }

        scanBody(body, heightBounded = false, recordSummary = id != null)

        if (id != null) {
            composablesById[id] = ComposableSummary(
                id = id,
                name = method.name,
                directSubcompose = directSubcompose,
                directUnboundedScroll = directUnboundedScroll,
                subcomposeCalls = subcomposeCalls,
                unboundedScrollCalls = unboundedScrollCalls,
            )
        }
    }

    private fun recordIntrinsicSite(context: JavaContext, call: UCallExpression, intrinsicLabel: String) {
        val direct = ArrayList<DirectHit>()
        val callees = ArrayList<CalleeRef>()
        val resolvedSelf = call.resolve()
        if (resolvedSelf != null && isProjectComposable(context, resolvedSelf)) {
            methodId(context, resolvedSelf)?.let { callees += CalleeRef(it, call.methodName ?: resolvedSelf.name) }
        }
        for (arg in call.valueArguments) {
            val lambda = unwrapArg(arg) as? ULambdaExpression ?: continue
            collectIntrinsicTargets(context, lambda.body, direct, callees)
        }
        if (direct.isNotEmpty() || callees.isNotEmpty()) {
            intrinsicSites += IntrinsicSite(
                location = context.getLocation(call),
                intrinsicLabel = intrinsicLabel,
                suppressed = context.driver.isSuppressed(context, INTRINSIC_SUBCOMPOSE_ISSUE, call),
                directSubcompose = direct,
                calledComposables = callees,
            )
        }
    }

    private fun collectIntrinsicTargets(
        context: JavaContext,
        root: UElement,
        direct: MutableList<DirectHit>,
        callees: MutableList<CalleeRef>,
    ) {
        root.accept(object : AbstractUastVisitor() {
            override fun visitCallExpression(node: UCallExpression): Boolean {
                if (isWindowOverlay(context, node) || isBottomSheetCall(context, node)) {
                    return true
                }
                val subcomposeName = subcomposeLayoutName(context, node)
                if (subcomposeName != null) {
                    direct += DirectHit(
                        name = subcomposeName,
                        location = context.getLocation(node),
                        suppressed = context.driver.isSuppressed(context, INTRINSIC_SUBCOMPOSE_ISSUE, node),
                    )
                    return false
                }
                val resolved = node.resolve()
                if (resolved != null && isProjectComposable(context, resolved)) {
                    methodId(context, resolved)?.let { callees += CalleeRef(it, node.methodName ?: resolved.name) }
                }
                return false
            }

            override fun visitMethod(node: UMethod): Boolean = true
        })
    }

    private fun recordScrollHostSite(context: JavaContext, call: UCallExpression, hostKind: ScrollHostKind) {
        val contentLambdas = contentLambdasForScrollHost(context, call, hostKind)
        if (contentLambdas.isEmpty()) return

        val direct = ArrayList<DirectHit>()
        val callees = ArrayList<CalleeRef>()
        for (lambda in contentLambdas) {
            collectScrollTargets(context, lambda.body, direct, callees)
        }
        if (direct.isEmpty() && callees.isEmpty()) return

        val hostLabel = when (hostKind) {
            ScrollHostKind.BOTTOM_SHEET -> "BottomSheet"
            ScrollHostKind.VERTICAL_SCROLL -> "verticalScroll"
            ScrollHostKind.LAZY_LIST -> call.methodName ?: "LazyColumn"
        }
        scrollHostSites += ScrollHostSite(
            kind = hostKind,
            hostLabel = hostLabel,
            location = context.getLocation(call),
            suppressed = context.driver.isSuppressed(context, NESTED_VERTICAL_SCROLL_ISSUE, call),
            directScrollables = direct,
            calledComposables = callees,
        )
    }

    private fun collectScrollTargets(
        context: JavaContext,
        root: UElement,
        direct: MutableList<DirectHit>,
        callees: MutableList<CalleeRef>,
    ) {
        root.accept(object : AbstractUastVisitor() {
            override fun visitCallExpression(node: UCallExpression): Boolean {
                if (isWindowOverlay(context, node) || isBottomSheetCall(context, node)) {
                    return true
                }
                val boundedHere = hasBoundedHeightInArgs(context, node)
                val scrollName = unboundedScrollName(context, node)
                if (scrollName != null) {
                    direct += DirectHit(
                        name = scrollName,
                        location = context.getLocation(node),
                        suppressed = context.driver.isSuppressed(context, NESTED_VERTICAL_SCROLL_ISSUE, node),
                    )
                    // Do not duplicate inner scrollables that belong to this nested scroll host.
                    return true
                }
                if (boundedHere) {
                    return true
                }
                val resolved = node.resolve()
                if (resolved != null && isProjectComposable(context, resolved)) {
                    methodId(context, resolved)?.let { callees += CalleeRef(it, node.methodName ?: resolved.name) }
                }
                return false
            }

            override fun visitMethod(node: UMethod): Boolean = true
        })
    }

    private fun analyzeProject(context: Context) {
        val pending = ArrayList<PendingReport>()
        val seen = HashSet<String>()

        fun addReport(issue: Issue, location: Location, message: String) {
            val path = location.file.path
            val offset = location.start?.offset ?: -1
            val key = "${issue.id}:$path:$offset"
            if (seen.add(key)) {
                pending += PendingReport(issue, path, offset, location, message)
            }
        }

        for (site in intrinsicSites) {
            if (site.suppressed) continue
            val directHit = site.directSubcompose.firstOrNull { !it.suppressed }
            if (directHit != null) {
                addReport(
                    INTRINSIC_SUBCOMPOSE_ISSUE,
                    directHit.location,
                    "${site.intrinsicLabel} wraps ${directHit.name}, which throws IllegalStateException at measurement time " +
                        "because SubcomposeLayout does not support intrinsic measurements. " +
                        "Remove ${site.intrinsicLabel} and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead.",
                )
                continue
            }
            val chain = findShortestChain(site.calledComposables, targetOf = { it.directSubcompose }, edgesOf = { it.subcomposeCalls })
            if (chain != null) {
                val (targetName, path) = chain
                val first = path.first()
                addReport(
                    INTRINSIC_SUBCOMPOSE_ISSUE,
                    site.location,
                    "${site.intrinsicLabel} wraps $first, which reaches $targetName (via ${path.joinToString(" -> ")}) " +
                        "and throws IllegalStateException at measurement time because SubcomposeLayout does not support intrinsic measurements. " +
                        "Remove ${site.intrinsicLabel} and draw decorative bars with Modifier.drawBehind or measure in a custom Layout instead.",
                )
            }
        }

        for (site in scrollHostSites) {
            if (site.suppressed) continue
            var reportedDirect = false
            for (hit in site.directScrollables) {
                if (hit.suppressed) continue
                reportedDirect = true
                addReport(
                    NESTED_VERTICAL_SCROLL_ISSUE,
                    hit.location,
                    formatDirectScrollMessage(site.kind, site.hostLabel, hit.name),
                )
            }
            if (reportedDirect) continue

            val chain = findShortestChain(site.calledComposables, targetOf = { it.directUnboundedScroll }, edgesOf = { it.unboundedScrollCalls })
            if (chain != null) {
                val (targetName, path) = chain
                addReport(
                    NESTED_VERTICAL_SCROLL_ISSUE,
                    site.location,
                    formatTransitiveScrollMessage(site.kind, site.hostLabel, targetName, path),
                )
            }
        }

        pending.sortWith(compareBy<PendingReport> { it.filePath }.thenBy { it.startOffset }.thenBy { it.issue.id })
        for (report in pending) {
            context.report(Incident(report.issue, report.location, report.message))
        }
    }

    private fun findShortestChain(
        starts: List<CalleeRef>,
        targetOf: (ComposableSummary) -> String?,
        edgesOf: (ComposableSummary) -> List<CalleeRef>,
    ): Pair<String, List<String>>? {
        val queue = ArrayDeque<Pair<String, List<String>>>()
        val visited = HashSet<String>()
        for (start in starts) {
            if (start.id in composablesById && visited.add(start.id)) {
                queue.addLast(start.id to listOf(start.name))
            }
        }
        while (queue.isNotEmpty()) {
            val (id, path) = queue.removeFirst()
            val summary = composablesById[id] ?: continue
            val target = targetOf(summary)
            if (target != null) return target to path
            for (next in edgesOf(summary)) {
                if (next.id in composablesById && visited.add(next.id)) {
                    queue.addLast(next.id to (path + next.name))
                }
            }
        }
        return null
    }

    private fun formatDirectScrollMessage(kind: ScrollHostKind, hostLabel: String, innerName: String): String =
        when (kind) {
            ScrollHostKind.BOTTOM_SHEET -> {
                val innerFix = if (innerName == "verticalScroll") {
                    "Remove the inner verticalScroll"
                } else {
                    "Replace $innerName with a Column"
                }
                "Unbounded $innerName inside a scrollable BottomSheet throws IllegalStateException at measurement time " +
                    "because BottomSheet already scrolls with infinite height constraints. " +
                    "$innerFix, cap it with Modifier.heightIn(max = ...), or pass scrollable = false (or scroll = null) to BottomSheet."
            }
            ScrollHostKind.VERTICAL_SCROLL, ScrollHostKind.LAZY_LIST ->
                "Unbounded $innerName inside an outer $hostLabel throws IllegalStateException at measurement time " +
                    "because the outer scroll passes infinite height constraints. " +
                    "Remove the nested scroll, cap the inner scrollable with Modifier.heightIn(max = ...), or combine them into one LazyColumn."
        }

    private fun formatTransitiveScrollMessage(
        kind: ScrollHostKind,
        hostLabel: String,
        targetName: String,
        path: List<String>,
    ): String {
        val via = path.joinToString(" -> ")
        return when (kind) {
            ScrollHostKind.BOTTOM_SHEET ->
                "Scrollable BottomSheet calls ${path.first()}, which reaches unbounded $targetName (via $via) " +
                    "and throws IllegalStateException at measurement time. " +
                    "Remove the inner $targetName, cap it with Modifier.heightIn(max = ...), or pass scrollable = false (or scroll = null) to BottomSheet."
            ScrollHostKind.VERTICAL_SCROLL, ScrollHostKind.LAZY_LIST ->
                "Outer $hostLabel calls ${path.first()}, which reaches unbounded $targetName (via $via) " +
                    "and throws IllegalStateException at measurement time. " +
                    "Remove the nested scroll, cap the inner scrollable with Modifier.heightIn(max = ...), or combine them into one LazyColumn."
        }
    }

    private fun contentLambdasForScrollHost(
        context: JavaContext,
        call: UCallExpression,
        kind: ScrollHostKind,
    ): List<ULambdaExpression> {
        if (kind == ScrollHostKind.BOTTOM_SHEET) {
            val resolved = call.resolve()
            if (resolved != null) {
                val contentIdx = resolved.parameterList.parameters.indexOfFirst { it.name == "content" }
                if (contentIdx >= 0) {
                    val lambda = call.getArgumentForParameter(contentIdx)?.let(::unwrapArg) as? ULambdaExpression
                    return listOfNotNull(lambda)
                }
            }
            return listOfNotNull(call.valueArguments.lastOrNull()?.let(::unwrapArg) as? ULambdaExpression)
        }
        return call.valueArguments.mapNotNull { unwrapArg(it) as? ULambdaExpression }
    }

    private fun classifyScrollHost(context: JavaContext, call: UCallExpression): ScrollHostKind? {
        if (isStaticallyScrollableBottomSheet(context, call)) return ScrollHostKind.BOTTOM_SHEET
        if (isLazyVerticalListCall(context, call)) return ScrollHostKind.LAZY_LIST
        if (hasVerticalScrollInArgs(context, call)) return ScrollHostKind.VERTICAL_SCROLL
        return null
    }

    private fun isBottomSheetCall(context: JavaContext, call: UCallExpression): Boolean {
        if (call.methodName != "BottomSheet") return false
        val resolved = call.resolve() ?: return false
        return context.evaluator.getPackage(resolved)?.qualifiedName == SHEET_PKG
    }

    private fun isStaticallyScrollableBottomSheet(context: JavaContext, call: UCallExpression): Boolean {
        if (!isBottomSheetCall(context, call)) return false
        val resolved = call.resolve() ?: return false
        val params = resolved.parameterList.parameters
        val scrollableIdx = params.indexOfFirst { it.name == "scrollable" }
        if (scrollableIdx >= 0) {
            val arg = call.getArgumentForParameter(scrollableIdx)?.let(::unwrapArg)
            return arg == null || (arg as? ULiteralExpression)?.value == true
        }
        val scrollIdx = params.indexOfFirst { it.name == "scroll" }
        if (scrollIdx >= 0) {
            val arg = call.getArgumentForParameter(scrollIdx)?.let(::unwrapArg)
            return arg is ULambdaExpression
        }
        return false
    }

    private fun isWindowOverlay(context: JavaContext, call: UCallExpression): Boolean {
        val name = call.methodName ?: return false
        if (name != "Dialog" && name != "Popup") return false
        val resolved = call.resolve() ?: return false
        return context.evaluator.getPackage(resolved)?.qualifiedName == COMPOSE_WINDOW_PKG
    }

    private fun subcomposeLayoutName(context: JavaContext, call: UCallExpression): String? {
        val name = call.methodName ?: return null
        if (name != "BoxWithConstraints" && name != "SubcomposeLayout") return null
        val resolved = call.resolve() ?: return null
        val pkg = context.evaluator.getPackage(resolved)?.qualifiedName ?: return null
        return when {
            name == "BoxWithConstraints" && pkg == COMPOSE_LAYOUT_PKG -> "BoxWithConstraints"
            name == "SubcomposeLayout" && pkg == COMPOSE_UI_LAYOUT_PKG -> "SubcomposeLayout"
            else -> null
        }
    }

    private fun isLazyVerticalListCall(context: JavaContext, call: UCallExpression): Boolean {
        val name = call.methodName ?: return false
        if (name != "LazyColumn" && name != "LazyVerticalGrid") return false
        val resolved = call.resolve() ?: return false
        val pkg = context.evaluator.getPackage(resolved)?.qualifiedName ?: return false
        return (name == "LazyColumn" && pkg == COMPOSE_LAZY_PKG) ||
            (name == "LazyVerticalGrid" && pkg == COMPOSE_LAZY_GRID_PKG)
    }

    private fun isVerticalScrollModifierCall(context: JavaContext, call: UCallExpression): Boolean {
        if (call.methodName != "verticalScroll") return false
        val resolved = call.resolve() ?: return false
        return context.evaluator.getPackage(resolved)?.qualifiedName == COMPOSE_FOUNDATION_PKG
    }

    private fun unboundedScrollName(context: JavaContext, call: UCallExpression): String? {
        if (isLazyVerticalListCall(context, call)) {
            return if (hasBoundedHeightInArgs(context, call)) null else call.methodName
        }
        if (isVerticalScrollModifierCall(context, call)) {
            return if (isVerticalScrollCallBounded(context, call)) null else "verticalScroll"
        }
        return null
    }

    private fun isVerticalScrollCallBounded(context: JavaContext, scrollCall: UCallExpression): Boolean {
        val chainRoot = enclosingModifierChainRoot(scrollCall)
        if (containsBoundedHeightInChain(context, chainRoot, HashSet())) return true
        var current: UElement? = chainRoot.uastParent
        while (current != null && current !is ULambdaExpression && current !is UMethod) {
            if (current is UCallExpression) {
                val methodName = current.methodName
                if (methodName != "then" && !isModifierExtension(context, current)) {
                    return hasBoundedHeightInArgs(context, current)
                }
            }
            current = current.uastParent
        }
        return false
    }

    private fun enclosingModifierChainRoot(call: UCallExpression): UExpression {
        var root: UExpression = call
        var parent: UElement? = call.uastParent
        while (parent is UQualifiedReferenceExpression) {
            root = parent
            parent = parent.uastParent
        }
        return root
    }

    private fun hasVerticalScrollInArgs(context: JavaContext, call: UCallExpression): Boolean {
        if (isVerticalScrollModifierCall(context, call)) return false
        var found = false
        for (arg in call.valueArguments) {
            val expr = unwrapArg(arg)
            if (expr is ULambdaExpression) continue
            if (containsUnconditionalVerticalScroll(context, expr, HashSet())) {
                found = true
                break
            }
        }
        return found
    }

    private fun containsUnconditionalVerticalScroll(
        context: JavaContext,
        expr: UExpression,
        visitedVars: MutableSet<UElement>,
    ): Boolean {
        var found = false
        expr.accept(object : AbstractUastVisitor() {
            override fun visitCallExpression(node: UCallExpression): Boolean {
                if (isVerticalScrollModifierCall(context, node)) {
                    found = true
                    return true
                }
                return false
            }

            override fun visitSimpleNameReferenceExpression(node: USimpleNameReferenceExpression): Boolean {
                val local = node.resolve()?.toUElement() as? ULocalVariable ?: return false
                if (!isReadOnlyLocal(local) || !visitedVars.add(local)) return false
                val init = local.uastInitializer ?: return false
                if (containsUnconditionalVerticalScroll(context, init, visitedVars)) found = true
                return false
            }

            override fun visitIfExpression(node: UIfExpression): Boolean = true
            override fun visitSwitchExpression(node: USwitchExpression): Boolean = true
            override fun visitLambdaExpression(node: ULambdaExpression): Boolean = true
        })
        return found
    }

    private fun findIntrinsicSizeInArgs(context: JavaContext, call: UCallExpression): String? {
        if (isIntrinsicModifierCall(context, call) != null) return null
        for (arg in call.valueArguments) {
            val expr = unwrapArg(arg)
            if (expr is ULambdaExpression) continue
            findIntrinsicSize(context, expr, HashSet())?.let { return it }
        }
        return null
    }

    private fun findIntrinsicSize(
        context: JavaContext,
        expr: UExpression,
        visitedVars: MutableSet<UElement>,
    ): String? {
        var found: String? = null
        expr.accept(object : AbstractUastVisitor() {
            override fun visitCallExpression(node: UCallExpression): Boolean {
                if (found != null) return true
                isIntrinsicModifierCall(context, node)?.let {
                    found = it
                    return true
                }
                return false
            }

            override fun visitSimpleNameReferenceExpression(node: USimpleNameReferenceExpression): Boolean {
                if (found != null) return true
                val local = node.resolve()?.toUElement() as? ULocalVariable ?: return false
                if (!isReadOnlyLocal(local) || !visitedVars.add(local)) return false
                val init = local.uastInitializer ?: return false
                findIntrinsicSize(context, init, visitedVars)?.let { found = it }
                return false
            }

            override fun visitLambdaExpression(node: ULambdaExpression): Boolean = true
        })
        return found
    }

    private fun isIntrinsicModifierCall(context: JavaContext, call: UCallExpression): String? {
        val name = call.methodName ?: return null
        if (name !in INTRINSIC_MODIFIER_NAMES) return null
        val arg = call.valueArguments.firstOrNull()?.let(::unwrapArg) ?: return null
        val typeQname = (arg.getExpressionType() as? PsiClassType)?.resolve()?.qualifiedName
        if (typeQname != INTRINSIC_SIZE_FQN) return null
        val entryName = when (arg) {
            is UQualifiedReferenceExpression -> (arg.selector as? USimpleNameReferenceExpression)?.identifier
            is USimpleNameReferenceExpression -> arg.identifier
            else -> null
        }
        return if (entryName == "Min" || entryName == "Max") "IntrinsicSize.$entryName" else "IntrinsicSize"
    }

    private fun hasBoundedHeightInArgs(context: JavaContext, call: UCallExpression): Boolean {
        for (arg in call.valueArguments) {
            val expr = unwrapArg(arg)
            if (expr is ULambdaExpression) continue
            if (containsBoundedHeightInChain(context, expr, HashSet())) return true
        }
        return false
    }

    private fun containsBoundedHeightInChain(
        context: JavaContext,
        expr: UExpression,
        visitedVars: MutableSet<UElement>,
    ): Boolean {
        var found = false
        expr.accept(object : AbstractUastVisitor() {
            override fun visitCallExpression(node: UCallExpression): Boolean {
                if (isBoundedHeightModifierCall(context, node)) {
                    found = true
                    return true
                }
                return false
            }

            override fun visitSimpleNameReferenceExpression(node: USimpleNameReferenceExpression): Boolean {
                val local = node.resolve()?.toUElement() as? ULocalVariable ?: return false
                if (!isReadOnlyLocal(local) || !visitedVars.add(local)) return false
                val init = local.uastInitializer ?: return false
                if (containsBoundedHeightInChain(context, init, visitedVars)) found = true
                return false
            }

            override fun visitIfExpression(node: UIfExpression): Boolean = true
            override fun visitSwitchExpression(node: USwitchExpression): Boolean = true
            override fun visitLambdaExpression(node: ULambdaExpression): Boolean = true
        })
        return found
    }

    private fun isBoundedHeightModifierCall(context: JavaContext, call: UCallExpression): Boolean {
        val name = call.methodName?.substringBefore('-') ?: return false
        if (name !in BOUNDED_HEIGHT_MODIFIERS && name !in BOUNDED_HEIGHT_IN_MODIFIERS) return false
        val resolved = call.resolve() ?: return false
        if (context.evaluator.getPackage(resolved)?.qualifiedName != COMPOSE_LAYOUT_PKG) return false
        if (name in BOUNDED_HEIGHT_MODIFIERS) {
            return isIntrinsicModifierCall(context, call) == null && call.valueArguments.isNotEmpty()
        }
        val maxIdx = resolved.parameterList.parameters.indexOfFirst { it.name == "max" }
        val maxArg = if (maxIdx >= 0) {
            call.getArgumentForParameter(maxIdx)?.let(::unwrapArg)
        } else {
            call.valueArguments.firstOrNull { (it as? UNamedExpression)?.name == "max" }?.let(::unwrapArg)
                ?: call.valueArguments.getOrNull(1)?.let(::unwrapArg)
        }
        return maxArg != null && !isDpUnspecified(maxArg)
    }

    private fun isDpUnspecified(expr: UExpression): Boolean {
        val text = expr.sourcePsi?.text?.replace(WHITESPACE, "").orEmpty()
        return text == "Dp.Unspecified" || text.endsWith(".Dp.Unspecified")
    }

    private fun isModifierExtension(context: JavaContext, call: UCallExpression): Boolean {
        val typeQname = (call.getExpressionType() as? PsiClassType)?.resolve()?.qualifiedName
        return typeQname == MODIFIER_FQN
    }

    private fun isComposable(method: UMethod): Boolean =
        method.uAnnotations.any { it.qualifiedName == COMPOSABLE_FQN }

    private fun isComposablePsi(context: JavaContext, method: PsiMethod): Boolean =
        context.evaluator.getAnnotation(method, COMPOSABLE_FQN) != null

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

    private fun unwrapArg(arg: UExpression): UExpression {
        var expr = arg.skipParenthesizedExprDown()
        while (expr is UNamedExpression) {
            expr = expr.expression.skipParenthesizedExprDown()
        }
        return expr
    }

    private fun isReadOnlyLocal(variable: ULocalVariable): Boolean {
        val ktProp = variable.sourcePsi as? KtProperty
        return if (ktProp != null) !ktProp.isVar else variable.isFinal
    }

    companion object {
        private const val COMPOSABLE_FQN = "androidx.compose.runtime.Composable"
        private const val MODIFIER_FQN = "androidx.compose.ui.Modifier"
        private const val INTRINSIC_SIZE_FQN = "androidx.compose.foundation.layout.IntrinsicSize"
        private const val COMPOSE_LAYOUT_PKG = "androidx.compose.foundation.layout"
        private const val COMPOSE_UI_LAYOUT_PKG = "androidx.compose.ui.layout"
        private const val COMPOSE_FOUNDATION_PKG = "androidx.compose.foundation"
        private const val COMPOSE_LAZY_PKG = "androidx.compose.foundation.lazy"
        private const val COMPOSE_LAZY_GRID_PKG = "androidx.compose.foundation.lazy.grid"
        private const val COMPOSE_WINDOW_PKG = "androidx.compose.ui.window"
        private const val SHEET_PKG = "dev.parthd.android.ui.components"

        private val EXTERNAL_PKG_PREFIXES = listOf("androidx", "kotlin", "kotlinx", "java", "android")
        private val INTRINSIC_MODIFIER_NAMES = setOf("height", "width", "requiredHeight", "requiredWidth")
        private val BOUNDED_HEIGHT_MODIFIERS = setOf("height", "requiredHeight", "size", "requiredSize")
        private val BOUNDED_HEIGHT_IN_MODIFIERS = setOf("heightIn", "requiredHeightIn")
        private val WHITESPACE = Regex("\\s+")

        val INTRINSIC_SUBCOMPOSE_ISSUE: Issue = Issue.create(
            id = "IntrinsicSubcomposeLayout",
            briefDescription = "IntrinsicSize wraps BoxWithConstraints or SubcomposeLayout",
            explanation = "Measuring a BoxWithConstraints or SubcomposeLayout inside Modifier.width(IntrinsicSize.Min/Max) " +
                "or Modifier.height(IntrinsicSize.Min/Max) throws IllegalStateException at layout time because SubcomposeLayout " +
                "does not support intrinsic measurements. Remove IntrinsicSize and draw fill-height accents with Modifier.drawBehind " +
                "or measure children with a custom Layout instead.",
            category = Category.CORRECTNESS,
            priority = 8,
            severity = Severity.ERROR,
            implementation = Implementation(ComposeLayoutDetector::class.java, EnumSet.of(Scope.ALL_JAVA_FILES)),
        )

        val NESTED_VERTICAL_SCROLL_ISSUE: Issue = Issue.create(
            id = "NestedVerticalScroll",
            briefDescription = "Unbounded vertical scrollable inside a scrolling container",
            explanation = "Placing an unbounded Modifier.verticalScroll, LazyColumn, or LazyVerticalGrid inside a scrollable " +
                "BottomSheet or outer verticalScroll throws IllegalStateException at measurement time because the outer scroll " +
                "supplies infinite maximum height constraints. Remove the inner verticalScroll, replace LazyColumn with a Column, " +
                "cap the inner scrollable with Modifier.heightIn(max = ...), or pass scrollable = false (or scroll = null) to BottomSheet.",
            category = Category.CORRECTNESS,
            priority = 8,
            severity = Severity.ERROR,
            implementation = Implementation(ComposeLayoutDetector::class.java, EnumSet.of(Scope.ALL_JAVA_FILES)),
        )
    }
}
