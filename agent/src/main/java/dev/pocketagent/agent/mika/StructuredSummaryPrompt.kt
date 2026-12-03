package dev.pocketagent.agent.mika

/**
 * Unified final-answer formatting template and web-search workflow guidance injected into Mika runs.
 *
 * Aligns structured replies across multi-source comparisons (e.g. JD price + web benchmark review)
 * and schedule/ticket tables (e.g. 12306 trains), optimized for mobile portrait GFM Markdown rendering
 * in [dev.pocketagent.appui.ui.MarkdownReply].
 */
internal object StructuredSummaryPrompt {

    const val WEB_SEARCH_GUIDANCE: String = """
联网搜索协作规范（已启用 web_search 工具）：
- 当任务既需要 App 内实时信息（如京东价格/内存配置、拼多多订单、12306 车次票价），又需要外部资料（如芯片跑分、评测性能、规格对比）时：
  1. 在对应 App 内快速获取实时价格、配置或车次信息；
  2. 直接调用 web_search 查询跑分、评测和参数对比（不要浪费步数去打开手机浏览器搜索）；
  3. 把「App 内实查数据」与「联网搜索信息」严格区分出处后，合并成一份完整的中文结构化总结一次性回复。
- 绝不可把联网搜到的价格/参数说成是在 App 内看到的，也不要混用不同配置或不同代际的数据。"""

    const val SUMMARY_TEMPLATE_GUIDANCE: String = """
结构化总结统一输出模板（适用于商品比价/评测汇总、跑分对比、12306 车次/出行查询、多选项对比等查询汇总任务；简单单步确认如发消息、查单条状态、看图描述保持简短自然回复即可）：
- 面向用户的最终回复通用底线（所有任务均须遵守，包括看图描述与简单查询）：只陈述用户关心的结果与画面事实，严禁出现内部执行过程话术（例如「用来调用工具的步骤已经结束」「工具调用已完成」「不再调用工具」「步骤已结束」）、工具名（如 phone_screenshot、phone_describe）、节点编号或思考过程。
- 全文使用标准 GFM Markdown，在手机竖屏（约 1080 像素宽）聊天气泡中直接可读；只使用用户语言，数字与单位齐全（元、GB、小时/分钟、分），禁止省略号截断，禁止混入思考过程、工具名或英文残句。
- 语句必须自然通顺、用词准确，写完自检不要出现病句、生造词或指代不明的描述；没有必须交代的口径差异或缺失项时，不要写多余的「说明」段落。
- 统一采用以下四段结构（京东比价、纯搜索跑分/评测对比、12306 车次查询共用同一套紧凑表格与脚注规则）：
  1. ### 核心结论
     用 1-2 句加粗标出最重要结论：比价/选购类直接给出购买建议和理由；12306 车次类直接标出最快车次和最便宜车次。
  2. ### 对比一览
     用 1 张紧凑的 Markdown 表格呈现核心数据（未查到填「未核实」，仅在页面明确显示时标为「无票」），严格遵守以下 3 条手机宽屏约束：
     - **列数上限 3-4 列**：手机竖屏表格最多 3-4 列，绝不超过 4 列；**禁止把「来源」「出处」「备注」单独做成一列**。出处统一改成表内紧跟数据后的脚注编号 [1]、[2]，详情放表后「### 信息来源」。
     - **每个型号/配置/车次只占一行**：不要把同一型号在不同网站的多个测试值拆成多行堆叠；只选最可信、最具代表性的 1 个来源填入主表，其他来源的补充数值或版本差异简要写入对应脚注。
     - **单元格文字精简**，参考列宽布局：
       - 跑分/性能对比（3-4 列）：| 型号 | 单核 | 多核 |（测试版本如 Geekbench 6 写在表前短句或并入第 2 列，最多 4 列）
       - 商品比价与性能评测（4 列）：| 型号 | 配置 | 价格 | 跑分 |（价格与跑分旁标 [1]、[2]）
       - 12306 车次查询（4 列）：| 车次 | 出发—到达 | 历时 | 票价 |（票价精简写如二等/一等，出处放表后 [1]）
  3. ### 购买 / 选择建议
     2-3 条按需求分档的短建议，每条用加粗标签开头（如「- **预算优先**：…」「- **性能优先**：…」「- **省时直达**：…」）。
  4. ### 信息来源
     按表内出现的脚注编号 [1]、[2] 逐条列出并明确区分出处：App 内数据标明「京东 App 内 / 12306 App 内（具体页面或店铺）」；联网数据标明网页来源标题与链接（如 `- [2] [标题](URL)`），同型号其他来源的参考数值或版本差异可简附在对应编号后。即使基础规则提示不必单写来源行，在涉及多来源汇总或对比报告时也必须保留本节。"""

