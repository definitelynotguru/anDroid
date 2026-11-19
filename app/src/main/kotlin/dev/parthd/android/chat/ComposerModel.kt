package dev.parthd.android.chat

import dev.parthd.android.missions.MODE_MISSION
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.UpdateSessionSettingsParams
import java.util.EnumMap

internal const val EFFORT_NONE = "none"
private const val EFFORT_OFF = "off"

internal const val MODE_NORMAL = "auto"
internal const val MODE_SPEC = "spec"

internal val AUTONOMY_LEVELS = listOf("off", "low", "medium", "high")

/** Desktop's tap order for the reasoning meter: the model's efforts, led by none when it offers none. */
internal fun effortCycle(supported: List<String>): List<String> {
    if (supported == listOf(EFFORT_NONE)) return emptyList()
    val efforts = supported.filter { it != EFFORT_NONE }
    return if (EFFORT_NONE in supported) listOf(EFFORT_NONE) + efforts else efforts
}

/** The effort a tap on the meter moves to, or null when the model has nothing to cycle. */
internal fun nextEffort(current: String, supported: List<String>): String? {
    val cycle = effortCycle(supported)
    if (cycle.isEmpty()) return null
    return cycle[(cycle.indexOf(current) + 1) % cycle.size]
}

data class Meter(val active: Int, val total: Int)

/**
 * Desktop's bars for [current]: one per effort except none, and except off when it leads the list,
 * since off and none read as zero bars. Null when the model reports no efforts.
 */
internal fun reasoningMeter(current: String, supported: List<String>): Meter? {
    if (supported == listOf(EFFORT_NONE)) return Meter(0, 1)
    val efforts = supported.filter { it != EFFORT_NONE }
    if (efforts.isEmpty()) return null
    val index = efforts.indexOf(current)
    if (EFFORT_NONE in supported) return Meter(index + 1, efforts.size)
    val leadsWithOff = efforts.first() == EFFORT_OFF
    val total = if (leadsWithOff) efforts.size - 1 else efforts.size
    if (total <= 0) return Meter(0, 1)
    return Meter((if (leadsWithOff) index else index + 1).coerceIn(0, total), total)
}

/** The effort the meter names: none when the model cannot reason at all. */
internal fun shownEffort(current: String, supported: List<String>): String =
    if (supported == listOf(EFFORT_NONE) || current == EFFORT_NONE) EFFORT_NONE else current

internal fun autonomyLevels(available: List<String>): List<String> = available.ifEmpty { AUTONOMY_LEVELS }

internal fun nextAutonomy(current: String?, available: List<String>): String {
    val levels = autonomyLevels(available)
    return levels[(levels.indexOf(current) + 1) % levels.size]
}

/** Off is no bars and High all three, as on desktop. */
internal fun autonomyBars(level: String?): Int = AUTONOMY_LEVELS.indexOf(level).coerceAtLeast(0)

/** Desktop's provider headers, in its order. */
enum class ProviderGroup { Anthropic, OpenAI, Google, XAI, DroidCore, Other }

internal fun providerGroup(provider: String?): ProviderGroup = when (provider) {
    "anthropic" -> ProviderGroup.Anthropic
    "openai" -> ProviderGroup.OpenAI
    "google" -> ProviderGroup.Google
    "xai" -> ProviderGroup.XAI
    "factory" -> ProviderGroup.DroidCore
    else -> ProviderGroup.Other
}

/** Desktop's default favorites, which join Factory's routers at the top of the list. */
internal val FAVORITE_MODELS = listOf("claude-opus-5-5", "gpt-6.1-sol", "kimi-k3", "glm-5.3")

data class ModelGroups(
    val top: List<ModelInfo>,
    val providers: List<Pair<ProviderGroup, List<ModelInfo>>>,
    val custom: List<ModelInfo>,
    val legacy: List<ModelInfo> = emptyList(),
    val replacements: Map<String, ModelInfo> = emptyMap(),
) {
    val all: List<ModelInfo> get() = top + providers.flatMap { it.second } + custom + legacy
}

