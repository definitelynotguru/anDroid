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
import java.util.EnumMap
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
import org.jetbrains.uast.UBlockExpression
import org.jetbrains.uast.UExpressionList
import org.jetbrains.uast.USwitchClauseExpressionWithBody
import org.jetbrains.uast.USwitchExpression
import org.jetbrains.uast.UYieldExpression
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

    private enum class IntrinsicAxis {
        WIDTH,
        HEIGHT,
    }

    private data class IntrinsicQuery(
        val axis: IntrinsicAxis,
        val label: String,
    )

    private sealed interface ModifierStep {
        data class VerticalScroll(val call: UCallExpression) : ModifierStep
        data class BoundedHeight(val fixed: Boolean) : ModifierStep
        data object FixedWidth : ModifierStep
        data class Intrinsic(val query: IntrinsicQuery) : ModifierStep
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
        val directSubcomposeByAxis: Map<IntrinsicAxis, String>,
        val directUnboundedScroll: String?,
        val subcomposeCallsByAxis: Map<IntrinsicAxis, List<CalleeRef>>,
        val unboundedScrollCalls: List<CalleeRef>,
    )

    private data class IntrinsicSite(
        val axis: IntrinsicAxis,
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

        val directSubcomposeByAxis = EnumMap<IntrinsicAxis, String>(IntrinsicAxis::class.java)
        val subcomposeCallsByAxis = EnumMap<IntrinsicAxis, MutableList<CalleeRef>>(IntrinsicAxis::class.java).apply {
            put(IntrinsicAxis.WIDTH, ArrayList())
            put(IntrinsicAxis.HEIGHT, ArrayList())
        }
        var directUnboundedScroll: String? = null
        val unboundedScrollCalls = ArrayList<CalleeRef>()

        fun scanBody(
            element: UElement,
            heightBounded: Boolean,
            fixedAxes: EnumSet<IntrinsicAxis>,
            recordSummary: Boolean,
        ) {
            element.accept(object : AbstractUastVisitor() {
                override fun visitCallExpression(node: UCallExpression): Boolean {
                    // Dialog and Popup measure in their own window, so outer constraints do not reach them,
                    // but layouts inside the overlay still need independent intrinsic and nested-scroll checks.
                    if (isWindowOverlay(context, node)) {
                        for (arg in node.valueArguments) {
                            scanBody(
                                unwrapArg(arg),
                                heightBounded = false,
                                fixedAxes = EnumSet.noneOf(IntrinsicAxis::class.java),
                                recordSummary = false,
                            )
                        }
                        return true
                    }
                    // BottomSheet lays out in the same window under heightIn(max = 560.dp), so it bounds outer
                    // scroll constraints but does not isolate intrinsic measurements.
                    if (isBottomSheetCall(context, node)) {
                        if (isStaticallyScrollableBottomSheet(context, node)) {
                            recordScrollHostSite(context, node, ScrollHostKind.BOTTOM_SHEET)
                        }
                        for (arg in node.valueArguments) {
                            scanBody(
                                unwrapArg(arg),
                                heightBounded = true,
                                fixedAxes = fixedAxes,
                                recordSummary = recordSummary,
                            )
                        }
                        return true
                    }

                    val steps = modifierStepsInArgs(context, node)
                    val nodeFixesWidth = steps.fixesAxis(IntrinsicAxis.WIDTH)
                    val nodeFixesHeight = steps.fixesAxis(IntrinsicAxis.HEIGHT)
                    val selfFixedAxes = EnumSet.copyOf(fixedAxes).apply {
                        if (nodeFixesWidth) add(IntrinsicAxis.WIDTH)
                        if (nodeFixesHeight) add(IntrinsicAxis.HEIGHT)
                    }

                    val subcomposeName = subcomposeLayoutName(context, node)
                    if (subcomposeName != null && recordSummary) {
                        for (axis in IntrinsicAxis.values()) {
                            if (axis !in selfFixedAxes && axis !in directSubcomposeByAxis) {
                                directSubcomposeByAxis[axis] = subcomposeName
                            }
                        }
                    }

                    for (query in unresolvedIntrinsicQueries(steps)) {
                        recordIntrinsicSite(context, node, query)
                    }

                    val hostKind = classifyScrollHost(context, node, steps)
                    if (hostKind != null) {
                        recordScrollHostSite(context, node, hostKind)
                    }

                    if (recordSummary && !heightBounded) {
                        val hit = unboundedScrollHit(context, node, steps)
                        if (hit != null && directUnboundedScroll == null) {
                            directUnboundedScroll = hit.name
                        }
                    }

                    val childHeightBounded = childHeightBoundedAfter(context, node, steps, heightBounded)
                    val resolved = node.resolve()
                    if (recordSummary && resolved != null && isProjectComposable(context, resolved)) {
                        val calleeId = methodId(context, resolved)
                        if (calleeId != null) {
                            val ref = CalleeRef(calleeId, node.methodName ?: resolved.name)
                            for (axis in IntrinsicAxis.values()) {
                                if (axis !in selfFixedAxes) {
                                    subcomposeCallsByAxis.getValue(axis) += ref
                                }
                            }
                            if (!childHeightBounded && !isBottomSheetCall(context, node)) {
                                unboundedScrollCalls += ref
                            }
                        }
                    }

                    if (childHeightBounded != heightBounded || selfFixedAxes != fixedAxes) {
                        for (arg in node.valueArguments) {
                            val unwrapped = unwrapArg(arg)
                            if (unwrapped is ULambdaExpression) {
                                scanBody(
                                    unwrapped.body,
                                    heightBounded = childHeightBounded,
                                    fixedAxes = selfFixedAxes,
                                    recordSummary = recordSummary,
                                )
                            } else {
                                scanBody(
                                    unwrapped,
                                    heightBounded = heightBounded,
                                    fixedAxes = fixedAxes,
                                    recordSummary = recordSummary,
                                )
                            }
                        }
                        node.receiver?.let {
                            scanBody(it, heightBounded = heightBounded, fixedAxes = fixedAxes, recordSummary = recordSummary)
                        }
                        return true
                    }

                    return false
                }

                override fun visitMethod(node: UMethod): Boolean = node !== method
            })
        }

        scanBody(
            body,
            heightBounded = false,
            fixedAxes = EnumSet.noneOf(IntrinsicAxis::class.java),
            recordSummary = id != null,
        )

        if (id != null) {
            composablesById[id] = ComposableSummary(
                id = id,
                name = method.name,
                directSubcomposeByAxis = directSubcomposeByAxis,
                directUnboundedScroll = directUnboundedScroll,
                subcomposeCallsByAxis = subcomposeCallsByAxis,
                unboundedScrollCalls = unboundedScrollCalls,
            )
        }
    }

    private fun recordIntrinsicSite(context: JavaContext, call: UCallExpression, query: IntrinsicQuery) {
        val direct = ArrayList<DirectHit>()
        val callees = ArrayList<CalleeRef>()
        val selfSuppressed = context.driver.isSuppressed(context, INTRINSIC_SUBCOMPOSE_ISSUE, call)

        val selfSubcompose = subcomposeLayoutName(context, call)
        if (selfSubcompose != null) {
            direct += DirectHit(
                name = selfSubcompose,
                location = context.getLocation(call),
                suppressed = selfSuppressed,
            )
        } else {
            val resolvedSelf = call.resolve()
            if (resolvedSelf != null && isProjectComposable(context, resolvedSelf)) {
                methodId(context, resolvedSelf)?.let { callees += CalleeRef(it, call.methodName ?: resolvedSelf.name) }
            }
            for (arg in call.valueArguments) {
                val lambda = resolveLambdaArg(arg) ?: continue
                collectIntrinsicTargets(context, lambda.body, query.axis, direct, callees)
            }
        }

        if (direct.isNotEmpty() || callees.isNotEmpty()) {
            intrinsicSites += IntrinsicSite(
                axis = query.axis,
                location = context.getLocation(call),
                intrinsicLabel = query.label,
                suppressed = selfSuppressed,
                directSubcompose = direct,
                calledComposables = callees,
            )
        }
    }

    private fun collectIntrinsicTargets(
        context: JavaContext,
        root: UElement,
        axis: IntrinsicAxis,
        direct: MutableList<DirectHit>,
        callees: MutableList<CalleeRef>,
    ) {
        root.accept(object : AbstractUastVisitor() {
            override fun visitCallExpression(node: UCallExpression): Boolean {
                if (isWindowOverlay(context, node)) {
                    return true
                }
                val steps = modifierStepsInArgs(context, node)
                if (steps.fixesAxis(axis)) {
                    // A fixed dimension on the queried axis answers the parent's intrinsic query without consulting children.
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
                val steps = modifierStepsInArgs(context, node)
                val hit = unboundedScrollHit(context, node, steps)
                if (hit != null) {
                    direct += hit
                    // Do not duplicate inner scrollables that belong to this nested scroll host.
                    return true
                }
                if (isLazyVerticalListCall(context, node) || steps.any { it is ModifierStep.VerticalScroll }) {
                    // This node is bounded relative to the outer host and owns checking its own content as a scroll host.
                    return true
                }
                if (childHeightBoundedAfter(context, node, steps, parentHeightBounded = false)) {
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
            val chain = findShortestChain(
                site.calledComposables,
                targetOf = { it.directSubcomposeByAxis[site.axis] },
                edgesOf = { it.subcomposeCallsByAxis[site.axis].orEmpty() },
            )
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

            val chain = findShortestChain(
                site.calledComposables,
                targetOf = { it.directUnboundedScroll },
                edgesOf = { it.unboundedScrollCalls },
            )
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
                    val lambda = call.getArgumentForParameter(contentIdx)?.let(::resolveLambdaArg)
                    return listOfNotNull(lambda)
                }
            }
            return listOfNotNull(call.valueArguments.lastOrNull()?.let(::resolveLambdaArg))
        }
        return call.valueArguments.mapNotNull(::resolveLambdaArg)
    }

    private fun classifyScrollHost(
        context: JavaContext,
        call: UCallExpression,
        steps: List<ModifierStep>,
    ): ScrollHostKind? {
        if (isStaticallyScrollableBottomSheet(context, call)) return ScrollHostKind.BOTTOM_SHEET
        if (isLazyVerticalListCall(context, call)) return ScrollHostKind.LAZY_LIST
        if (steps.any { it is ModifierStep.VerticalScroll } &&
            !childHeightBoundedAfter(context, call, steps, parentHeightBounded = false)
        ) {
            return ScrollHostKind.VERTICAL_SCROLL
        }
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

    private fun unboundedScrollHit(
        context: JavaContext,
        node: UCallExpression,
        steps: List<ModifierStep>,
    ): DirectHit? {
        if (isLazyVerticalListCall(context, node)) {
            if (steps.any { it is ModifierStep.BoundedHeight }) return null
            return DirectHit(
                name = node.methodName ?: "LazyColumn",
                location = context.getLocation(node),
                suppressed = context.driver.isSuppressed(context, NESTED_VERTICAL_SCROLL_ISSUE, node),
            )
        }
        val scrollCall = firstUnboundedVerticalScroll(steps) ?: return null
        val inline = isDescendantOf(scrollCall, node)
        val reportElement: UElement = if (inline) scrollCall else node
        val suppressed = context.driver.isSuppressed(context, NESTED_VERTICAL_SCROLL_ISSUE, node) ||
            context.driver.isSuppressed(context, NESTED_VERTICAL_SCROLL_ISSUE, scrollCall)
        return DirectHit(
            name = "verticalScroll",
            location = context.getLocation(reportElement),
            suppressed = suppressed,
        )
    }

    private fun firstUnboundedVerticalScroll(steps: List<ModifierStep>): UCallExpression? {
        var heightBounded = false
        for (step in steps) {
            when (step) {
                is ModifierStep.BoundedHeight -> heightBounded = true
                is ModifierStep.VerticalScroll -> if (!heightBounded) return step.call
                else -> Unit
            }
        }
        return null
    }

    private fun childHeightBoundedAfter(
        context: JavaContext,
        node: UCallExpression,
        steps: List<ModifierStep>,
        parentHeightBounded: Boolean,
    ): Boolean {
        if (isLazyVerticalListCall(context, node)) return false
        var bounded = parentHeightBounded
        for (step in steps) {
            when (step) {
                is ModifierStep.BoundedHeight -> bounded = true
                is ModifierStep.VerticalScroll -> bounded = false
                else -> Unit
            }
        }
        return bounded
    }

    private fun unresolvedIntrinsicQueries(steps: List<ModifierStep>): List<IntrinsicQuery> {
        val result = ArrayList<IntrinsicQuery>()
        val seenAxes = EnumSet.noneOf(IntrinsicAxis::class.java)
        for (i in steps.indices) {
            val step = steps[i] as? ModifierStep.Intrinsic ?: continue
            if (step.query.axis in seenAxes) continue
            val answeredLater = steps.subList(i + 1, steps.size).fixesAxis(step.query.axis)
            if (!answeredLater) {
                seenAxes.add(step.query.axis)
                result += step.query
            }
        }
        return result
    }

    private fun List<ModifierStep>.fixesAxis(axis: IntrinsicAxis): Boolean = when (axis) {
        IntrinsicAxis.WIDTH -> any { it is ModifierStep.FixedWidth }
        IntrinsicAxis.HEIGHT -> any { it is ModifierStep.BoundedHeight && it.fixed }
    }

    private fun modifierStepsInArgs(context: JavaContext, call: UCallExpression): List<ModifierStep> {
        if (isModifierExtension(context, call) && !isComposableCall(context, call)) {
            return emptyList()
        }
        val out = ArrayList<ModifierStep>()
        for (arg in call.valueArguments) {
            val expr = unwrapArg(arg)
            if (expr is ULambdaExpression) continue
            if (!isModifierExpression(expr)) continue
            flattenModifier(context, expr, out, HashSet(), includeIntrinsicInBranches = true)
        }
        return out
    }

    private fun flattenModifier(
        context: JavaContext,
        expr: UExpression,
        out: MutableList<ModifierStep>,
        visitedVars: MutableSet<UElement>,
        includeIntrinsicInBranches: Boolean,
    ) {
        when (val e = unwrapArg(expr)) {
            is UQualifiedReferenceExpression -> {
                flattenModifier(context, e.receiver, out, visitedVars, includeIntrinsicInBranches)
                flattenSelector(context, e.selector, out, visitedVars, includeIntrinsicInBranches)
            }
            is UCallExpression -> {
                e.receiver?.let { flattenModifier(context, it, out, visitedVars, includeIntrinsicInBranches) }
                flattenCallStep(context, e, out, visitedVars, includeIntrinsicInBranches)
            }
            is USimpleNameReferenceExpression -> {
                resolveReadOnlyLocalInitializer(e, visitedVars)?.let { (local, init) ->
                    flattenModifier(context, init, out, visitedVars, includeIntrinsicInBranches)
                    visitedVars.remove(local)
                }
            }
            is UIfExpression -> {
                if (includeIntrinsicInBranches) {
                    e.thenExpression?.let { collectIntrinsicOnly(context, it, out, visitedVars) }
                    e.elseExpression?.let { collectIntrinsicOnly(context, it, out, visitedVars) }
                }
            }
            is UYieldExpression -> {
                e.expression?.let {
                    flattenModifier(context, it, out, visitedVars, includeIntrinsicInBranches)
                }
            }
            is UBlockExpression -> {
                e.expressions.lastOrNull()?.let {
                    flattenModifier(context, it, out, visitedVars, includeIntrinsicInBranches)
                }
            }
            is UExpressionList -> {
                e.expressions.lastOrNull()?.let {
                    flattenModifier(context, it, out, visitedVars, includeIntrinsicInBranches)
                }
            }
            is USwitchExpression -> {
                if (includeIntrinsicInBranches) {
                    for (clause in e.body.expressions) {
                        val bodyExpr = (clause as? USwitchClauseExpressionWithBody)?.body ?: clause
                        collectIntrinsicOnly(context, bodyExpr, out, visitedVars)
                    }
                }
            }
        }
    }

    private fun flattenSelector(
        context: JavaContext,
        selector: UExpression,
        out: MutableList<ModifierStep>,
        visitedVars: MutableSet<UElement>,
        includeIntrinsicInBranches: Boolean,
    ) {
        when (val s = unwrapArg(selector)) {
            is UCallExpression -> flattenCallStep(context, s, out, visitedVars, includeIntrinsicInBranches)
            is USimpleNameReferenceExpression -> {
                resolveReadOnlyLocalInitializer(s, visitedVars)?.let { (local, init) ->
                    flattenModifier(context, init, out, visitedVars, includeIntrinsicInBranches)
                    visitedVars.remove(local)
                }
            }
        }
    }

    private fun flattenCallStep(
        context: JavaContext,
        call: UCallExpression,
        out: MutableList<ModifierStep>,
        visitedVars: MutableSet<UElement>,
        includeIntrinsicInBranches: Boolean,
    ) {
        if (call.methodName == "then" && isModifierExtension(context, call)) {
            call.valueArguments.firstOrNull()?.let {
                flattenModifier(context, it, out, visitedVars, includeIntrinsicInBranches)
            }
            return
        }
        if (isVerticalScrollModifierCall(context, call)) {
            out += ModifierStep.VerticalScroll(call)
            return
        }
        isIntrinsicModifierCall(call)?.let { query ->
            out += ModifierStep.Intrinsic(query)
            return
        }
        classifySizeModifier(context, call, out)
    }

    private fun collectIntrinsicOnly(
        context: JavaContext,
        expr: UExpression,
        out: MutableList<ModifierStep>,
        visitedVars: MutableSet<UElement>,
    ) {
        val branchSteps = ArrayList<ModifierStep>()
        flattenModifier(context, expr, branchSteps, visitedVars, includeIntrinsicInBranches = true)
        for (query in unresolvedIntrinsicQueries(branchSteps)) {
            out += ModifierStep.Intrinsic(query)
        }
    }

    private fun resolveReadOnlyLocalInitializer(
        ref: USimpleNameReferenceExpression,
        visitedVars: MutableSet<UElement>,
    ): Pair<ULocalVariable, UExpression>? {
        val local = ref.resolve()?.toUElement() as? ULocalVariable ?: return null
        if (!isReadOnlyLocal(local) || !visitedVars.add(local)) return null
        val init = local.uastInitializer ?: run {
            visitedVars.remove(local)
            return null
        }
        return local to init
    }

    private fun isIntrinsicModifierCall(call: UCallExpression): IntrinsicQuery? {
        val name = call.methodName ?: return null
        val axis = when (name) {
            "height", "requiredHeight" -> IntrinsicAxis.HEIGHT
            "width", "requiredWidth" -> IntrinsicAxis.WIDTH
            else -> return null
        }
        val arg = call.valueArguments.firstOrNull()?.let(::unwrapArg) ?: return null
        val typeQname = (arg.getExpressionType() as? PsiClassType)?.resolve()?.qualifiedName
        if (typeQname != INTRINSIC_SIZE_FQN) return null
        val entryName = when (arg) {
            is UQualifiedReferenceExpression -> (arg.selector as? USimpleNameReferenceExpression)?.identifier
            is USimpleNameReferenceExpression -> arg.identifier
            else -> null
        }
        val label = if (entryName == "Min" || entryName == "Max") "IntrinsicSize.$entryName" else "IntrinsicSize"
        return IntrinsicQuery(axis, label)
    }

    private fun classifySizeModifier(
        context: JavaContext,
        call: UCallExpression,
        out: MutableList<ModifierStep>,
    ) {
        val name = call.methodName?.substringBefore('-') ?: return
        if (name !in FIXED_HEIGHT_MODIFIERS &&
            name !in FIXED_WIDTH_MODIFIERS &&
            name !in FIXED_SIZE_MODIFIERS &&
            name !in BOUNDED_HEIGHT_IN_MODIFIERS
        ) {
            return
        }
        val resolved = call.resolve() ?: return
        if (context.evaluator.getPackage(resolved)?.qualifiedName != COMPOSE_LAYOUT_PKG) return

        when (name) {
            in FIXED_HEIGHT_MODIFIERS -> {
                if (isIntrinsicModifierCall(call) == null && hasSpecifiedDpArg(call, resolved, "height", fallbackIndex = 0)) {
                    out += ModifierStep.BoundedHeight(fixed = true)
                }
            }
            in FIXED_WIDTH_MODIFIERS -> {
                if (isIntrinsicModifierCall(call) == null && hasSpecifiedDpArg(call, resolved, "width", fallbackIndex = 0)) {
                    out += ModifierStep.FixedWidth
                }
            }
            in FIXED_SIZE_MODIFIERS -> {
                val hasSizeParam = resolved.parameterList.parameters.any { it.name == "size" }
                if (hasSizeParam) {
                    if (hasSpecifiedDpArg(call, resolved, "size", fallbackIndex = 0)) {
                        out += ModifierStep.BoundedHeight(fixed = true)
                        out += ModifierStep.FixedWidth
                    }
                } else {
                    if (hasSpecifiedDpArg(call, resolved, "height", fallbackIndex = 1)) {
                        out += ModifierStep.BoundedHeight(fixed = true)
                    }
                    if (hasSpecifiedDpArg(call, resolved, "width", fallbackIndex = 0)) {
                        out += ModifierStep.FixedWidth
                    }
                }
            }
            in BOUNDED_HEIGHT_IN_MODIFIERS -> {
                if (hasSpecifiedDpArg(call, resolved, "max", fallbackIndex = 1)) {
                    out += ModifierStep.BoundedHeight(fixed = false)
                }
            }
        }
    }

    private fun hasSpecifiedDpArg(
        call: UCallExpression,
        resolved: PsiMethod,
        paramName: String,
        fallbackIndex: Int,
    ): Boolean {
        val idx = resolved.parameterList.parameters.indexOfFirst { it.name == paramName }
        val arg = if (idx >= 0) {
            call.getArgumentForParameter(idx)?.let(::unwrapArg)
        } else {
            call.valueArguments.firstOrNull { (it as? UNamedExpression)?.name == paramName }?.let(::unwrapArg)
                ?: call.valueArguments.getOrNull(fallbackIndex)?.let(::unwrapArg)
        }
        return arg != null && !isDpUnspecified(arg)
    }

    private fun resolveLambdaArg(expr: UExpression, visitedVars: MutableSet<UElement> = HashSet()): ULambdaExpression? {
        return when (val e = unwrapArg(expr)) {
            is ULambdaExpression -> e
            is USimpleNameReferenceExpression -> resolveReadOnlyLocalInitializer(e, visitedVars)?.let { (local, init) ->
                val result = resolveLambdaArg(init, visitedVars)
                visitedVars.remove(local)
                result
            }
            else -> null
        }
    }

    private fun isDpUnspecified(expr: UExpression, visitedVars: MutableSet<UElement> = HashSet()): Boolean {
        val e = unwrapArg(expr)
        if (e is USimpleNameReferenceExpression) {
            resolveReadOnlyLocalInitializer(e, visitedVars)?.let { (local, init) ->
                val result = isDpUnspecified(init, visitedVars)
                visitedVars.remove(local)
                return result
            }
            val resolved = e.resolve()
            if (resolved is com.intellij.psi.PsiField &&
                resolved.name == "Unspecified" &&
                resolved.containingClass?.qualifiedName?.startsWith("androidx.compose.ui.unit.Dp") == true
            ) {
                return true
            }
        }
        if (e is UQualifiedReferenceExpression) {
            val selectorName = (e.selector as? USimpleNameReferenceExpression)?.identifier
                ?: (e.selector as? UCallExpression)?.methodName
            if (selectorName == "Unspecified") {
                val receiverType = (e.receiver.getExpressionType() as? PsiClassType)?.resolve()?.qualifiedName
                if (receiverType?.startsWith("androidx.compose.ui.unit.Dp") == true ||
                    e.receiver.sourcePsi?.text?.endsWith("Dp") == true
                ) {
                    return true
                }
            }
        }
        val text = e.sourcePsi?.text?.replace(WHITESPACE, "").orEmpty()
        return text == "Dp.Unspecified" || text.endsWith(".Dp.Unspecified")
    }

    private fun isModifierExpression(expr: UExpression): Boolean {
        val typeQname = (expr.getExpressionType() as? PsiClassType)?.resolve()?.qualifiedName
        return typeQname == MODIFIER_FQN
    }

    private fun isModifierExtension(context: JavaContext, call: UCallExpression): Boolean =
        isModifierExpression(call)

    private fun isComposable(method: UMethod): Boolean =
        method.uAnnotations.any { it.qualifiedName == COMPOSABLE_FQN }

    private fun isComposableCall(context: JavaContext, call: UCallExpression): Boolean {
        val resolved = call.resolve() ?: return false
        return isComposablePsi(context, resolved)
    }

    private fun isComposablePsi(context: JavaContext, method: PsiMethod): Boolean =
        context.evaluator.getAnnotation(method, COMPOSABLE_FQN) != null

    private fun isExternalPackage(context: JavaContext, method: PsiMethod): Boolean {
        val pkg = context.evaluator.getPackage(method)?.qualifiedName.orEmpty()
        return pkg.isNotEmpty() && EXTERNAL_PKG_PREFIXES.any { pkg == it || pkg.startsWith("$it.") }
    }

    private fun isProjectComposable(context: JavaContext, method: PsiMethod): Boolean =
        !isExternalPackage(context, method) && isComposablePsi(context, method)

    private fun isDescendantOf(child: UElement, ancestor: UElement): Boolean {
        var cur: UElement? = child
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.uastParent
        }
        return false
    }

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
        private val FIXED_HEIGHT_MODIFIERS = setOf("height", "requiredHeight")
        private val FIXED_WIDTH_MODIFIERS = setOf("width", "requiredWidth")
        private val FIXED_SIZE_MODIFIERS = setOf("size", "requiredSize")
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
