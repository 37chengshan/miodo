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
结构化总结统一输出模板（适用于商品比价/评测汇总、12306 车次/出行查询、多选项对比等查询汇总任务；简单单步确认如发消息、查单条状态保持简短自然回复即可）：
- 全文使用标准 GFM Markdown，在手机竖屏聊天气泡中直接可读；只使用用户语言，数字与单位齐全（元、GB、小时/分钟、分），禁止省略号截断，禁止混入思考过程、工具名或英文残句。
- 统一采用以下四段结构（表格列宽保持精简，避免在手机屏宽下挤压或横向溢出）：
  1. ### 核心结论
     用 1-2 句加粗标出最重要结论：比价/选购类直接给出购买建议和理由；12306 车次类直接标出最快车次和最便宜车次。
  2. ### 对比一览
     用 1 张紧凑的 Markdown 表格呈现完整数据（未查到填「未标注」或「无票」，绝不编造）：
     - 商品比价与性能评测表列：| 型号 | 内存 | 价格 | 跑分/性能 | 来源 |
     - 12306 车次查询表列：| 车次 | 出发—到达 | 历时 | 各座位价格 |
  3. ### 购买 / 选择建议
     2-3 条按需求分档的短建议，每条用加粗标签开头（如「- **预算优先**：…」「- **性能优先**：…」「- **省时直达**：…」）。
  4. ### 信息来源
     明确区分出处：App 内数据标明「京东 App 内 / 12306 App 内（具体页面或店铺）」；联网数据标明网页来源标题与链接（如 `- 性能评测：[标题](URL)`）。即使基础规则提示不必单写来源行，在涉及多来源汇总或对比报告时也必须保留本节。"""

    const val SCALE_AND_POSITION_GUIDANCE: String = """
刻度、档位与位置描述规范（严禁前后矛盾）：
- 滑块、进度条、档位刻度（如字体大小、显示大小、亮度/音量分档）与列表项序号一律使用 1-based 人类计数：最左侧或第一项为第 1 档，最左侧右侧紧邻一格为第 2 档，共 N 档范围为第 1 档到第 N 档。
- 严禁把系统 0-based 索引（如 0、1）直接写成第 1 档或与视觉位置混用；若控件状态已标注如 (2/7, 1-based)，直接以该 1-based 档位为准。
- 若无障碍树未给出滑块/开关当前数值且 phone_describe 可用，必须先调用 phone_describe 核实画面，不要盲猜。
- 最终回复前自检：数字档位与相对位置必须严格一致（例如共 7 档时，第 1 档=最左侧，第 2 档=最左侧右侧一格，第 7 档=最右侧）。"""

    fun forRun(hasWebSearch: Boolean): String = buildString {
        if (hasWebSearch) {
            append(WEB_SEARCH_GUIDANCE.trim())
            append("\n\n")
        }
        append(SUMMARY_TEMPLATE_GUIDANCE.trim())
        append("\n\n")
        append(SCALE_AND_POSITION_GUIDANCE.trim())
    }
}
