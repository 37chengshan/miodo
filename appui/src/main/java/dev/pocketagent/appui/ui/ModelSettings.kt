package dev.pocketagent.appui.ui

import dev.pocketagent.model.Providers
import dev.pocketagent.model.ToolsFailure
import dev.pocketagent.model.ProbeVerdict
import dev.pocketagent.model.ModelProbeResult
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.appui.R
import dev.pocketagent.llm.probe.TestResult
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.CachedModel
import dev.pocketagent.model.ModelFetch
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ModelSettingsController
import dev.pocketagent.model.ModelSettingsProblem
import dev.pocketagent.model.ModelSettingsUiState
import dev.pocketagent.model.ProbeFailure
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderCatalog
import dev.pocketagent.model.ProviderCategory
import dev.pocketagent.model.ProviderEntry
import dev.pocketagent.model.RoleChoice
import kotlinx.coroutines.launch

/*
 * Model settings, Figma A (tt 11-28): roles first (main, vision, two fallbacks), then the providers behind them.
 * Every rule lives in SMC-M's [ModelSettingsController]; this file only draws its state and calls it. A key is never
 * read back: the state carries "a key is stored" and nothing more.
 */

/** The app's one controller, built on the same store the planner reads, so the page draws the chain a run walks. */
object ModelHub {
    @Volatile private var made: ModelSettingsController? = null

    fun of(context: Context): ModelSettingsController = made ?: synchronized(this) {
        made ?: build(context.applicationContext).also { made = it }
    }

    // SMC-M's own factory: the same "model_providers" store the planner reads, with the legacy setup folded in.
    private fun build(app: Context): ModelSettingsController = ModelSettingsController.forApp(app)

    /** A main model is chosen and its account can be called (a key is stored, or the service needs none). */
    fun ready(s: ModelSettingsUiState): Boolean {
        val main = s.roles.main ?: return false
        val account = s.account(main.accountId) ?: return false
        return !account.needsKey || s.keyPresent[account.id] == true
    }

    fun ready(context: Context): Boolean = runCatching { ready(of(context).state.value) }.getOrDefault(false)
}

/** A test hands the depth page its own reasoning reader (memory stores); the app leaves it null. */
val LocalReasoningSettings = staticCompositionLocalOf<dev.pocketagent.model.ReasoningSettings?> { null }

@Composable
private fun rememberReasoning(): dev.pocketagent.model.ReasoningSettings {
    val given = LocalReasoningSettings.current
    val ctx = LocalContext.current
    return given ?: remember { dev.pocketagent.model.ReasoningSettings.forApp(ctx) }
}

/** A test hands the page its own controller (memory stores, a fake probe); the app leaves it null. */
val LocalModelSettings = staticCompositionLocalOf<ModelSettingsController?> { null }

@Composable
fun rememberModelSettings(): ModelSettingsController {
    val given = LocalModelSettings.current
    val ctx = LocalContext.current
    return given ?: remember { ModelHub.of(ctx) }
}

private sealed interface MaPage {
    data object Roles : MaPage
    data class Pick(val role: Role4, val onlyAccount: String? = null) : MaPage
    data object Providers : MaPage
    data object Add : MaPage
    data class AddForm(val providerId: String, val key: String = "") : MaPage
    data class Detail(val accountId: String) : MaPage
    data class Depth(val role: dev.pocketagent.model.ReasoningRole, val slot: Int = 0) : MaPage
}

/** The four roles the page sets. */
enum class Role4 { Main, Vision, Fallback1, Fallback2 }

@Composable
fun ModelSettingsPage(onBack: () -> Unit) {
    val c = rememberModelSettings()
    val stack = remember { mutableStateListOf<MaPage>(MaPage.Roles) }
    var forward by remember { mutableStateOf(true) }
    val go: (MaPage) -> Unit = { s -> forward = true; stack.add(s) }
    val pop: () -> Unit = { if (stack.size > 1) { forward = false; stack.removeAt(stack.lastIndex) } else onBack() }
    val replaceTop: (MaPage) -> Unit = { s -> forward = true; stack[stack.lastIndex] = s }
    // The settings tool writes behind the page's back: re-read on open, then refresh lists that are a day old.
    LaunchedEffect(c) { c.reload(); runCatching { c.refreshIfStale() } }
    val s by c.state.collectAsState()
    PushContent(stack.last(), forward = forward, label = "model") { page ->
        when (page) {
            MaPage.Roles -> RolesPage(s, pop, go)
            is MaPage.Pick -> PickPage(c, s, page.role, page.onlyAccount, pop, go)
            MaPage.Providers -> ProvidersPage(s, pop, go)
            MaPage.Add -> AddPage(c, pop, go, replaceTop)
            is MaPage.AddForm -> AddFormPage(c, page.providerId, page.key, pop) { replaceTop(MaPage.Detail(it)) }
            is MaPage.Detail -> DetailPage(c, s, page.accountId, pop, go)
            is MaPage.Depth -> DepthPage(s, page.role, page.slot, pop)
        }
    }
}

// ------------------------------------------------------------------ roles

@Composable
private fun RolesPage(s: ModelSettingsUiState, onBack: () -> Unit, go: (MaPage) -> Unit) {
    val t = tint
    GroupedPage(stringResource(R.string.ma_title), onBack) {
        Section(stringResource(R.string.ma_roles), footer = stringResource(R.string.ma_roles_footer)) {
            val main = s.roles.main
            val mainAccount = s.account(main?.accountId)
            SettingRow(
                stringResource(R.string.ma_role_main),
                value = main?.modelId ?: stringResource(R.string.ma_not_chosen),
                valueColor = if (main == null) t.amberInk else null,
                valueYields = main != null,
                sub = mainAccount?.let { accountStatus(it, main!!.modelId, s) },
                leading = { ProviderTile(mainAccount?.providerId, mainAccount?.name) },
                onClick = { go(MaPage.Pick(Role4.Main)) },
            )
            SettingRow(
                stringResource(R.string.ma_role_vision),
                value = when (val v = s.roles.vision) {
                    RoleChoice.Off -> stringResource(R.string.ma_vision_off)
                    RoleChoice.SameAsMain -> stringResource(R.string.ma_vision_same)
                    is RoleChoice.Model -> v.ref.modelId
                },
                valueYields = true,
                icon = Glyph.Eye,
                iconTone = IconTone.Gray,
                onClick = { go(MaPage.Pick(Role4.Vision)) },
            )
            listOf(Role4.Fallback1, Role4.Fallback2).forEachIndexed { i, role ->
                val ref = s.roles.mainFallbacks.getOrNull(i)
                val acc = s.account(ref?.accountId)
                SettingRow(
                    stringResource(R.string.ma_role_fallback, i + 1),
                    value = ref?.modelId ?: stringResource(R.string.ma_fallback_none),
                    valueYields = ref != null,
                    leading = { if (ref == null) SettingIcon(Glyph.Plus, IconTone.Gray) else ProviderTile(acc?.providerId, acc?.name) },
                    last = i == 1,
                    onClick = { go(MaPage.Pick(role)) },
                )
            }
        }
        DepthSection(s, go)
        Section {
            SettingRow(
                stringResource(R.string.ma_providers),
                value = s.accounts.size.toString(),
                sub = s.accounts.joinToString(" · ") { it.name }.takeIf { it.isNotEmpty() },
                icon = Glyph.Layers,
                iconTone = IconTone.Gray,
                last = true,
                onClick = { go(MaPage.Providers) },
            )
        }
    }
}

