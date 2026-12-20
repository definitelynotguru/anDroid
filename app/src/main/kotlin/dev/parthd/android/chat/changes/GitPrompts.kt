package dev.parthd.android.chat.changes

import dev.parthd.protocol.GitDiff

// Desktop's git action instructions, word for word, so the droid gets the same task from either app.

private const val NO_DESTRUCTIVE = "Do not run destructive Git commands."
private const val NO_FORCE_PUSH = "Do not force push. If the remote has diverged, stop and report the problem instead of rewriting history."
private const val STAGE_OWN = "Stage only the changes that belong to this session and preserve unrelated changes."
private const val SET_UPSTREAM = "If it has no upstream branch, set the upstream while pushing."
private const val NO_EMPTY_COMMIT = "Never create an empty commit."
private const val DEFAULT_BRANCH_COMMAND = "git symbolic-ref --short refs/remotes/origin/HEAD"

private val detachedRef = Regex("^(?:HEAD|[0-9a-f]{7,40})$", RegexOption.IGNORE_CASE)
private val unsafeRef = Regex("[~^:]|@\\{")
private val shellSafe = Regex("^[\\w@%+=:,./-]+$")
private val backticks = Regex("`+")

/** Inline code that survives backticks inside [text]. */
internal fun code(text: String): String {
    val value = text.replace(Regex("\\s+"), " ")
    val longest = backticks.findAll(value).maxOfOrNull { it.value.length } ?: 0
    val fence = "`".repeat(longest + 1)
    val pad = if (longest > 0) " " else ""
    return "$fence$pad$value$pad$fence"
}

internal fun shortBranch(ref: String): String =
    ref.removePrefix("refs/heads/").removePrefix("refs/remotes/origin/").removePrefix("origin/")

/** The branch and base for the comparison label. The base keeps its remote, as on desktop, so a branch compared with its own upstream does not read as main to main. */
internal fun comparedBranches(diff: GitDiff): Pair<String, String> =
    shortBranch(diff.branch) to diff.baseBranch.removePrefix("refs/heads/").removePrefix("refs/remotes/")

private fun shell(args: List<String>): String =
    args.joinToString(" ") { if (shellSafe.matches(it)) it else "'" + it.replace("'", "'\\''") + "'" }

private fun usableBase(ref: String) = ref.isNotEmpty() && !detachedRef.matches(ref) && !unsafeRef.containsMatchIn(ref)

private fun prompt(overview: String, steps: List<String?>, rules: List<String?>, target: List<Pair<String, String?>>): String {
    val numbered = steps.filterNotNull().mapIndexed { index, step -> "${index + 1}. $step" }.joinToString("\n")
    val kept = rules.filterNotNull()
    val ruleBlock = if (kept.isEmpty()) "" else "## Rules\n${kept.joinToString("\n")}\n\n"
    val targetBlock = target.filter { it.second != null }.joinToString("\n") { (key, value) -> "$key: ${code(value!!)}" }
    return "## Overview\n$overview\n\n## Steps\n$numbered\n\n$ruleBlock## Target\n$targetBlock"
}

private fun detachedStep(beforeAction: String, branch: String) =
    "HEAD is detached at ${code(branch)}, so no branch is checked out. Create and switch to a concise branch at the current HEAD before $beforeAction, and use that branch wherever these steps refer to the branch."

private fun askBranch(branch: String) =
    "use AskUser to ask the user whether to push directly to ${code(branch)} or to move this work onto a new branch. If they choose a new branch, create and switch to a concise branch at the current HEAD and use it wherever these steps refer to the branch. Do not push until the user answers."

private fun onDefaultStep(beforeAction: String, branch: String) =
    "${code(branch)} is the repository's default branch. Before $beforeAction, ${askBranch(branch)}"

private fun unknownDefaultStep(beforeAction: String, branch: String) =
    "The repository's default branch is unknown here, so resolve it with ${code(DEFAULT_BRANCH_COMMAND)} or the provider CLI before $beforeAction. If ${code(branch)} turns out to be the default branch, ${askBranch(branch)}"

private fun askNewBranch(branch: String, request: String) =
    """Before running any Git command that changes the repository or remote, use AskUser to ask the user to choose between:
   - Commit and push the changes directly to ${code(branch)}. If selected, do that, do not create a $request, and report that no $request was needed.
   - Create a new branch and push. If selected, create and switch to a concise branch that describes the changes, then continue with the remaining steps.
   Do not stage, commit, create a branch, or push until the user answers."""

private fun skillStep(request: String) =
    "Check the available skills for one that opens a $request. If there is one, invoke it and follow it in place of the remaining steps, applying it to the target below. Continue with the remaining steps only when no such skill is available."

