package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.fail
import com.wangzan101.mika.core.tool.okObj
import com.wangzan101.mika.core.tool.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

/**
 * 延迟加载工具组与长规则手册（类 Claude Code `ToolSearch` / `defer_loading` + Skill 渐进披露）：
 * - 首轮只给模型一张极简 1 行索引，不塞低频工具 schema 和长篇规则文档；
 * - 模型按需调用 `load_tool_guide(topic=...)` 时，动态激活对应延迟工具的完整 schema，并在工具结果中返回完整说明/规则。
 */
data class DeferredToolGroup(
    val id: String,
    val summary: String,
    val tools: Set<String>,
)

data class OnDemandGuide(
    val id: String,
    val summary: String,
    val content: () -> String,
)

class DeferredCatalog(
    val groups: List<DeferredToolGroup> = DEFAULT_GROUPS,
    val guides: List<OnDemandGuide> = DEFAULT_GUIDES,
    val activate: (Set<String>) -> Set<String> = { emptySet() },
    val activeDeferred: () -> Set<String> = { emptySet() },
    val describeTool: (String) -> String? = { name -> runCatching { Prompts.tool(name) }.getOrNull() },
) {
    /** 当前仍处于延迟未展开状态的工具名集合。 */
    fun hiddenTools(): Set<String> {
        val loaded = activeDeferred()
        return groups.flatMap { it.tools }.filterTo(LinkedHashSet()) { it !in loaded }
    }

    /** 发给模型首轮系统提示词的极简 1 行目录（仅列名称与一行用途，每项 ~15-25 token）。 */
    fun renderIndex(availableTools: Set<String>): String {
        val visibleGroups = groups.mapNotNull { g ->
            val kept = g.tools.filter { it in availableTools }
            if (kept.isEmpty()) null else "- `${g.id}` (${kept.joinToString(",")}): ${g.summary}"
        }
        val visibleGuides = guides.map { g -> "- `${g.id}`: ${g.summary}" }
        if (visibleGroups.isEmpty() && visibleGuides.isEmpty()) return ""
        return buildString {
            append("## On-Demand Tools & Guides (`load_tool_guide`)\n")
            append("Core tools (launch/observe/tap/type/scroll/back) cover normal UI tasks. Extra tools/guides are deferred; call `load_tool_guide(topic=\"...\")` ONLY when genuinely needed:\n")
            visibleGroups.forEach { append(it).append('\n') }
            visibleGuides.forEach { append(it).append('\n') }
        }.trimEnd()
    }

    fun resolveGroup(topic: String): DeferredToolGroup? {
        val q = topic.trim().lowercase()
        return groups.firstOrNull { it.id.equals(q, ignoreCase = true) }
            ?: groups.firstOrNull { g -> g.tools.any { it.equals(q, ignoreCase = true) } }
    }

    fun resolveGuide(topic: String): OnDemandGuide? {
        val q = topic.trim().lowercase()
        return guides.firstOrNull { it.id.equals(q, ignoreCase = true) || it.id.removePrefix("guide:").equals(q, ignoreCase = true) }
    }

    companion object {
        val DEFAULT_GROUPS: List<DeferredToolGroup> = listOf(
            DeferredToolGroup(
                id = "alarm_timer",
                summary = "set/view alarms or timers via Android Clock intent",
                tools = setOf("phone_set_alarm", "phone_set_timer", "phone_show_alarms"),
            ),
            DeferredToolGroup(
                id = "calendar",
                summary = "create calendar events directly",
                tools = setOf("phone_add_calendar_event"),
            ),
            DeferredToolGroup(
                id = "advanced_input",
                summary = "long press, custom swipe/gesture, clear text, hardware key, or share text",
                tools = setOf("phone_long_press", "phone_swipe", "phone_clear_text", "phone_press_key", "phone_gesture", "phone_share_text"),
            ),
            DeferredToolGroup(
                id = "advanced_read",
                summary = "query/find/extract/collect large trees, read dialogs, or wait for UI state",
                tools = setOf("phone_query", "phone_find", "phone_extract", "phone_collect", "phone_dialog", "phone_wait", "phone_list_elements"),
            ),
            DeferredToolGroup(
                id = "screen_visual",
                summary = "take raw screenshot, diagnose blank/blocked screen, or recall past screens",
                tools = setOf("phone_screenshot", "phone_diagnose", "view_past_screens"),
            ),
            DeferredToolGroup(
                id = "knowledge_memory",
                summary = "search/read app guides, personal skills, user memory, or prior run history",
                tools = setOf("knowledge_search", "knowledge_read", "skill_search", "skill_read", "skill_save", "memory_search", "memory_save", "memory_edit", "history_read"),
            ),
        )

        val DEFAULT_GUIDES: List<OnDemandGuide> = listOf(
            OnDemandGuide(
                id = "guide:phone_full",
                summary = "full Android screen operation manual (OCR, dialogs, multi-profile apps, blockers)",
                content = { Prompts.capability("phone") },
            ),
            OnDemandGuide(
                id = "guide:handover_safety",
                summary = "detailed handover, login wall, CAPTCHA, and payment confirmation rules",
                content = { Prompts.capability("handover") },
            ),
        )
    }
}