/** 思考深度: one row per role that has a model, showing the level its requests carry. */
@Composable
private fun DepthSection(s: ModelSettingsUiState, go: (MaPage) -> Unit) {
    val r = rememberReasoning()
    // One row per slot: two fallbacks with different models carry their own levels (closeout review P2).
    val rows = remember(s.roles, s.accounts) {
        buildList {
            if (s.roles.main != null) add(dev.pocketagent.model.ReasoningRole.Main to 0)
            if (s.roles.vision is RoleChoice.Model) add(dev.pocketagent.model.ReasoningRole.Vision to 0)
            s.roles.mainFallbacks.indices.forEach { add(dev.pocketagent.model.ReasoningRole.Fallback to it) }
        }.mapNotNull { (role, slot) -> depthFor(r, s, role, slot)?.let { Triple(role, slot, it) } }
    }
    if (rows.isEmpty()) return
    // Only the main model: one row named for what it sets (Gemini UI P1-4: a "思考深度" header over a second "主模型"
    // row read as the main model listed twice).
    if (rows.size == 1) {
        val (role, slot, fm) = rows.single()
        Section {
            SettingRow(stringResource(R.string.ma_depth), value = levelLabel(fm.level(role)), sub = fm.ref.modelId,
                icon = Glyph.Sparkle, iconTone = IconTone.Gray, last = true, onClick = { go(MaPage.Depth(role, slot)) })
        }
        return
    }
    Section(stringResource(R.string.ma_depth)) {
        rows.forEachIndexed { i, (role, slot, fm) ->
            val lv = fm.level(role)
            val isVision = role == dev.pocketagent.model.ReasoningRole.Vision
            val valueText = if (isVision && lv == null) stringResource(R.string.ma_level_vision_default) else levelLabel(lv)
            val subText = if (isVision && isVisionSlowReasoningLevel(lv)) {
                "${fm.ref.modelId} · ${stringResource(R.string.ma_vision_depth_slow_short)}"
            } else {
                fm.ref.modelId
            }
            SettingRow(
                slotName(role, slot),
                value = valueText,
                sub = subText,
                icon = Glyph.Sparkle,
                iconTone = IconTone.Gray,
                last = i == rows.lastIndex,
                onClick = { go(MaPage.Depth(role, slot)) },
            )
        }
    }
}

/** The model a role (and, for fallbacks, a slot) resolves to, for the depth page. */
private fun depthFor(
    r: dev.pocketagent.model.ReasoningSettings,
    s: ModelSettingsUiState,
    role: dev.pocketagent.model.ReasoningRole,
    slot: Int,
): dev.pocketagent.model.ReasoningForModel? {
    if (role != dev.pocketagent.model.ReasoningRole.Fallback) return r.identity(role)
    // Gemini review P1-4: slot 0 went through the run snapshot, which drops a fallback with no key, so with fallback 1
    // keyless both rows edited fallback 2; and a custom Anthropic/Gemini account was read as OpenAI ("custom").
    // Each slot is the stored ref, in the protocol its account speaks.
    val ref = s.roles.mainFallbacks.getOrNull(slot) ?: return null
    return r.of(ref, s.account(ref.accountId)?.wireId ?: dev.pocketagent.model.Providers.spec(ref.accountId).id)
}

@Composable
private fun slotName(role: dev.pocketagent.model.ReasoningRole, slot: Int): String =
    if (role == dev.pocketagent.model.ReasoningRole.Fallback) stringResource(R.string.ma_role_fallback, slot + 1) else roleName(role)

@Composable
private fun roleName(role: dev.pocketagent.model.ReasoningRole): String = stringResource(when (role) {
    dev.pocketagent.model.ReasoningRole.Main -> R.string.ma_role_main
    dev.pocketagent.model.ReasoningRole.Vision -> R.string.ma_role_vision
    dev.pocketagent.model.ReasoningRole.Fallback -> R.string.ma_depth_fallbacks
})

/** A level as the owner reads it: null is the provider's own default (no field sent). */
@Composable
private fun levelLabel(wire: String?): String = when {
    wire == null -> stringResource(R.string.ma_level_default)
    wire.startsWith("budget:") -> stringResource(R.string.ma_level_budget, compactCount(wire.removePrefix("budget:").toIntOrNull() ?: 0))
    else -> when (wire) {
        "none" -> stringResource(R.string.ma_level_none)
        "minimal" -> stringResource(R.string.ma_level_minimal)
        "low" -> stringResource(R.string.ma_level_low)
        "medium" -> stringResource(R.string.ma_level_medium)
        "high" -> stringResource(R.string.ma_level_high)
        "xhigh" -> stringResource(R.string.ma_level_xhigh)
        "max" -> stringResource(R.string.ma_level_max)
        else -> wire
    }
}

/**
 * One role's thinking depth (SMC-T M5): the levels this model takes, where that list came from, and the owner's own
 * list when detection is wrong. Every write goes through [dev.pocketagent.model.ReasoningForModel], the same key the
 * run's request reads, so a chip pressed here is the field the next request carries.
 */