private fun branchTarget(branch: String, detached: Boolean) = (if (detached) "Detached HEAD at" else "Branch") to branch

/** The llm-only instructions for [action], or null for View, which opens a link instead. */
fun gitActionPrompt(action: GitAction, diff: GitDiff, workingDirectory: String?): String? {
    val branch = shortBranch(diff.branch)
    val detached = diff.isDetachedHead ?: detachedRef.matches(branch)
    val defaultBranch = diff.defaultBranch?.value
    val onDefault = defaultBranch != null && branch == shortBranch(defaultBranch)
    return when (action) {
        GitAction.Commit, GitAction.CommitAndPush -> commitPrompt(branch, detached, onDefault, diff.defaultBranch == null, action == GitAction.CommitAndPush, workingDirectory)
        GitAction.Push -> pushPrompt(branch, detached, onDefault, diff.defaultBranch == null, workingDirectory)
        GitAction.CreatePullRequest, GitAction.CreateDraftPullRequest -> {
            val remote = availabilityOf(diff).remote ?: return null
            requestPrompt(diff, branch, detached, onDefault, remote, action == GitAction.CreateDraftPullRequest, workingDirectory)
        }
        GitAction.CreateStackedPullRequest, GitAction.CreateStackedDraftPullRequest -> {
            val availability = availabilityOf(diff)
            val remote = availability.remote ?: return null
            val existing = availability.requestUrl ?: return null
            stackedPrompt(branch, remote, existing, action == GitAction.CreateStackedDraftPullRequest, workingDirectory)
        }
        GitAction.ViewPullRequest -> null
    }
}

private fun listCommand(remote: Remote, branch: String) = if (remote.provider == Provider.GitLab) {
    listOf(remote.provider.cli, "mr", "list", "--source-branch=$branch", "--output", "json", "--per-page", "1")
} else {
    listOf(remote.provider.cli, "pr", "list", "--head=$branch", "--state", "open", "--json", "state,url", "--limit", "1")
}

private fun createCommand(remote: Remote, base: String?, draft: Boolean) = buildList {
    val gitlab = remote.provider == Provider.GitLab
    add(remote.provider.cli)
    add(if (gitlab) "mr" else "pr")
    add("create")
    if (base != null) add(if (gitlab) "--target-branch=$base" else "--base=$base")
    if (draft) add("--draft")
}

private fun stackedPrompt(branch: String, remote: Remote, existing: String, draft: Boolean, cwd: String?): String {
    val noun = remote.provider.noun
    val kind = "${if (draft) "draft " else ""}stacked $noun"
    return prompt(
        overview = "Create a $kind on top of the existing $noun for ${code(branch)}.",
        steps = listOf(
            skillStep(noun),
            "In the working directory below, confirm that ${code(branch)} is checked out. If it is not checked out, stop and report what is checked out instead. Run ${code(shell(listCommand(remote, branch)))} and verify that it still identifies the existing $noun URL below. If it does not, stop and report that the branch no longer has the expected $noun.",
            "Before staging, committing, or pushing anything, create and switch to a concise child branch from the current HEAD. Do not push or otherwise update ${code(branch)} as part of this workflow.",
            "Inspect the Git status and diff. $STAGE_OWN",
            "If there are staged changes, commit them with a concise message that explains what changed and why. If there are none, continue only when the child branch already contains commits that the existing $noun does not. $NO_EMPTY_COMMIT",
            "Push the child branch and set its upstream.",
            "Open the $kind with ${code(shell(createCommand(remote, branch, draft)))}. The base must be ${code(branch)}, not the repository root branch. Write a title and body that explain how this $noun builds on the existing $noun listed below. Follow the repository's $noun template if present.",
            "Report both the new $noun URL and the existing $noun URL when done.",
        ),
        rules = listOf(NO_FORCE_PUSH, NO_DESTRUCTIVE),
        target = listOf(
            "Provider" to remote.host,
            "Repository" to remote.repositoryPath,
            "Existing $noun" to existing,
            "Base branch" to branch,
            "Working directory" to cwd,
        ),
    )
}

