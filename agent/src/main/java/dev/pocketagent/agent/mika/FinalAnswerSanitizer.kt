package dev.pocketagent.agent.mika

/**
 * Strips leaked agent-internal execution chatter (such as notices that tool-calling steps have ended,
 * no further tool calls will be made, or raw internal tool identifiers) from the model's final
 * user-facing reply while preserving all factual content, legitimate mentions of "tools"/"steps" in
 * app names or instructions, and Markdown formatting (headings, tables, lists, links, fenced code).
 */
internal object FinalAnswerSanitizer {

    private val FENCE_LINE = Regex("""^\s*```""")
    private val LIST_PREFIX = Regex("""^(\s*(?:[-*+]|\d+[.)])\s+)(.*)$""")

    /** Fast pre-filter so normal user-facing lines bypass sentence/clause splitting untouched. */
    private val SUSPECT_HINT = Regex(
        """工具|步骤|步数|最终回答|最终回复|最终总结|tool|steps?\b|end_not_done|phone_[a-z_]+|mika_[a-z_]+|web_search|ask_user|hand_to_user|request_confirmation|view_past_screens|view_user_screen|do_steps|handle_obstacle|history_read""", // i18n-allow: internal meta-chatter sanitizer regex, not user-facing copy
        RegexOption.IGNORE_CASE,
    )

    private val BRACKETED_NOTE = Regex("""[（(]([^（）()]{1,80})[)）]""")

    private const val INTERNAL_TOOL_NAMES =
        """(?:phone|mika|web)_[a-z_]+|end_not_done|ask_user|hand_to_user|request_confirmation|view_past_screens|view_user_screen|do_steps|handle_obstacle|history_read|knowledge_(?:read|search)|memory_(?:save|update|delete|search)|skill_(?:save|read|search)"""

    private val INLINE_TOOL_CALL_PHRASE = Regex(
        """(?:通过|经由|使用|调用了?|执行了?)\s*`?(?:$INTERNAL_TOOL_NAMES)`?\s*(?:工具)?(?:来|去|进行)?\s*""", // i18n-allow: internal meta-chatter sanitizer regex, not user-facing copy
        RegexOption.IGNORE_CASE,
    )

    private val LEADING_FILLER = Regex(
        """^(?:因此|所以|综上|至此|目前|现在|当前|另外|此外|顺便说明|说明|注|注意|提示|总结一下|总的来说|好了|那么)[：:，,\s]*""", // i18n-allow: internal meta-chatter sanitizer regex, not user-facing copy
    )

    private val TRAILING_PARTICLE = Regex(
        """[\s了啦呢哦喔呀吧]+$""", // i18n-allow: internal meta-chatter sanitizer regex, not user-facing copy
    )

