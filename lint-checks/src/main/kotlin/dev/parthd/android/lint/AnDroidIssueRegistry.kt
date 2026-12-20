package dev.parthd.android.lint

import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.client.api.Vendor
import com.android.tools.lint.detector.api.CURRENT_API
import com.android.tools.lint.detector.api.Issue

class AnDroidIssueRegistry : IssueRegistry() {
    override val issues: List<Issue> = listOf(
        EntityKeyDetector.ISSUE,
        ComposeLayoutDetector.INTRINSIC_SUBCOMPOSE_ISSUE,
        ComposeLayoutDetector.NESTED_VERTICAL_SCROLL_ISSUE,
        LifecycleScopeDetector.DETACHED_SCOPE_ISSUE,
        LifecycleScopeDetector.UNSTRUCTURED_HOLD_ISSUE,
        SilentCatchDetector.SWALLOWED_CANCELLATION_ISSUE,
        SilentCatchDetector.SILENT_BROAD_CATCH_ISSUE,
    )

    override val api: Int = CURRENT_API

    override val minApi: Int = 14

    override val vendor: Vendor = Vendor(
        vendorName = "anDroid",
        identifier = "dev.parthd.android:lint-checks",
    )
}