/**
 * Desktop's grouping. A legacy model that is not a top model leaves its provider group for Legacy.
 * Models are matched by id, since comparing whole models costs more than the legacy lookups.
 */
internal fun groupModels(models: List<ModelInfo>): ModelGroups {
    val available = HashMap<String, ModelInfo>(models.size * 2)
    val top = ArrayList<ModelInfo>()
    val topIds = HashSet<String>()
    for (model in models) {
        if (model.isCustom) continue
        available.putIfAbsent(model.id, model)
        if (isRouter(model) && topIds.add(model.id)) top += model
    }
    FAVORITE_MODELS.forEach { id -> available[id]?.let { if (topIds.add(id)) top += it } }
    val custom = ArrayList<ModelInfo>()
    val legacy = ArrayList<ModelInfo>()
    val replacements = HashMap<String, ModelInfo>(models.size)
    val rest = EnumMap<ProviderGroup, MutableList<ModelInfo>>(ProviderGroup::class.java)
    for (model in models) {
        when {
            model.isCustom -> custom += model
            model.id in topIds -> Unit
            else -> {
                val replacement = replacementFor(model.id, available)
                if (replacement == null) {
                    rest.getOrPut(providerGroup(model.modelProvider)) { ArrayList() } += model
                } else {
                    legacy += model
                    replacements[model.id] = replacement
                }
            }
        }
    }
    return ModelGroups(
        top = top,
        providers = ProviderGroup.entries.mapNotNull { group -> rest[group]?.let { group to it } },
        custom = custom,
        legacy = legacy,
        replacements = replacements,
    )
}

internal fun isRouter(model: ModelInfo) = model.modelProvider == "factory" && model.kind == "router"

internal fun multiplierText(model: ModelInfo): String? {
    if (isRouter(model)) return null
    val multiplier = model.tokenMultiplier ?: return null
    // Desktop prints the JavaScript number, so 2.0 reads "2".
    val number = if (multiplier % 1.0 == 0.0) multiplier.toLong().toString() else multiplier.toString()
    return listOfNotNull("${number}x", model.promoLabel?.takeIf { it.isNotBlank() }).joinToString(" ")
}

/** The model chip's name. A model missing from the list falls back as desktop's does: a custom id loses its `custom:` prefix. */
internal fun modelLabel(modelId: String, models: List<ModelInfo>): String {
    val model = models.firstOrNull { it.id == modelId }
    return listOfNotNull(model?.shortDisplayName, model?.displayName, modelId.removePrefix(CUSTOM_PREFIX))
        .firstOrNull { it.isNotBlank() } ?: modelId
}

private const val CUSTOM_PREFIX = "custom:"

/** Desktop puts a router's variant badge in parentheses after its name. */
internal fun modelRowLabel(model: ModelInfo): String {
    val name = model.displayName.ifBlank { model.id }
    return if (isRouter(model) && !model.variantBadge.isNullOrBlank()) "$name (${model.variantBadge})" else name
}

private fun searchKey(text: String) = text.lowercase().replace(Regex("[^a-z0-9]+"), "")

/** Desktop's match: every word of [query], stripped to letters and digits, appears in the model's names, id, or variant badge. */
internal fun matchesModel(query: String, model: ModelInfo): Boolean {
    val words = query.trim().split(Regex("\\s+")).map(::searchKey).filter { it.isNotEmpty() }
    if (words.isEmpty()) return true
    val haystack = searchKey("${model.displayName} ${model.shortDisplayName.orEmpty()} ${model.id} ${model.variantBadge.orEmpty()}")
    return words.all { it in haystack }
}

/** Desktop's status line modes. A pending question or permission waits on the user even mid-turn. */
enum class StatusMode { Idle, Pondering, Responding, Waiting, Compacting }