    /**
     * Whole-clause matchers for leaked internal execution/tool-calling meta-commentary.
     * Anchored on full clause text (after stripping optional transition connectors) so ordinary
     * user-facing phrases like 「开发者工具已关闭」 or 「按以下步骤操作」 are never touched.
     */
    private val INTERNAL_CLAUSE_PATTERNS: List<Regex> = listOf(
        // e.g. 「用来调用工具的步骤已经结束」「本次工具调用流程已完成」「所有调用工具的操作已停止」
        Regex("""^(?:我|助手|系统)?(?:用来|用于|本次|当前|此次|所有|全部|以上|上述|后续)?(?:调用(?:任何|其他|更多)?工具|工具调用|执行工具)(?:的)?(?:步骤|过程|流程|阶段|操作|环节)?(?:现|现在|目前)?(?:已经|已|均已)?(?:全部)?(?:结束|完成|停止|关闭|终止)$"""), // i18n-allow: internal meta-chatter sanitizer regex, not user-facing copy
        // e.g. 「不再调用任何工具」「无需再调用其他工具」「已经停止使用工具」
        Regex("""^(?:我|助手|系统)?(?:现|现在|目前)?(?:已经|已)?(?:不再|无需|不需要|不必|停止|结束)(?:继续|再)?(?:调用|使用|执行)(?:任何|其他|更多|其余|额外)?工具$"""), // i18n-allow: internal meta-chatter sanitizer regex, not user-facing copy
        // e.g. 「工具步骤已经结束」「执行步骤已全部完成」「当前步数已用完」
        Regex("""^(?:以上|上述|当前|本次|此次|所有|全部)?(?:工具|调用|执行|操作|任务|内部)(?:的)?(?:步骤|步数|流程|循环)(?:现|现在|目前)?(?:已经|已|均已)?(?:全部)?(?:结束|完成|停止|用完|耗尽|达到上限)$"""), // i18n-allow: internal meta-chatter sanitizer regex, not user-facing copy
        // e.g. 「不再执行任何后续工具步骤」
        Regex("""^(?:我|助手|系统)?(?:现|现在|目前)?(?:不再|无需|不需要|停止)(?:继续|再)?执行(?:任何|其他|后续|更多)?(?:工具|操作)?步骤$"""), // i18n-allow: internal meta-chatter sanitizer regex, not user-facing copy
        // e.g. 「工具已关闭」「所有工具现已关闭」 (anchored so 「开发者工具已关闭」 will NOT match)
        Regex("""^(?:当前)?(?:所有|全部)?工具(?:现|现在|目前)?(?:已经|已)(?:关闭|停用)$"""), // i18n-allow: internal meta-chatter sanitizer regex, not user-facing copy
        // e.g. 「已进入最终回答阶段」「以上为工具调用结果」「不调用工具直接回答」
        Regex("""^(?:现|现在)?(?:已经|已)?进入最终(?:回答|总结|回复)(?:阶段|步骤)?$"""), // i18n-allow: internal meta-chatter sanitizer regex, not user-facing copy
        Regex("""^(?:以上|以下)(?:为|是)(?:通过|经由)?(?:调用工具|工具调用)(?:获取|得到|返回)?的(?:最终)?(?:结果|内容|信息|输出)$"""), // i18n-allow: internal meta-chatter sanitizer regex, not user-facing copy
        Regex("""^(?:这里|现在)?(?:不|不再|无需)再?调用工具(?:直接)?(?:用文字)?(?:给出最终)?(?:回答|回复)$"""), // i18n-allow: internal meta-chatter sanitizer regex, not user-facing copy
        // Pure internal tool invocation reports, e.g. 「已调用 phone_screenshot」「执行了 phone_tap」
        Regex("""^(?:我|助手|系统)?(?:刚才|刚刚)?(?:已经|已)?(?:调用|执行|使用)了?\s*`?(?:$INTERNAL_TOOL_NAMES)`?(?:\s*工具)?$""", RegexOption.IGNORE_CASE), // i18n-allow: internal meta-chatter sanitizer regex, not user-facing copy
        // English leaked meta-chatter from loop / closeout prompts
        Regex("""^(?:the\s+)?(?:tool[\s-]?calling|calling\s+tools?|tool)\s+(?:steps?|phase|process)\s+(?:is|are|has|have)\s+(?:now\s+)?(?:ended|finished|completed|done|closed|over)$""", RegexOption.IGNORE_CASE),
        Regex("""^(?:all\s+)?tools?\s+(?:are|is)\s+(?:now\s+)?closed$""", RegexOption.IGNORE_CASE),
        Regex("""^no\s+(?:more|further)\s+tool\s+calls?(?:\s+(?:are\s+)?(?:needed|required|will\s+be\s+made))?$""", RegexOption.IGNORE_CASE),
        Regex("""^(?:you\s+are\s+|i\s+am\s+)?out\s+of\s+steps$""", RegexOption.IGNORE_CASE),
        Regex("""^replying\s+in\s+plain\s+text\s+without\s+(?:calling\s+)?(?:any\s+)?tools?$""", RegexOption.IGNORE_CASE),
    )

    private val MULTI_BLANK_LINES = Regex("""\n{3,}""")

    fun sanitize(raw: String): String {
        if (raw.isBlank()) return raw
        if (!SUSPECT_HINT.containsMatchIn(raw)) return raw.trim()

        val lines = raw.lines()
        val out = ArrayList<String>(lines.size)
        var inCodeFence = false

        for (line in lines) {
            val trimmed = line.trim()
            if (FENCE_LINE.containsMatchIn(line)) {
                inCodeFence = !inCodeFence
                out += line
                continue
            }
            if (inCodeFence || trimmed.isEmpty() || trimmed.startsWith("|") || trimmed.startsWith("#") || !SUSPECT_HINT.containsMatchIn(line)) {
                out += line
                continue
            }

            val listMatch = LIST_PREFIX.matchEntire(line)
            val prefix = listMatch?.groupValues?.get(1).orEmpty()
            val body = listMatch?.groupValues?.get(2) ?: line
            val cleaned = cleanLineBody(body)
            if (cleaned.isNotEmpty()) {
                out += prefix + cleaned
            }
        }

        val joined = MULTI_BLANK_LINES.replace(out.joinToString("\n"), "\n\n").trim()
        return joined.ifBlank { raw.trim() }
    }

    internal fun isInternalExecutionClause(clause: String): Boolean {
        val stripped = clause.trim()
            .trim('`', '*', '_', '「', '」', '“', '”', '"', '\'')
            .let { LEADING_FILLER.replace(it, "") }
            .let { TRAILING_PARTICLE.replace(it, "") }
            .trim()
        if (stripped.isEmpty()) return false
        return INTERNAL_CLAUSE_PATTERNS.any { it.matches(stripped) }
    }