@Composable
private fun DepthPage(s: ModelSettingsUiState, role: dev.pocketagent.model.ReasoningRole, slot: Int, onBack: () -> Unit) {
    val t = tint
    val r = rememberReasoning()
    var version by remember { mutableStateOf(0) }
    val fm = remember(s.roles, s.accounts, version) { depthFor(r, s, role, slot) }
    GroupedPage(stringResource(R.string.ma_depth), onBack) {
        if (fm == null) { Section { SettingRow(stringResource(R.string.ma_not_chosen), chevron = false, last = true) }; return@GroupedPage }
        val opts = remember(fm, version) { fm.options(role) }
        val chosen = remember(fm, version) { fm.level(role) }
        var problem by remember { mutableStateOf<String?>(null) }
        val problemText = reasoningProblemText()
        val account = s.account(fm.ref.accountId)
        Spacer(Modifier.height(Space.m))
        Section {
            SettingRow(fm.ref.modelId, sub = listOfNotNull(slotName(role, slot), account?.name).joinToString(" · "), leading = { ProviderTile(account?.providerId ?: fm.providerId, account?.name) }, chevron = false, last = true)
        }
        if (!opts.selectable) {
            Section(footer = stringResource(R.string.ma_depth_unsupported_sub)) {
                SettingRow(stringResource(R.string.ma_depth_unsupported), chevron = false, last = true)
            }
        } else {
            val isVision = role == dev.pocketagent.model.ReasoningRole.Vision
            val footerText = if (isVision) {
                "${stringResource(R.string.ma_vision_depth_default_hint)}\n${sourceText(opts.source)}"
            } else {
                sourceText(opts.source)
            }
            Section(stringResource(R.string.ma_depth_level), footer = footerText) {
                androidx.compose.foundation.layout.FlowRow(
                    Modifier.fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    (listOf<String?>(null) + opts.levels).forEach { lv ->
                        LevelChip(levelLabel(lv), on = lv == chosen) {
                            when (val w = fm.writeLevel(role, lv)) {
                                is dev.pocketagent.model.ReasoningStore.LevelWrite.Written -> { problem = null; version++ }
                                is dev.pocketagent.model.ReasoningStore.LevelWrite.Refused -> problem = problemText(w.problem)
                            }
                        }
                    }
                }
            }
            if (isVision && isVisionSlowReasoningLevel(chosen)) {
                ProblemLine(stringResource(R.string.ma_vision_depth_slow_warning))
            }
        }
        var manualOn by remember(fm) { mutableStateOf(fm.custom() != null) }
        Section(stringResource(R.string.ma_depth_source)) {
            RadioRow(stringResource(R.string.ma_depth_auto), on = !manualOn) {
                manualOn = false; fm.clearCustom(); problem = null; version++
            }
            RadioRow(stringResource(R.string.ma_depth_manual), on = manualOn, last = true) {
                if (!manualOn) {
                    manualOn = true
                    // Start the owner's list from what detection offers, so editing is removing or adding one.
                    if (fm.custom() == null && opts.levels.isNotEmpty()) fm.setCustom(opts.levels)
                    version++
                }
            }
        }
        if (manualOn) {
            val custom = remember(fm, version) { fm.custom().orEmpty() }
            var draft by remember { mutableStateOf("") }
            Section(footer = stringResource(R.string.ma_depth_manual_hint)) {
                if (custom.isNotEmpty()) androidx.compose.foundation.layout.FlowRow(
                    Modifier.fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    custom.forEach { lv ->
                        RemovableChip(levelLabel(lv), stringResource(R.string.ma_depth_remove, levelLabel(lv))) {
                            val left = custom - lv
                            if (left.isEmpty()) fm.clearCustom() else fm.setCustom(left)
                            problem = null; version++
                        }
                    }
                }
                if (custom.isNotEmpty()) Box(Modifier.fillMaxWidth().padding(start = 16.dp).height(0.5.dp).background(t.line))
                FieldRow(stringResource(R.string.ma_depth_add), draft, { draft = it }, hint = stringResource(R.string.ma_depth_add_hint), last = true, trailing = {
                    TextAction(stringResource(R.string.ma_add), null, enabled = draft.isNotBlank()) {
                        when (val ch = fm.setCustom(custom + draft.trim())) {
                            is dev.pocketagent.model.ReasoningLadder.Checked.Ok -> { draft = ""; problem = null; version++ }
                            is dev.pocketagent.model.ReasoningLadder.Checked.Refused -> problem = problemText(ch.problem)
                        }
                    }
                })
            }
        }
        problem?.let { ProblemLine(it) }
    }
}

@Composable
private fun LevelChip(label: String, on: Boolean, onClick: () -> Unit) {
    val t = tint
    // D1 (UIREVIEW3): the chosen level is ink, like every other single choice — not a brand-blue pill.
    Box(Modifier.clip(RoundedCornerShape(Radius.group)).background(if (on) t.solid else t.tertiaryFill)
        .clickable(role = Role.RadioButton, onClick = onClick).semantics { selected = on }
        // At least 40dp tall (Gemini UI P1-5: 34dp was under a thumb's reach).
        .heightIn(min = 40.dp).padding(horizontal = 16.dp, vertical = 9.dp), contentAlignment = Alignment.Center) {
        BasicText(label, style = TextStyle(color = if (on) t.onSolid else t.label, fontSize = IosType.subheadline,
            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal))
    }
}

@Composable
private fun RemovableChip(label: String, removeLabel: String, onRemove: () -> Unit) {
    val t = tint
    Row(Modifier.clip(RoundedCornerShape(Radius.group)).background(t.tertiaryFill)
        .clickable(role = Role.Button, onClick = onRemove).semantics { contentDescription = removeLabel }
        .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        BasicText(label, style = TextStyle(color = t.label, fontSize = IosType.subheadline))
        GlyphIcon(Glyph.Cross, t.secondaryLabel, size = IconSize.micro, weight = IconStroke.regular)
    }
}

@Composable
private fun sourceText(src: dev.pocketagent.model.ReasoningSource): String = stringResource(when (src) {
    dev.pocketagent.model.ReasoningSource.Manual -> R.string.ma_src_manual
    dev.pocketagent.model.ReasoningSource.Api -> R.string.ma_src_api
    dev.pocketagent.model.ReasoningSource.Preset -> R.string.ma_src_preset
    dev.pocketagent.model.ReasoningSource.Inferred -> R.string.ma_src_inferred
    else -> R.string.ma_src_generic
})

@Composable
private fun reasoningProblemText(): (dev.pocketagent.model.ReasoningProblem) -> String {
    val empty = stringResource(R.string.ma_rp_empty); val dup = stringResource(R.string.ma_rp_dup)
    val unknown = stringResource(R.string.ma_rp_unknown); val range = stringResource(R.string.ma_rp_range)
    val many = stringResource(R.string.ma_rp_many)
    return { p -> when (p) {
        dev.pocketagent.model.ReasoningProblem.EmptyLevel -> empty
        dev.pocketagent.model.ReasoningProblem.DuplicateLevel -> dup
        dev.pocketagent.model.ReasoningProblem.BudgetOutOfRange -> range
        dev.pocketagent.model.ReasoningProblem.TooManyLevels -> many
        else -> unknown
    } }
}

/** "DeepSeek · 工具调用已测通" — which account answers for this role, and how far it was proven to work. */
@Composable
private fun accountStatus(a: ProviderAccount, model: String, s: ModelSettingsUiState): String {
    val state = when {
        a.needsKey && s.keyPresent[a.id] != true -> stringResource(R.string.ma_status_no_key)
        // Only a tool call proves a model can run a task (closeout R3 P1-4); an ordinary answer proves the connection.
        model in a.toolVerifiedModels -> stringResource(R.string.ma_status_verified)
        model in a.verifiedModels -> stringResource(R.string.ma_status_connected)
        else -> stringResource(R.string.ma_status_untested)
    }
    return "${a.name} · $state"
}

// ------------------------------------------------------------------ picker