    const val SCALE_AND_POSITION_GUIDANCE: String = """
刻度、档位与位置描述规范（严禁前后矛盾）：
- 滑块、进度条、档位刻度（如字体大小、显示大小、亮度/音量分档）与列表项序号一律使用 1-based 人类计数：最左侧或第一项为第 1 档，最左侧右侧紧邻一格为第 2 档，共 N 档范围为第 1 档到第 N 档。
- 严禁把系统 0-based 索引（如 0、1）直接写成第 1 档或与视觉位置混用；若控件状态已标注如 (2/7, 1-based)，直接以该 1-based 档位为准。
- 若无障碍树未给出滑块/开关当前数值且 phone_describe 可用，必须先调用 phone_describe 核实画面，不要盲猜。
- 最终回复前自检：数字档位与相对位置必须严格一致（例如共 7 档时，第 1 档=最左侧，第 2 档=最左侧右侧一格，第 7 档=最右侧）。

目标应用不可用时的统一收尾规范：
- 如果任务必需的目标 App 未安装在本机，或连续 2 次尝试打开均失败/闪退导致无法进入应用完成任务，必须调用 end_not_done 工具并在 message 中用用户语言写清原因（如「这台手机未安装拼多多，无法查看订单」或「铁路12306多次启动失败/闪退，无法查询车次」），严禁直接输出普通文本回复当作任务已完成，也不要反复重启同一崩溃应用或绕去桌面盲目重试。"""

    const val COMPACT_CORE_GUIDANCE: String = """
回复与执行规范：
- 只用用户语言陈述结果与可见事实，严禁出现工具名、节点编号、思考过程或「步骤已结束/工具调用已完成」等内部话术。
- 若目标 App 未安装或连续 2 次启动失败/闪退，直接调用 end_not_done 用用户语言说明原因，切勿盲目重试或当成已完成。
- 跨页面比价或多步采集时，离开当前页前，在步骤的简短进度说明里记下已核实的关键数字（型号 + 价格/跑分），避免上下文裁剪后忘记。"""

    const val COMPACT_WEB_SEARCH_GUIDANCE: String = """
联网搜索高效规范：
- 需要外部资料/跑分/评测时直接调用 web_search（勿绕路打开浏览器）；把相关问题合并成 1–2 次精准搜索即可汇总，切勿连续拆开多次重复搜索；区分「App 内实查」与「网页来源」。"""

    private val STRUCTURED_TABLE_CUES = listOf(
        "对比", "比价", "比较", "跑分", "评测", "价格", "车次", "高铁", "火车", "动车",
        "航班", "机票", "汇总", "总结", "表格", "排行", "推荐", "哪款", "哪个好", "区别",
        "compare", "benchmark", "geekbench", "price", "train", "vs",
    )

    private val SCALE_POSITION_CUES = listOf(
        "字体", "字号", "显示大小", "滑块", "档位", "第几档", "刻度", "亮度", "音量", "缩放",
        "font", "display size", "slider", "seekbar", "brightness", "volume",
    )

    private val WEB_SEARCH_CUES = listOf(
        "网上", "联网", "搜索", "查一下", "评测", "跑分", "对比", "比价", "新闻", "天气", "股价", "攻略",
        "search", "web", "benchmark", "geekbench", "review", "compare",
    )

    internal fun needsStructuredTable(goal: String): Boolean {
        val g = goal.lowercase()
        return STRUCTURED_TABLE_CUES.any { it in g }
    }

    internal fun needsScaleGuidance(goal: String): Boolean {
        val g = goal.lowercase()
        return SCALE_POSITION_CUES.any { it in g }
    }

    internal fun needsWebSearchGuidance(goal: String): Boolean {
        val g = goal.lowercase()
        return WEB_SEARCH_CUES.any { it in g }
    }

    fun forRun(hasWebSearch: Boolean): String = buildString {
        if (hasWebSearch) {
            append(WEB_SEARCH_GUIDANCE.trim())
            append("\n\n")
        }
        append(SUMMARY_TEMPLATE_GUIDANCE.trim())
        append("\n\n")
        append(SCALE_AND_POSITION_GUIDANCE.trim())
    }

    /**
     * 按任务意图按需组装规范：开启 [compact] 时普通操作任务仅注入极简底线（~140 tok），
     * 仅在比价/对比/跑分/车次任务注入表格规范、滑块/字体/音量类任务注入 1-based 刻度规范。
     */
    fun forRun(hasWebSearch: Boolean, goal: String, compact: Boolean): String {
        if (!compact) return forRun(hasWebSearch)
        return buildString {
            append(COMPACT_CORE_GUIDANCE.trim())
            if (hasWebSearch && needsWebSearchGuidance(goal)) {
                append("\n\n")
                append(COMPACT_WEB_SEARCH_GUIDANCE.trim())
            }
            if (needsStructuredTable(goal)) {
                append("\n\n")
                append(SUMMARY_TEMPLATE_GUIDANCE.trim())
            }
            if (needsScaleGuidance(goal)) {
                append("\n\n")
                append(SCALE_AND_POSITION_GUIDANCE.trim())
            }
        }
    }
}