    private fun cleanLineBody(body: String): String {
        // 1. Remove parenthetical internal meta-notes like 「（工具调用已结束）」 or 「(no more tool calls)」.
        val withoutBrackets = BRACKETED_NOTE.replace(body) { m ->
            if (isInternalExecutionClause(m.groupValues[1])) "" else m.value
        }

        // 2. Process sentence by sentence, clause by clause.
        val sentences = splitSentences(withoutBrackets)
        val keptSentences = ArrayList<SentencePart>(sentences.size)
        for (sentence in sentences) {
            val cleaned = cleanSentence(sentence)
            if (cleaned != null) keptSentences += cleaned
        }
        if (keptSentences.isEmpty()) return ""

        return buildString {
            keptSentences.forEachIndexed { idx, part ->
                append(part.text)
                append(part.terminator)
                if (idx < keptSentences.lastIndex && part.trailingSpace.isNotEmpty()) {
                    append(part.trailingSpace)
                }
            }
        }.trim()
    }

    private data class SentencePart(val text: String, val terminator: String, val trailingSpace: String)
    private data class ClausePart(val text: String, val separator: String, val trailingSpace: String)

    private fun splitSentences(input: String): List<SentencePart> {
        val result = mutableListOf<SentencePart>()
        var start = 0
        var i = 0
        while (i < input.length) {
            val c = input[i]
            val isEnd = when (c) {
                '。', '！', '？' -> true
                '!', '?' -> i + 1 == input.length || input[i + 1].isWhitespace()
                '.' -> {
                    val prevDigit = i > 0 && input[i - 1].isDigit()
                    val nextDigit = i + 1 < input.length && input[i + 1].isDigit()
                    val boundaryAfter = i + 1 == input.length || input[i + 1].isWhitespace()
                    !prevDigit && !nextDigit && boundaryAfter
                }
                else -> false
            }
            if (isEnd) {
                val body = input.substring(start, i)
                var wsEnd = i + 1
                while (wsEnd < input.length && input[wsEnd].isWhitespace()) wsEnd++
                result += SentencePart(body, c.toString(), input.substring(i + 1, wsEnd))
                start = wsEnd
                i = wsEnd
            } else {
                i++
            }
        }
        if (start < input.length) {
            result += SentencePart(input.substring(start), "", "")
        }
        return result
    }

    private fun splitClauses(input: String): List<ClausePart> {
        val result = mutableListOf<ClausePart>()
        var start = 0
        var i = 0
        while (i < input.length) {
            val c = input[i]
            val isSep = when (c) {
                '，', '；', ';' -> true
                ',' -> !(i > 0 && input[i - 1].isDigit() && i + 1 < input.length && input[i + 1].isDigit())
                else -> false
            }
            if (isSep) {
                val body = input.substring(start, i)
                var wsEnd = i + 1
                while (wsEnd < input.length && input[wsEnd].isWhitespace()) wsEnd++
                result += ClausePart(body, c.toString(), input.substring(i + 1, wsEnd))
                start = wsEnd
                i = wsEnd
            } else {
                i++
            }
        }
        if (start < input.length) {
            result += ClausePart(input.substring(start), "", "")
        }
        return result
    }

    private fun cleanSentence(sentence: SentencePart): SentencePart? {
        val clauses = splitClauses(sentence.text)
        val kept = ArrayList<ClausePart>(clauses.size)
        for (clause in clauses) {
            val trimmed = clause.text.trim()
            if (trimmed.isEmpty()) continue
            if (isInternalExecutionClause(trimmed)) continue

            val strippedPrefix = stripInternalColonPrefix(trimmed)
            val cleanedText = stripInlineToolCallPhrase(strippedPrefix).trim()
            if (cleanedText.isEmpty() || isInternalExecutionClause(cleanedText)) continue
            kept += clause.copy(text = cleanedText)
        }
        if (kept.isEmpty()) return null

        val rebuilt = buildString {
            kept.forEachIndexed { idx, part ->
                append(part.text)
                if (idx < kept.lastIndex) {
                    append(part.separator.ifEmpty { "，" }) // i18n-allow: punctuation joiner for kept Chinese clauses, not user copy
                    append(part.trailingSpace)
                }
            }
        }.trim()
        if (rebuilt.isEmpty()) return null
        return SentencePart(rebuilt, sentence.terminator, sentence.trailingSpace)
    }

    private fun stripInternalColonPrefix(text: String): String {
        val colonIdx = text.indexOfFirst { it == '：' || it == ':' }
        if (colonIdx <= 0) return text
        // Do not split URL schemes like http:// or https://
        if (text[colonIdx] == ':' && colonIdx + 2 < text.length && text[colonIdx + 1] == '/' && text[colonIdx + 2] == '/') {
            return text
        }
        val prefix = text.substring(0, colonIdx)
        val rest = text.substring(colonIdx + 1).trimStart()
        return if (rest.isNotEmpty() && isInternalExecutionClause(prefix)) rest else text
    }

    private fun stripInlineToolCallPhrase(text: String): String {
        if (!INLINE_TOOL_CALL_PHRASE.containsMatchIn(text)) return text
        return INLINE_TOOL_CALL_PHRASE.replace(text, "").replace(Regex(""" {2,}"""), " ")
    }
}