@Composable
private fun PickPage(
    c: ModelSettingsController,
    s: ModelSettingsUiState,
    role: Role4,
    onlyAccount: String?,
    onBack: () -> Unit,
    go: (MaPage) -> Unit,
) {
    val t = tint
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    val accounts = s.accounts.filter { onlyAccount == null || it.id == onlyAccount }
    val chosen: ModelRef? = when (role) {
        Role4.Main -> s.roles.main
        Role4.Vision -> (s.roles.vision as? RoleChoice.Model)?.ref
        Role4.Fallback1 -> s.roles.mainFallbacks.getOrNull(0)
        Role4.Fallback2 -> s.roles.mainFallbacks.getOrNull(1)
    }
    val title = when (role) {
        Role4.Main -> if (onlyAccount != null) accounts.firstOrNull()?.name ?: "" else stringResource(R.string.ma_role_main)
        Role4.Vision -> stringResource(R.string.ma_role_vision)
        Role4.Fallback1 -> stringResource(R.string.ma_role_fallback, 1)
        Role4.Fallback2 -> stringResource(R.string.ma_role_fallback, 2)
    }
    val problemText = problemTexts()
    fun choose(ref: ModelRef?) = scope.launch {
        val p = when (role) {
            Role4.Main -> ref?.let { c.setMainModel(it.accountId, it.modelId) }
            Role4.Vision -> c.setVisionRole(ref?.let { RoleChoice.Model(it) } ?: RoleChoice.Off)
            Role4.Fallback1 -> c.setFallback(0, ref)
            Role4.Fallback2 -> c.setFallback(1, ref)
        }
        if (p == null) onBack() else problem = problemText(p)
    }
    val busy = accounts.any { s.fetch(it.id) == ModelFetch.Loading }
    GroupedPage(title, onBack, action = {
        TextAction(stringResource(if (busy) R.string.ma_refreshing else R.string.ma_refresh), Glyph.Retry, enabled = !busy) {
            scope.launch { accounts.forEach { c.fetchModels(it.id) } }
        }
    }) {
        val total = accounts.sumOf { it.knownModels.size }
        if (onlyAccount != null) accounts.firstOrNull()?.let { FetchLine(s.fetch(it.id), it) }
        SearchBox(query, { query = it }, stringResource(R.string.ma_search, total))
        problem?.let { ProblemLine(it) }
        if (role == Role4.Vision) Section {
            RadioRow(stringResource(R.string.ma_vision_off), s.roles.vision == RoleChoice.Off) {
                scope.launch { c.setVisionRole(RoleChoice.Off)?.let { problem = problemText(it) } ?: onBack() }
            }
            RadioRow(stringResource(R.string.ma_vision_same), s.roles.vision == RoleChoice.SameAsMain, last = true) {
                scope.launch { c.setVisionRole(RoleChoice.SameAsMain)?.let { problem = problemText(it) } ?: onBack() }
            }
        }
        if ((role == Role4.Fallback1 || role == Role4.Fallback2) && chosen != null) Section {
            RadioRow(stringResource(R.string.ma_fallback_none), false, last = true) { choose(null) }
        }
        if (accounts.isEmpty()) Section {
            SettingRow(stringResource(R.string.ma_add_provider), icon = Glyph.Plus, last = true, onClick = { go(MaPage.Add) })
        }
        accounts.forEach { a ->
            val models = a.knownModels.filter { query.isBlank() || it.contains(query.trim(), ignoreCase = true) }
                .filter { role == Role4.Main || role == Role4.Vision || ModelRef(a.id, it) != s.roles.main }
            Section(if (onlyAccount == null) a.name else null) {
                models.forEachIndexed { i, m ->
                    val ref = ModelRef(a.id, m)
                    ModelRow(a.cached(m), m, selected = ref == chosen, missing = a.missingFromList(m), last = false) { choose(ref) }
                }
                TypedModelRow(c, a.id) { problem = it }
            }
        }
        Legend()
    }
}

/** One model: its name, what it can do (sees images, calls tools, thinks, context), a radio on the right. */
@Composable
private fun ModelRow(cached: CachedModel?, id: String, selected: Boolean, missing: Boolean, last: Boolean, onClick: () -> Unit) {
    val t = tint
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.RadioButton, onClick = onClick).semantics { this.selected = selected }
            .padding(start = 16.dp, end = 16.dp, top = 11.dp, bottom = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            BasicText(id, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.Medium))
            Row(Modifier.padding(top = 3.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (cached?.vision == true) GlyphIcon(Glyph.Eye, t.tertiaryLabel, size = IconSize.micro, weight = IconStroke.thin)
                if (cached?.toolCalls == true) GlyphIcon(Glyph.Bolt, t.tertiaryLabel, size = IconSize.micro, weight = IconStroke.thin)
                if (!cached?.reasoningEfforts.isNullOrEmpty() || !cached?.thinkingTypes.isNullOrEmpty()) GlyphIcon(Glyph.Sparkle, t.tertiaryLabel, size = IconSize.small, weight = IconStroke.thin)
                cached?.contextWindow?.let { BasicText(contextLabel(it), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.caption)) }
                if (missing) BasicText(stringResource(R.string.ma_missing_from_list), style = TextStyle(color = t.amberInk, fontSize = IosType.footnote))
            }
        }
        Radio(selected)
    }
    if (!last) Box(Modifier.fillMaxWidth().padding(start = 16.dp).height(0.5.dp).background(t.line))
}

internal fun contextLabel(tokens: Int): String = when {
    tokens >= 1_000_000 -> "${tokens / 1_000_000}M"
    tokens >= 1_000 -> "${tokens / 1_000}k"
    else -> tokens.toString()
}

@Composable
private fun Radio(on: Boolean) {
    val t = tint
    Box(
        Modifier.size(22.dp).clip(CircleShape).background(if (on) t.blue else Color.Transparent)
            .then(if (on) Modifier else Modifier.background(Color.Transparent).border1(t.tertiaryLabel)),
        contentAlignment = Alignment.Center,
    ) { if (on) GlyphIcon(Glyph.Check, Color.White, size = IconSize.small, weight = IconStroke.bold) }
}

private fun Modifier.border1(c: Color) = this.border(1.5.dp, c, CircleShape)

@Composable
private fun RadioRow(label: String, on: Boolean, last: Boolean = false, onClick: () -> Unit) {
    val t = tint
    Row(Modifier.fillMaxWidth().clickable(role = Role.RadioButton, onClick = onClick).semantics { selected = on }
        .padding(horizontal = 16.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicText(label, Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.body))
        Radio(on)
    }
    if (!last) Box(Modifier.fillMaxWidth().padding(start = 16.dp).height(0.5.dp).background(t.line))
}

/** "手动输入模型名": a row that opens into a field; the name joins the account's list as the owner's own entry. */
@Composable
private fun TypedModelRow(c: ModelSettingsController, accountId: String, onProblem: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    val problemText = problemTexts()
    if (!open) SettingRow(stringResource(R.string.ma_type_name), icon = Glyph.Pencil, iconTone = IconTone.Gray, last = true, onClick = { open = true })
    else FieldRow(stringResource(R.string.ma_type_name), name, { name = it }, hint = stringResource(R.string.ma_type_hint), last = true, trailing = {
        TextAction(stringResource(R.string.ma_add), null, enabled = name.isNotBlank()) {
            scope.launch {
                val p = c.addTypedModel(accountId, name)
                if (p == null) { name = ""; open = false } else onProblem(problemText(p))
            }
        }
    })
}

@Composable
private fun Legend() {
    val t = tint
    Row(Modifier.padding(start = 16.dp, top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        listOf(Glyph.Eye to R.string.ma_cap_vision, Glyph.Bolt to R.string.ma_cap_tools, Glyph.Sparkle to R.string.ma_cap_think).forEach { (g, l) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                GlyphIcon(g, t.tertiaryLabel, size = IconSize.micro, weight = IconStroke.thin)
                BasicText(stringResource(l), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.caption))
            }
        }
    }
}

// ------------------------------------------------------------------ providers

@Composable
private fun ProvidersPage(s: ModelSettingsUiState, onBack: () -> Unit, go: (MaPage) -> Unit) {
    GroupedPage(stringResource(R.string.ma_providers), onBack) {
        if (s.accounts.isNotEmpty()) Section {
            s.accounts.forEachIndexed { i, a ->
                SettingRow(
                    a.name,
                    sub = listOfNotNull(hostOf(a.baseUrl), a.knownModels.size.takeIf { it > 0 }?.let { stringResource(R.string.ma_count, it) }).joinToString(" · "),
                    value = if (a.needsKey && s.keyPresent[a.id] != true) stringResource(R.string.ma_status_no_key) else null,
                    valueColor = tint.amberInk,
                    leading = { ProviderTile(a.providerId, a.name) },
                    last = i == s.accounts.lastIndex,
                    onClick = { go(MaPage.Detail(a.id)) },
                )
            }
        }
        Section {
            SettingRow(stringResource(R.string.ma_add_provider), icon = Glyph.Plus, last = true, onClick = { go(MaPage.Add) })
        }
    }
}