internal fun statusMode(workingState: String, waitingOnUser: Boolean): StatusMode = when {
    workingState == "waiting_for_tool_confirmation" || waitingOnUser -> StatusMode.Waiting
    workingState == "streaming_assistant_message" -> StatusMode.Responding
    workingState == "compacting_conversation" -> StatusMode.Compacting
    workingState != SessionState.IDLE -> StatusMode.Pondering
    else -> StatusMode.Idle
}

/** The rotation never repeats the phrase on screen. */
internal fun nextPhrase(count: Int, current: Int, random: kotlin.random.Random): Int {
    if (count <= 1) return 0
    var next: Int
    do next = random.nextInt(count) while (next == current)
    return next
}

enum class ComposerPrompt { Task, NewSession, Message, FollowUp, WaitingForSession, SelectOption, Questionnaire }

internal fun composerPrompt(ready: Boolean, empty: Boolean, working: Boolean, pendingPermission: Boolean, pendingQuestion: Boolean) = when {
    !ready -> ComposerPrompt.WaitingForSession
    pendingPermission -> ComposerPrompt.SelectOption
    pendingQuestion -> ComposerPrompt.Questionnaire
    working -> ComposerPrompt.FollowUp
    empty -> ComposerPrompt.NewSession
    else -> ComposerPrompt.Message
}

/** Why Send is dimmed, or null when it can send. */
enum class SendBlock { NotReady, PendingPermission, PendingQuestion, Empty, NoImageSupport, NoPdfSupport, Attaching, TooLong }

/** [noImages] when an image is attached and the model cannot read images, [noPdfs] the same for a PDF; [tooLong] when the message would not fit one frame. */
internal fun sendBlock(
    ready: Boolean,
    hasText: Boolean,
    pendingPermission: Boolean,
    pendingQuestion: Boolean,
    hasAttachments: Boolean = false,
    noImages: Boolean = false,
    attaching: Boolean = false,
    tooLong: Boolean = false,
    noPdfs: Boolean = false,
): SendBlock? = when {
    !ready -> SendBlock.NotReady
    pendingPermission -> SendBlock.PendingPermission
    pendingQuestion -> SendBlock.PendingQuestion
    attaching -> SendBlock.Attaching
    !hasText && !hasAttachments -> SendBlock.Empty
    tooLong -> SendBlock.TooLong
    noImages -> SendBlock.NoImageSupport
    noPdfs -> SendBlock.NoPdfSupport
    else -> null
}

internal fun isPdf(attachment: Attachment) = attachment is Attachment.Document && attachment.kind == DocumentKind.Pdf

/** A refused message goes back above whatever was typed since it was sent. */
internal fun restoredDraft(current: String, unsent: String): String =
    if (current.isBlank()) unsent else "$unsent\n\n$current"

internal fun isSpec(settings: SessionSettings?) = settings?.interactionMode == MODE_SPEC

/** A mission orchestrator stays in Mission mode, as desktop locks it there. */
internal fun isMission(settings: SessionSettings?) = settings?.interactionMode == MODE_MISSION

/** Keeps the reasoning effort when [model] supports it, else takes the model's default. */
internal fun modelChange(settings: SessionSettings, model: ModelInfo): String? {
    val keep = model.supportedReasoningEfforts.isEmpty() || settings.reasoningEffort in model.supportedReasoningEfforts
    return if (keep) null else model.defaultReasoningEffort
}

internal fun SessionSettings.applying(params: UpdateSessionSettingsParams): SessionSettings = merge(
    this,
    SessionEvent.SettingsPatch(
        modelId = params.modelId,
        reasoningEffort = params.reasoningEffort,
        interactionMode = params.interactionMode,
        autonomyLevel = params.autonomyLevel,
        specModeModelId = params.specModeModelId,
        specModeReasoningEffort = params.specModeReasoningEffort,
    ),
)

internal fun mcpConnected(servers: List<SessionEvent.McpServer>) = servers.count { it.status == "connected" }

internal fun mcpFailed(servers: List<SessionEvent.McpServer>) = servers.any { it.status == "failed" }
