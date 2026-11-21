/*
 * Ported from Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Project: wangzan101/Mika — https://github.com/wangzan101/Mika
 *   Source:  core/src/main/kotlin/com/wangzan101/mika/core/model/LeakedToolMarkup.kt
 *   Apache-2.0, Copyright Mika authors. See third_party/mika/LICENSE and NOTICE.
 *
 * Changes from upstream:
 *  - package moved to dev.pocketagent.agent.display
 *  - kotlinx.serialization replaced by org.json, which is what this code base already carries (the same reason
 *    Mika's own port would need it: the app has no serialization runtime)
 *  - the regexes and the repair-first-then-strip order are unchanged; that order is the whole point — showing a
 *    model's markup to the owner is worse than either recovering the call or losing the sentence
 */
package dev.pocketagent.agent.display

import org.json.JSONObject

/**
 * Tool calls a model wrote into its message text instead of the tool channel.
 *
 * DeepSeek V3.2/V4 emits DSML (`<｜DSML｜invoke name="tap">…`) and Qwen emits `<tool_call>{…}</tool_call>` when
 * it loses the distinction between "call a tool" and "say something". Both arrive as ordinary text: shown to the
 * owner they are gibberish, and handed to the loop they are a turn that did nothing.
 *
 * Two steps, in this order:
 *  1. rebuild what can be rebuilt into a call, with parameters converted by the `string="true|false"` flag;
 *  2. strip every remaining tag, keeping the prose around it.
 *
 * A pair of tags containing valid call JSON is treated as a call — an intentional trade: showing the markup is
 * worse than a call to a tool that then reports its own error.
 */
object LeakedToolMarkup {

    data class Invocation(val name: String, val argsJson: String)

    /** [text] is what is left after stripping; [calls] were rebuilt from the markup (possibly empty). */
    data class Scan(val text: String, val calls: List<Invocation>)

    /** The bars come in full width and half width, and a leak writes one or two of them. */
    private const val B = "[｜|]"

    private fun bars(prefix: String) = prefix + B + "{1,2}\\s*DSML\\s*" + B + "{1,2}"

    private val INVOKE = Regex(
        bars("<") + "\\s*invoke\\s+name\\s*=\\s*\"([^\"]*)\"\\s*>(.*?)</" + B + "{1,2}\\s*DSML\\s*" + B + "{1,2}\\s*invoke\\s*>",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val PARAM = Regex(
        bars("<") + "\\s*parameter\\s+name\\s*=\\s*\"([^\"]*)\"(?:\\s+string\\s*=\\s*\"(true|false)\")?\\s*>(.*?)</" +
            B + "{1,2}\\s*DSML\\s*" + B + "{1,2}\\s*parameter\\s*>",
        RegexOption.DOT_MATCHES_ALL,
    )

    /** Every remaining tag, paired or not (`calls`, `function_calls` and the rest). */
    private val TAG = Regex("</?" + B + "{1,2}\\s*DSML\\s*" + B + "{1,2}[^>]*>")

    /** Qwen and friends: `<tool_call>{"name":…,"arguments":…}</tool_call>`. */
    private val TOOL_CALL_BLOCK = Regex("<tool_call>\\s*(.*?)\\s*</tool_call>", RegexOption.DOT_MATCHES_ALL)
    private val PIPE_TOOL_CALL_BLOCK = Regex(
        "<" + B + "{1,2}tool_call" + B + "{1,2}\\s*>(.*?)</" + B + "{1,2}tool_call" + B + "{1,2}\\s*>",
        RegexOption.DOT_MATCHES_ALL,
    )

    /** True when this text carries any of the marks — the only case in which anything is touched. */
    fun hasLeak(text: String): Boolean =
        text.contains("DSML") || text.contains("<tool_call>") ||
            PIPE_TOOL_CALL_BLOCK.containsMatchIn(text)

    fun scan(raw: String): Scan {
        if (!hasLeak(raw)) return Scan(raw, emptyList())

        val calls = mutableListOf<Invocation>()

        // 1. DSML invocations, with their parameters.
        var text = INVOKE.replace(raw) { match ->
            val name = match.groupValues[1]
            val body = match.groupValues[2]
            val args = JSONObject()
            PARAM.findAll(body).forEach { param ->
                val key = param.groupValues[1]
                val asString = param.groupValues[2] != "false"
                val value = param.groupValues[3]
                // `string="false"` means the value is JSON (a number, a list), not a string.
                if (asString) {
                    args.put(key, unescape(value))
                } else {
                    runCatching { args.put(key, JSONObject("""{"v":$value}""").get("v")) }
                        .onFailure { args.put(key, value) }
                }
            }
            if (name.isNotBlank()) calls += Invocation(name, args.toString())
            ""
        }

        // 2. <tool_call>{"name":…}</tool_call> blocks.
        for (pattern in listOf(TOOL_CALL_BLOCK, PIPE_TOOL_CALL_BLOCK)) {
            text = pattern.replace(text) { match ->
                val body = match.groupValues[1]
                val call = runCatching { callFromJson(JSONObject(body)) }.getOrNull()
                if (call != null) {
                    calls += call
                    ""
                } else {
                    // Rebuilding failed: the block stays in the text so the loop's leak check can refuse it,
                    // rather than being silently dropped as if the model had said nothing.
                    match.value
                }
            }
        }

        // 3. Whatever tags are left: they are markup, not prose.
        text = TAG.replace(text, "")
        return Scan(text.trim(), calls)
    }

    private fun callFromJson(obj: JSONObject): Invocation? {
        val name = obj.optString("name").takeIf { it.isNotBlank() } ?: return null
        val args = obj.optJSONObject("arguments") ?: JSONObject()
        return Invocation(name, args.toString())
    }

    /** DSML writes entities as XML would; a bare `&amp;` in a message would otherwise reach a text field. */
    private fun unescape(value: String): String = value
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")
}