internal fun hostOf(url: String): String = runCatching { java.net.URI(url).host }.getOrNull()?.removePrefix("www.") ?: url

/** A provider's mark: its initial on its brand colour (no bundled logos, and a letter never pretends to be one). */
@Composable
internal fun ProviderTile(providerId: String?, name: String?, dim: Boolean = false) {
    val t = tint
    val entry = ProviderCatalog.byId(providerId)
    val brand = entry?.brandColor?.let { runCatching { Color(android.graphics.Color.parseColor(it)) }.getOrNull() } ?: t.secondaryLabel
    val letter = (name ?: entry?.nameEn ?: "?").trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
    Box(Modifier.size(28.dp).clip(RoundedCornerShape(Radius.icon)).background(if (dim) t.tertiaryFill else brand).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        BasicText(letter, style = TextStyle(color = if (dim) t.tertiaryLabel else Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold))
    }
}

// ------------------------------------------------------------------ add

@Composable
private fun AddPage(c: ModelSettingsController, onBack: () -> Unit, go: (MaPage) -> Unit, replaceTop: (MaPage) -> Unit) {
    val t = tint
    var custom by rememberSaveableBool(false)
    var query by remember { mutableStateOf("") }
    val clip = LocalClipboardManager.current
    var hint by remember { mutableStateOf<String?>(null) }
    GroupedPage(stringResource(R.string.ma_add_provider), onBack) {
        Spacer(Modifier.height(Space.s))
        Tabs(listOf(stringResource(R.string.ma_tab_pick), stringResource(R.string.ma_tab_custom)), if (custom) 1 else 0) { custom = it == 1 }
        if (custom) { CustomForm(c, onDone = { replaceTop(MaPage.Detail(it)) }); return@GroupedPage }
        SearchBox(query, { query = it }, stringResource(R.string.ma_search_providers))
        Row(Modifier.padding(start = 4.dp, top = 6.dp).clip(RoundedCornerShape(Radius.icon)).clickable(role = Role.Button) {
            val key = clip.getText()?.text?.trim().orEmpty()
            val h = c.suggestProvider(key)
            if (h != null) go(MaPage.AddForm(h.providerId, key)) else hint = if (key.isEmpty()) "empty" else "unknown"
        }.padding(horizontal = 6.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GlyphIcon(Glyph.Key, t.blueText, size = IconSize.small, weight = IconStroke.regular)
            BasicText(stringResource(R.string.ma_paste_key), style = TextStyle(color = t.blueText, fontSize = IosType.footnote, fontWeight = FontWeight.Medium))
        }
        hint?.let { ProblemLine(stringResource(if (it == "empty") R.string.ma_paste_empty else R.string.ma_paste_unknown)) }
        val entries = c.catalog(query.takeIf { it.isNotBlank() }).filter { it.category != ProviderCategory.Custom }
        listOf(ProviderCategory.Subscription, ProviderCategory.Official, ProviderCategory.Aggregator, ProviderCategory.Local).forEach { cat ->
            val group = entries.filter { it.category == cat }
            if (group.isNotEmpty()) Section(stringResource(categoryName(cat))) {
                group.forEachIndexed { i, e ->
                    SettingRow(entryName(e), leading = { ProviderTile(e.id, entryName(e)) }, last = i == group.lastIndex, onClick = { go(MaPage.AddForm(e.id)) })
                }
            }
        }
    }
}

private fun categoryName(c: ProviderCategory) = when (c) {
    ProviderCategory.Subscription -> R.string.ma_cat_subscription
    ProviderCategory.Official -> R.string.ma_cat_official
    ProviderCategory.Aggregator -> R.string.ma_cat_aggregator
    ProviderCategory.Local -> R.string.ma_cat_local
    ProviderCategory.Custom -> R.string.ma_tab_custom
}

@Composable
private fun entryName(e: ProviderEntry): String =
    if (androidx.compose.ui.platform.LocalConfiguration.current.locales[0].language == "zh") e.nameZh else e.nameEn

@Composable
private fun rememberSaveableBool(initial: Boolean) = androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(initial) }

/** A catalogue provider: its address filled in (editable), the key, then save — which also fetches the list. */
@Composable
private fun AddFormPage(c: ModelSettingsController, providerId: String, pastedKey: String, onBack: () -> Unit, onSaved: (String) -> Unit) {
    val entry = ProviderCatalog.byId(providerId) ?: return onBack()
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf(entry.baseUrl) }
    val flavor0 = Providers.spec(providerId).flavor
    val target = targetOf(providerId, flavor0, address)
    // A pasted or typed key is for the address it was given with (R6 P0-2): change the address and it must be
    // typed again for the new one.
    var draft by remember { mutableStateOf(KeyDraft(pastedKey, targetOf(providerId, flavor0, entry.baseUrl))) }
    val key = draft.valueFor(target)
    var saving by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val problemText = problemTexts()
    val bad = stringResource(R.string.ma_problem_address)
    GroupedPage(entryName(entry), onBack) {
        Section(footer = if (entry.needsKey) stringResource(R.string.ma_key_footer) else stringResource(R.string.ma_key_local)) {
            FieldRow(stringResource(R.string.ma_address), address, { address = it }, hint = "https://…", keyboard = KeyboardType.Uri)
            KeyField(key, { draft = KeyDraft(it, target) }, optional = !entry.needsKey)
        }
        if (draft.dropped(target)) ProblemLine(stringResource(R.string.ma_key_for_other_target))
        problem?.let { ProblemLine(it) }
        Spacer(Modifier.height(Space.l))
        MainButton(stringResource(if (saving) R.string.ma_saving else R.string.ma_save_fetch), Modifier.fillMaxWidth(), icon = Glyph.Check, enabled = !saving && address.isNotBlank() && (!entry.needsKey || key.isNotBlank())) {
            saving = true
            scope.launch {
                val r = c.addAccount(providerId, baseUrl = address, key = key.takeIf { it.isNotBlank() })
                saving = false
                r.fold({ onSaved(it.id) }, { e ->
                    problem = (e as? dev.pocketagent.model.ModelSettingsRefusal)?.let { problemText(it.problem) } ?: bad
                })
            }
        }
    }
}