/**
 * 按需加载延迟工具与详细说明的元工具（类似 Claude Code `ToolSearch` / Skill 加载）。
 * 只在开启 `compactContext` 且存在延迟工具或按需指南时暴露。
 */
internal object LoadToolGuide : AgentTool {
    override val name = "load_tool_guide"
    override val verb = Verb.KnowledgeRead
    override val label = "加载工具说明"
    override val risk = Risk.Read

    override fun available(ctx: ToolContext): Boolean =
        ctx.config.compactContext && (ctx.config.deferredTools.isNotEmpty() || ctx.config.extraGuides.isNotEmpty())

    override fun offered(ctx: ToolContext): Boolean =
        ctx.config.compactContext && ctx.deferredCatalog != null

    override val def = ToolDef(
        name = name,
        description = "Load a deferred tool group's full schema or a detailed guide on demand (pass a group id, tool name, or guide id from the On-Demand index).",
        props = mapOf(
            "topic" to str("Group id (e.g. alarm_timer, advanced_input, advanced_read, knowledge_memory), exact deferred tool name, or guide id (e.g. guide:phone_full). Comma-separated supported."),
        ),
        required = listOf("topic"),
    )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val catalog = ctx.deferredCatalog ?: return fail("unavailable", "No on-demand tool catalog configured.")
        val raw = a.str("topic", max = 200)?.trim().orEmpty()
        if (raw.isEmpty()) return fail("invalid_arguments", "topic is required")
        val topics = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val activated = linkedSetOf<String>()
        val docs = mutableListOf<String>()
        val missing = mutableListOf<String>()

        for (t in topics) {
            val exactTool = catalog.groups.asSequence().flatMap { it.tools.asSequence() }.firstOrNull { it.equals(t, ignoreCase = true) }
            if (exactTool != null) {
                activated += catalog.activate(setOf(exactTool))
                val desc = catalog.describeTool(exactTool)?.let(::briefDoc)
                docs += buildString {
                    append("## Tool: ").append(exactTool).append(" (activated; full schema available next turn)\n")
                    if (desc != null) append("### ").append(exactTool).append('\n').append(desc)
                }
                continue
            }
            val group = catalog.resolveGroup(t)
            if (group != null) {
                val newly = catalog.activate(group.tools)
                activated += newly
                val toolNames = group.tools.sorted()
                val toolDocs = toolNames.mapNotNull { tn ->
                    catalog.describeTool(tn)?.let { d -> "### $tn\n${briefDoc(d)}" }
                }
                docs += buildString {
                    append("## Tool Group: ").append(group.id).append(" (activated: ").append(toolNames.joinToString(", ")).append("; schemas active next turn)\n")
                    if (toolDocs.isNotEmpty()) append(toolDocs.joinToString("\n"))
                }
                continue
            }
            val guide = catalog.resolveGuide(t)
            if (guide != null) {
                docs += "## Guide: ${guide.id}\n${guide.content()}"
                continue
            }
            missing += t
        }

        if (docs.isEmpty()) {
            return fail("not_found", "Unknown topic(s): ${missing.joinToString(", ")}. Available groups: ${catalog.groups.joinToString { it.id }}; guides: ${catalog.guides.joinToString { it.id }}.")
        }
        return ToolExecution(okObj {
            put("loaded", JsonArray(topics.filter { it !in missing }.map(::JsonPrimitive)))
            if (activated.isNotEmpty()) put("activatedTools", JsonArray(activated.map(::JsonPrimitive)))
            if (missing.isNotEmpty()) put("notFound", JsonArray(missing.map(::JsonPrimitive)))
            put("guide", docs.joinToString("\n\n"))
        })
    }

    private fun briefDoc(raw: String): String {
        val clean = raw.replace(Regex("\\s+"), " ").trim()
        if (clean.length <= 140) return clean
        val dot = clean.indexOf(". ").takeIf { it in 24..140 }
        return if (dot != null) clean.substring(0, dot + 1) else clean.take(139).trimEnd() + "…"
    }
}