private fun commitPrompt(branch: String, detached: Boolean, onDefault: Boolean, defaultUnknown: Boolean, push: Boolean, cwd: String?): String {
    val askDefault = push && !detached && onDefault
    val askUnknown = push && !detached && defaultUnknown
    val pushTarget = when {
        detached -> "the new branch"
        askDefault -> "the branch the user chose"
        else -> code(branch)
    }
    val before = "staging, committing, or pushing"
    return prompt(
        overview = "${if (push) "Commit and push" else "Commit"} the changes in this session.",
        steps = listOf(
            if (detached) detachedStep(if (push) before else "staging or committing", branch) else null,
            if (askDefault) onDefaultStep(before, branch) else null,
            if (askUnknown) unknownDefaultStep(before, branch) else null,
            "In the working directory below, inspect the Git status and diff before changing anything. Do not discard or overwrite any working tree changes.",
            STAGE_OWN,
            "If there are staged changes, create one commit with a concise message that explains what changed and why. Follow any repository commit conventions. $NO_EMPTY_COMMIT",
            if (push) {
                "Push $pushTarget to its configured remote. $SET_UPSTREAM If there was nothing new to commit but the branch has unpushed commits, push those commits."
            } else {
                "Do not push any commits."
            },
            "Report the commit hash if a commit was created, whether anything was pushed, and any reason the action could not be completed.",
        ),
        rules = listOf(NO_DESTRUCTIVE, if (push) NO_FORCE_PUSH else null),
        target = listOf(branchTarget(branch, detached), "Working directory" to cwd),
    )
}

private fun pushPrompt(branch: String, detached: Boolean, onDefault: Boolean, defaultUnknown: Boolean, cwd: String?): String {
    val askDefault = !detached && onDefault
    val askUnknown = !detached && defaultUnknown
    val pushTarget = when {
        detached -> "the new branch"
        askDefault -> "the branch the user chose"
        else -> code(branch)
    }
    return prompt(
        overview = "Push the existing commits from this session.",
        steps = listOf(
            if (detached) detachedStep("pushing", branch) else null,
            if (askDefault) onDefaultStep("pushing", branch) else null,
            if (askUnknown) unknownDefaultStep("pushing", branch) else null,
            "In the working directory below, inspect the Git status and branch before changing anything. Do not stage or commit working tree changes.",
            "Push $pushTarget to its configured remote. $SET_UPSTREAM",
            "Report which commits were pushed and any reason the action could not be completed.",
        ),
        rules = listOf(NO_DESTRUCTIVE, NO_FORCE_PUSH),
        target = listOf(branchTarget(branch, detached), "Working directory" to cwd),
    )
}

private fun requestPrompt(diff: GitDiff, branch: String, detached: Boolean, onDefault: Boolean, remote: Remote, draft: Boolean, cwd: String?): String {
    val base = shortBranch(diff.baseBranch)
    val noun = remote.provider.noun
    val kind = "${if (draft) "draft " else ""}$noun"
    val defaultBlocked = !detached && onDefault
    val sameAsBase = !detached && usableBase(base) && branch == base
    val baseOnRemote = diff.baseBranchExistsOnRemote != false
    // Desktop passes the checked-out branch as the base when it would otherwise open a request onto itself.
    val baseArg = when {
        defaultBlocked || sameAsBase -> if (baseOnRemote) branch else null
        usableBase(base) && baseOnRemote -> base
        else -> null
    }
    val create = createCommand(remote, baseArg, draft)
    val list = listCommand(remote, branch)
    val ask = askNewBranch(branch, noun)
    val confirm = "In the working directory below, confirm that ${code(branch)} is checked out and use it as the $noun branch. If it is not checked out, stop and report what is checked out instead."
    val branchStep = when {
        detached -> detachedStep("staging, committing, or opening the $noun", branch)
        defaultBlocked -> "${code(branch)} is the repository's default branch, so this session's work does not belong on it. $ask"
        sameAsBase -> "${code(branch)} is both the checked-out branch and the base of this comparison, so no $noun can be opened from it. $ask"
        diff.defaultBranch == null -> "$confirm The repository's default branch is unknown here, so resolve it first with ${code(DEFAULT_BRANCH_COMMAND)} or the provider CLI. If ${code(branch)} turns out to be the default branch: $ask"
        else -> confirm
    }
    return prompt(
        overview = "Create a $kind for the changes in this session.",
        steps = listOf(
            skillStep(noun),
            branchStep,
            "Check for uncommitted changes. $STAGE_OWN If anything was staged, commit it with a message that describes what changed and why.",
            "Push the branch to the remote. $SET_UPSTREAM",
            "Open the $kind with ${code(shell(create))}. Write a title that summarizes the change and a body that covers what changed, why, and anything a reviewer should know. If the repository has a $noun template, follow it.",
            "Report the $noun URL when done.",
        ),
        rules = listOf(
            if (detached || defaultBlocked || sameAsBase) null else "If a $noun already exists for this branch, push any new commits and report the existing URL instead of creating a duplicate. ${code(shell(list))} lists it.",
            NO_FORCE_PUSH,
            NO_DESTRUCTIVE,
        ),
        target = listOf(
            "Provider" to remote.host,
            "Repository" to remote.repositoryPath,
            "Base branch" to baseArg,
            branchTarget(branch, detached),
            "Working directory" to cwd,
        ),
    )
}