/** 完全自定义: name, protocol, address, key, whether it sees images, an optional first model. */
@Composable
private fun CustomForm(c: ModelSettingsController, onDone: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var flavor by remember { mutableStateOf(ApiFlavor.OpenAi) }
    var address by remember { mutableStateOf("") }
    val target = targetOf(ProviderCatalog.custom.id, flavor, address)
    var draft by remember { mutableStateOf(KeyDraft()) }
    val key = draft.valueFor(target)
    var vision by remember { mutableStateOf(false) }
    var model by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val problemText = problemTexts()
    val bad = stringResource(R.string.ma_problem_address)
    Section {
        FieldRow(stringResource(R.string.ma_name), name, { name = it }, hint = stringResource(R.string.ma_name_hint))
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 12.dp)) {
            BasicText(stringResource(R.string.ma_protocol), style = TextStyle(color = tint.secondaryLabel, fontSize = IosType.footnote))
            Spacer(Modifier.height(6.dp))
            Tabs(listOf(stringResource(R.string.ma_flavor_openai), "Anthropic", "Gemini"), flavor.ordinal) { flavor = ApiFlavor.entries[it] }
        }
        Box(Modifier.fillMaxWidth().padding(start = 16.dp).height(0.5.dp).background(tint.line))
        FieldRow(stringResource(R.string.ma_address), address, { address = it }, hint = "https://llm.example.com/v1", keyboard = KeyboardType.Uri)
        KeyField(key, { draft = KeyDraft(it, target) }, optional = true)
    }
    if (draft.dropped(target)) ProblemLine(stringResource(R.string.ma_key_for_other_target))
    Section {
        SettingRow(stringResource(R.string.ma_sees_images), sub = stringResource(R.string.ma_sees_images_sub), icon = Glyph.Eye, iconTone = IconTone.Gray, chevron = false,
            trailing = { SwitchDot(vision, stringResource(R.string.ma_sees_images)) { vision = !vision } }, onClick = { vision = !vision })
        FieldRow(stringResource(R.string.ma_first_model), model, { model = it }, hint = stringResource(R.string.ma_first_model_hint), last = true)
    }
    problem?.let { ProblemLine(it) }
    Spacer(Modifier.height(Space.l))
    MainButton(stringResource(if (saving) R.string.ma_saving else R.string.ma_save_fetch), Modifier.fillMaxWidth(), enabled = !saving && address.isNotBlank()) {
        saving = true
        scope.launch {
            val r = c.addAccount(ProviderCatalog.custom.id, name = name, baseUrl = address, flavor = flavor, visionDeclared = vision,
                key = key.takeIf { it.isNotBlank() }, model = model.takeIf { it.isNotBlank() })
            saving = false
            r.fold({ onDone(it.id) }, { e -> problem = (e as? dev.pocketagent.model.ModelSettingsRefusal)?.let { problemText(it.problem) } ?: bad })
        }
    }
}

/** Where an address sends requests, as the store would save it ("FLAVOR url"); null while it is not usable yet. */
internal fun targetOf(providerId: String, flavor: ApiFlavor, raw: String): String? {
    val s = raw.trim().takeIf { it.isNotEmpty() && Providers.isUsable(it) } ?: return null
    val url = runCatching { Providers.normalize(Providers.spec(providerId).copy(flavor = flavor), s) }.getOrNull() ?: return null
    return "${flavor.name} $url"
}

/** Same protocol and the same scheme, host, port and path. */
internal fun sameTarget(a: String?, b: String?): Boolean {
    if (a == null || b == null) return false
    val (fa, ua) = a.split(' ', limit = 2)
    val (fb, ub) = b.split(' ', limit = 2)
    return fa == fb && Providers.sameOrigin(ua, ub)
}

/**
 * A key being typed and the target it was typed for (closeout R6 P0-2). It counts — and shows — only while the
 * form still points at that target; typing again binds it to the current one.
 */
internal data class KeyDraft(val key: String = "", val target: String? = null) {
    fun valueFor(now: String?): String = if (key.isNotEmpty() && sameTarget(target, now)) key else ""
    fun dropped(now: String?): Boolean = key.isNotEmpty() && !sameTarget(target, now)
}

@Composable
private fun KeyField(key: String, onChange: (String) -> Unit, optional: Boolean, stored: Boolean = false) {
    val clip = LocalClipboardManager.current
    FieldRow(stringResource(R.string.ma_credential), key, onChange, hint = when {
        stored -> stringResource(R.string.ma_key_stored)
        optional -> stringResource(R.string.ma_key_optional)
        else -> stringResource(R.string.ma_key_hint)
    }, secret = true, last = true, keyboard = KeyboardType.Password, trailing = {
        TextAction(stringResource(R.string.ma_paste), null) { clip.getText()?.text?.trim()?.let(onChange) }
    })
}

// ------------------------------------------------------------------ detail

@Composable
private fun DetailPage(c: ModelSettingsController, s: ModelSettingsUiState, accountId: String, onBack: () -> Unit, go: (MaPage) -> Unit) {
    val t = tint
    val a = s.account(accountId) ?: run { LaunchedEffect(Unit) { onBack() }; return }
    val scope = rememberCoroutineScope()
    var editName by remember { mutableStateOf<String?>(null) }
    var editAddress by remember { mutableStateOf<String?>(null) }
    var editKey by remember { mutableStateOf<String?>(null) }
    // A result belongs to the address and key it was taken with: any change drops it (closeout review P1-5), so a
    // green line from the old origin can never read as the new one's.
    // configEpoch moves with every address or key save, so it drops the old result even when a key replaces a key.
    var probed by remember(a.baseUrl, a.configEpoch, s.keyPresent[a.id]) { mutableStateOf<ModelProbeResult?>(null) }
    // And a result that lands after a save describes the old setup: shown only if it was taken on this one.
    val test = probed?.takeIf { it.accountId == a.id && it.configEpoch == a.configEpoch && it.baseUrl == a.baseUrl && it.modelId == testModelOf(s, a) }
    var testing by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    val problemText = problemTexts()
    val hasKey = s.keyPresent[a.id] == true
    val testModel = testModelOf(s, a)
    GroupedPage(a.name, onBack) {
        Section {
            if (editName == null) SettingRow(stringResource(R.string.ma_name), value = a.name, valueYields = true, onClick = { editName = a.name })
            else FieldRow(stringResource(R.string.ma_name), editName!!, { editName = it }, trailing = {
                TextAction(stringResource(R.string.ma_save), null, enabled = editName!!.isNotBlank()) {
                    scope.launch { c.updateAccount(a.id, name = editName!!.trim())?.let { problem = problemText(it) } ?: run { editName = null } }
                }
            })
            // Another origin takes the key with it in the same save (closeout P0-1): the store refuses a move
            // without one, so the page asks for it right under the address instead of failing on save.
            // A local/no-key account that holds a key moves its key the same way (SMC-T 8ecb5240): the store refuses
            // that move too. For such an account the field may stay empty, which clears the stored key.
            // Compared as the store will save it (closeout R6 P1-2): "…/v1" vs "…" or a full endpoint is the same
            // target and must not ask for — or clear — the key.
            val nextTarget = editAddress?.let { targetOf(a.providerId, a.flavor, it) }
            val moving = editAddress != null && (a.needsKey || hasKey) && nextTarget != null &&
                !sameTarget(nextTarget, targetOf(a.providerId, a.flavor, a.baseUrl))
            // The key typed here belongs to the address it was typed for (R6 P0-2): edit the address again and it
            // is no longer offered for the new one.
            var movingDraft by remember(editAddress == null) { mutableStateOf(KeyDraft()) }
            val movingKey = movingDraft.valueFor(nextTarget)
            if (editAddress == null) SettingRow(stringResource(R.string.ma_address), value = hostOf(a.baseUrl), valueYields = true, onClick = { editAddress = a.baseUrl })
            else {
                FieldRow(stringResource(R.string.ma_address), editAddress!!, { editAddress = it }, keyboard = KeyboardType.Uri, last = moving, trailing = {
                    TextAction(stringResource(R.string.ma_save), null, enabled = !moving || movingKey.isNotBlank() || !a.needsKey) {
                        scope.launch {
                            val key = when { !moving -> null; movingKey.isNotBlank() -> movingKey; !a.needsKey -> ""; else -> null }
                            c.updateAccount(a.id, baseUrl = editAddress, key = key)
                                ?.let { problem = problemText(it) } ?: run { editAddress = null; problem = null }
                        }
                    }
                })
                if (moving) {
                    BasicText(stringResource(R.string.ma_address_needs_key), Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp),
                        style = TextStyle(color = t.amberInk, fontSize = IosType.footnote))
                    KeyField(movingKey, { movingDraft = KeyDraft(it, nextTarget) }, optional = !a.needsKey)
                    if (movingDraft.dropped(nextTarget)) ProblemLine(stringResource(R.string.ma_key_for_other_target))
                }
            }
            // While the address moves, its key field above stands in for this row: two "Key" rows read as two keys.
            if (moving) Unit
            else if (editKey == null) SettingRow(stringResource(R.string.ma_credential),
                value = when { hasKey -> stringResource(R.string.ma_key_stored); !a.needsKey -> stringResource(R.string.ma_key_not_needed); else -> stringResource(R.string.ma_status_no_key) },
                valueColor = if (!hasKey && a.needsKey) t.amberInk else null, last = true, onClick = { editKey = "" })
            else KeyField(editKey!!, { editKey = it }, optional = !a.needsKey, stored = hasKey).also {
                Row(Modifier.fillMaxWidth().padding(end = 8.dp, bottom = 6.dp), horizontalArrangement = Arrangement.End) {
                    // An optional key may be saved empty: that clears it (a key-protected local server that no longer is).
                    TextAction(stringResource(R.string.ma_save), null, enabled = editKey!!.isNotBlank() || (!a.needsKey && hasKey)) {
                        scope.launch { c.updateAccount(a.id, key = editKey)?.let { problem = problemText(it) } ?: run { editKey = null; probed = null } }
                    }
                }
            }
        }
        problem?.let { ProblemLine(it) }
        // Whether it answers: one real request, timed. Not "the key looks valid".
        // From 1.5x the action sits under the words, which otherwise narrowed to a column of 3–4 lines.
        val big = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.5f
        val testAction: @Composable () -> Unit = {
        TextAction(stringResource(if (testing) R.string.ma_testing else if (test == null) R.string.ma_test else R.string.ma_test_again), null,
            enabled = !testing && (testModel.isNotEmpty() || (a.needsKey && !hasKey))) {
            // No key yet: the test could only fail, so the tap asks for the key instead.
            if (a.needsKey && !hasKey) editKey = "" else {
                testing = true
                scope.launch { probed = c.testTools(a.id, testModel); testing = false }
            }
        }
        }
        Section {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    val (dot, line) = when (val r = test) {
                        null -> when {
                            a.needsKey && !hasKey -> t.amber to stringResource(R.string.ma_status_no_key)
                            testModel in a.toolVerifiedModels -> t.green to stringResource(R.string.ma_status_verified)
                            testModel in a.verifiedModels -> t.amber to stringResource(R.string.ma_status_connected)
                            else -> t.tertiaryLabel to stringResource(R.string.ma_status_untested)
                        }
                        else -> when (val v = r.verdict) {
                            is ProbeVerdict.Works -> t.green to stringResource(R.string.ma_test_ok, v.latencyMs)
                            is ProbeVerdict.ToolsFailed -> t.amber to stringResource(
                                if (v.detail == ToolsFailure.NoToolCall) R.string.ma_test_no_tools else R.string.ma_test_bad_tools)
                            is ProbeVerdict.Fails -> t.red to testText(v.result)
                            null -> (r.result as? TestResult.Ok)?.let { t.green to stringResource(R.string.ma_test_ok, it.latencyMs) } ?: (t.red to testText(r.result))
                        }
                    }
                    Row {
                        // On the first line's centre, however many lines the status takes (Gemini UI P0-5).
                        val firstLine = with(androidx.compose.ui.platform.LocalDensity.current) { ((IosType.subheadline.toPx() * 1.3f - 7.dp.toPx()) / 2).coerceAtLeast(0f).toDp() }
                        Box(Modifier.padding(top = firstLine).size(7.dp).clip(CircleShape).background(dot))
                        Spacer(Modifier.width(6.dp))
                        BasicText(line, style = TextStyle(color = t.label, fontSize = IosType.subheadline, lineHeight = IosType.subheadline * 1.3f))
                    }
                    BasicText(stringResource(R.string.ma_test_note, testModel), Modifier.padding(top = 3.dp),
                        style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
                    if (big) Box(Modifier.padding(top = 6.dp)) { testAction() }
                }
                if (!big) testAction()
            }
        }
        val fetch = s.fetch(a.id)
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = Space.xl, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(stringResource(R.string.ma_models_header, a.knownModels.size), Modifier.weight(1f), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
            TextAction(stringResource(if (fetch == ModelFetch.Loading) R.string.ma_refreshing else R.string.ma_refresh), Glyph.Retry, enabled = fetch != ModelFetch.Loading) {
                scope.launch { c.fetchModels(a.id) }
            }
        }
        FetchLine(fetch, a)
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.group)).background(t.card)) {
            SettingRow(stringResource(R.string.ma_auto_refresh), sub = stringResource(R.string.ma_auto_refresh_sub), icon = Glyph.Retry, iconTone = IconTone.Gray, chevron = false,
                trailing = { SwitchDot(a.autoRefreshDaily, stringResource(R.string.ma_auto_refresh)) { scope.launch { c.updateAccount(a.id, autoRefreshDaily = !a.autoRefreshDaily) } } },
                onClick = { scope.launch { c.updateAccount(a.id, autoRefreshDaily = !a.autoRefreshDaily) } })
            val inRoles = (listOfNotNull(s.roles.main, (s.roles.vision as? RoleChoice.Model)?.ref) + s.roles.mainFallbacks)
                .filter { it.accountId == a.id }.map { it.modelId }
            (inRoles + a.knownModels).distinct().take(maxOf(3, inRoles.distinct().size)).forEach { m ->
                val ref = ModelRef(a.id, m)
                val tag = when {
                    s.roles.main == ref -> stringResource(R.string.ma_role_main)
                    s.roles.usesVision(ref) -> stringResource(R.string.ma_role_vision)
                    ref in s.roles.mainFallbacks -> stringResource(R.string.ma_role_fallback, s.roles.mainFallbacks.indexOf(ref) + 1)
                    else -> null
                }
                SettingRow(m, value = tag, valueColor = t.blueText, onClick = { go(MaPage.Pick(Role4.Main, a.id)) })
            }
            SettingRow(stringResource(R.string.ma_see_all, a.knownModels.size), last = true, onClick = { go(MaPage.Pick(Role4.Main, a.id)) })
        }
        Spacer(Modifier.height(Space.xl))
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.group)).background(t.card).clickable(role = Role.Button) {
            confirmDelete = true
        }.padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
            // Audit rule (tt 12-02): a destructive action is still a button, not red text floating on a card.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                GlyphIcon(Glyph.Cross, t.red, size = IconSize.small, weight = IconStroke.regular)
                BasicText(stringResource(R.string.ma_delete), style = TextStyle(color = t.red, fontSize = IosType.body))
            }
        }
        if (confirmDelete) {
            ConfirmCard(
                title = stringResource(R.string.ma_delete),
                body = a.name,
                confirm = stringResource(R.string.ma_delete_confirm),
                cancel = stringResource(R.string.cancel),
                onConfirm = {
                    confirmDelete = false
                    scope.launch { c.removeAccount(a.id) }
                },
                onCancel = { confirmDelete = false },
            )
        }
    }
}

@Composable
private fun FetchLine(f: ModelFetch, a: ProviderAccount) {
    val t = tint
    val text = when (f) {
        ModelFetch.Loading -> stringResource(R.string.ma_fetching)
        is ModelFetch.Failed -> stringResource(R.string.ma_fetch_failed, failureText(f.cause), f.previousCount)
        is ModelFetch.Ok -> stringResource(R.string.ma_fetched_now, f.count)
        ModelFetch.Idle -> a.fetchedAtMs?.let { stringResource(R.string.ma_fetched_at, ago(it)) }
    } ?: return
    BasicText(text, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
        style = TextStyle(color = if (f is ModelFetch.Failed) t.amberInk else t.secondaryLabel, fontSize = IosType.footnote))
}

@Composable
private fun ago(at: Long): String {
    val min = ((System.currentTimeMillis() - at) / 60_000).coerceAtLeast(0)
    return when {
        min < 1 -> stringResource(R.string.ma_ago_now)
        min < 60 -> stringResource(R.string.ma_ago_min, min.toInt())
        min < 60 * 24 -> stringResource(R.string.ma_ago_hour, (min / 60).toInt())
        else -> stringResource(R.string.ma_ago_day, (min / 60 / 24).toInt())
    }
}

// ------------------------------------------------------------------ small parts

@Composable
private fun TextAction(label: String, glyph: Glyph?, enabled: Boolean = true, onClick: () -> Unit) {
    dev.pocketagent.appui.ui.kit.MiodoActionPill(
        text = label,
        onClick = onClick,
        tone = dev.pocketagent.appui.ui.kit.ActionPillTone.Tinted,
        icon = glyph,
        enabled = enabled,
    )
}

@Composable
private fun SearchBox(value: String, onChange: (String) -> Unit, hint: String) {
    val t = tint
    Row(Modifier.padding(top = Space.m).fillMaxWidth().height(40.dp).clip(RoundedCornerShape(Radius.image)).background(t.tertiaryFill).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        GlyphIcon(Glyph.Search, t.tertiaryLabel, size = IconSize.medium, weight = IconStroke.regular)
        Spacer(Modifier.width(8.dp))
        SoftField(value, onChange, Modifier.weight(1f).semantics { contentDescription = hint }, hint = hint,
            textStyle = TextStyle(color = t.label, fontSize = IosType.body),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
    }
}

/** A two- or three-way switch: the chosen one a white pill on a grey track. */
@Composable
/** A segment's word; the chosen one carries a Lucide check so no option is a bare word. */
@Composable
internal fun SegmentLabel(text: String, on: Boolean, ink: Color, fontSize: androidx.compose.ui.unit.TextUnit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        if (on) GlyphIcon(Glyph.Check, ink, size = IconSize.micro, weight = IconStroke.bold)
        BasicText(text, maxLines = 1, style = TextStyle(color = ink, fontSize = fontSize, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal))
    }
}

@Composable
internal fun Tabs(labels: List<String>, selectedIndex: Int, onSelect: (Int) -> Unit) {
    val t = tint
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.image)).background(t.tertiaryFill).padding(2.dp)) {
        labels.forEachIndexed { i, l ->
            val on = i == selectedIndex
            Box(Modifier.weight(1f).height(32.dp).clip(RoundedCornerShape(Radius.icon)).background(if (on) t.card else Color.Transparent)
                .clickable(role = Role.Tab) { onSelect(i) }.semantics { selected = on }, contentAlignment = Alignment.Center) {
                SegmentLabel(l, on, if (on) t.label else t.secondaryLabel, IosType.subheadline)
            }
        }
    }
}

/**
 * Vision requests (`phone_describe`, `phone_find_visually`) default to `reasoning_effort = "none"` when [level] is null
 * or `"none"`. Any non-off explicit level enables reasoning and can make screenshot lookups much slower or time out.
 */
internal fun isVisionSlowReasoningLevel(level: String?): Boolean {
    val clean = level?.trim()?.lowercase()
    return !clean.isNullOrEmpty() && clean != dev.pocketagent.model.ReasoningOptions.OFF
}

@Composable
private fun ProblemLine(text: String) {
    BasicText(text, Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp), style = TextStyle(color = tint.red, fontSize = IosType.footnote))
}

@Composable
private fun problemTexts(): (ModelSettingsProblem) -> String {
    val ctx = LocalContext.current
    return { p ->
        ctx.getString(when (p) {
            ModelSettingsProblem.UnknownAccount -> R.string.ma_problem_account
            ModelSettingsProblem.UnknownModel -> R.string.ma_problem_model
            ModelSettingsProblem.BadAddress -> R.string.ma_problem_address
            ModelSettingsProblem.BadName -> R.string.ma_problem_name
            ModelSettingsProblem.KeyEmpty -> R.string.ma_problem_key_empty
            ModelSettingsProblem.KeyBadCharacters -> R.string.ma_problem_key_chars
            ModelSettingsProblem.KeyTooLong -> R.string.ma_problem_key_long
            ModelSettingsProblem.KeyNotSaved, ModelSettingsProblem.NotSaved -> R.string.ma_problem_not_saved
        })
    }
}

@Composable
private fun failureText(f: ProbeFailure): String = stringResource(when (f) {
    ProbeFailure.BadKey -> R.string.ma_fail_key
    ProbeFailure.NotFound -> R.string.ma_fail_not_found
    ProbeFailure.RateLimited -> R.string.ma_fail_rate
    ProbeFailure.NoCredit -> R.string.ma_fail_credit
    ProbeFailure.Network -> R.string.ma_fail_network
    ProbeFailure.Timeout -> R.string.ma_fail_timeout
    ProbeFailure.Tls -> R.string.ma_fail_tls
    ProbeFailure.Malformed -> R.string.ma_fail_malformed
    ProbeFailure.Stale -> R.string.ma_fail_stale
    is ProbeFailure.Unexpected -> R.string.ma_fail_other
})

/** The model the detail page tests: the main one when it lives here, else the first this account lists. */
private fun testModelOf(s: ModelSettingsUiState, a: ProviderAccount): String =
    s.roles.main?.takeIf { it.accountId == a.id }?.modelId ?: a.knownModels.firstOrNull().orEmpty()

@Composable
private fun testText(r: TestResult): String = when (r) {
    is TestResult.Ok -> stringResource(R.string.ma_test_ok, r.latencyMs)
    TestResult.BadKey -> failureText(ProbeFailure.BadKey)
    TestResult.NotFound -> failureText(ProbeFailure.NotFound)
    TestResult.RateLimited -> failureText(ProbeFailure.RateLimited)
    TestResult.NoCredit -> failureText(ProbeFailure.NoCredit)
    TestResult.Network -> failureText(ProbeFailure.Network)
    TestResult.Timeout -> failureText(ProbeFailure.Timeout)
    TestResult.Tls -> failureText(ProbeFailure.Tls)
    else -> failureText(ProbeFailure.Unexpected(0))
}
