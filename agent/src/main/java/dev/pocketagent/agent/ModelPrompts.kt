package dev.pocketagent.agent

/**
 * Every instruction the model is sent, in one place.
 *
 * These are **not user-facing copy** and must never move into `res/values`: they are arguments to a model, and
 * translating them changes its behaviour rather than the app's language. The Chinese sentence here is not "the
 * Chinese translation" — it is the measured instruction that makes a reasoning model answer in Chinese
 * (2026-11-18: "think in the same language as the user" alone left the reasoning in English), and it is chosen
 * by the phone's language on purpose.
 *
 * The string-literal scanner (`NoHardCodedCopyTest`) exempts this file for that reason; every other file is
 * still checked, so a sentence that *is* copy cannot hide here by accident — only by being about the model.
 */
object ModelPrompts {

    /** Which reasoning language to ask for, from the device's first locale. */
    fun reasoningLanguage(locale: String): String = if (locale.startsWith("en")) "en" else "zh"

    /**
     * The planner's system message: one JSON object that names the app to open and what to say in it.
     *
     * Two things changed for S4 (2026-11-18) and both are deliberate:
     *
     *  - the plan may name **any app the owner has on their phone**; the old text forbade everything but
     *    M0 Inbox and then told the model to write the real package anyway, which it could not do without
     *    contradicting itself. The app is now the choice the plan makes, and `pkg` is how the loop opens it.
     *  - it is the **start** of the task, not a script: the agent loop reads the screen and works out the
     *    steps on screen, so asking for a full step list upfront made the model invent screen details it had
     *    never seen. It still returns `steps` (the contract's shape does not change by app), as the first
     *    guess it would try.
     *
     * [language] is the app's language (`zh` or `en`, see [reasoningLanguage]).
     */
    /**
     * The loop's system message: one tool call per turn, chosen from what is actually on screen.
     *
     * Two things this text must never say: that the task is about M0 Inbox (the app was chosen before the loop
     * started, from the owner's own sentence), and that the model should plan ahead (a plan made without seeing
     * the screen is a guess, and the loop's whole design is to decide one step at a time).
     *
     * [language] is the app's language (`zh` or `en`, see [reasoningLanguage]).
     */
    fun displayLoopSystem(language: String): String {
        val chinese = language.startsWith("zh")
        val reasoning = if (chinese) {
            "所有思考用简体中文（简体中文），因为用户读得懂。"
        } else {
            "Write all of your reasoning in English, because the user reads it."
        }
        val rules = if (chinese) {
            "你一次只做一个动作：从工具里选一个，参数只用屏幕上给出的 ref。" +
                "不要编 ref；拿不准就选 wait 再看一遍。" +
                "屏幕上的东西已经做完、或者能回答问题，就用 done，把答案写清楚。" +
                "需要只有用户才知道的信息（账号、密码、偏好），用 ask_user。" +
                "上一个动作的结果不确定时不要重复它。"
        } else {
            "Do exactly one action per turn: pick one tool and use only a ref that appears on the screen." +
                "Never invent a ref; when unsure, choose wait and look again." +
                "When the screen already answers the owner's question, choose done and write the answer plainly." +
                "When you need something only the owner knows (an account, a password, a preference), choose ask_user." +
                "Never repeat an action whose outcome you could not see."
        }
        return "You are working one Android screen at a time, on behalf of the owner. " +
            "Call exactly one tool.\n" + reasoning + "\n" + rules
    }

    /**
     * The screen, as the model sees it: an ordered list of rows with the ref it may name.
     *
     * A row without a ref is printed without one. That is not an omission — those elements were not actionable,
     * or two elements shared their ref, so the model may read them and cannot act on them.
     */
    internal fun displayLoopScreen(
        nodes: List<dev.pocketagent.agent.display.PlanningNode>,
        /**
         * FIX1 P1-4: what this run has already done, in order.
         *
         * Without it the model repeats itself — typing the same query again, tapping the same row — because every
         * turn looks like the first one. These are the *verified* lines the loop emitted, so the list says what
         * happened on the phone rather than what the model meant to do.
         */
        done: List<String> = emptyList(),
    ): String = buildString {
        if (done.isNotEmpty()) {
            appendLine("Already done in this task (do not repeat these):")
            done.forEachIndexed { index, line -> appendLine("  ${index + 1}. $line") }
            appendLine("Now the screen shows:")
        }
        append(nodes.joinToString("\n") { node ->
        val ref = node.ref
        if (ref != null) {
            "- [${ref}] ${node.role.name.lowercase()}: ${node.label ?: ""}"
        } else {
            "- (not actionable) ${node.role.name.lowercase()}: ${node.label ?: ""}"
        }
        })
    }

    /**
     * The screen as *text read off the picture*, for a page whose accessibility tree is withheld.
     *
     * Ported from Mika (`core/src/main/resources/prompts/tools/phone_observe.md`, commit 6408516c). Mika's text
     * is explicit about what OCR does and does not mean, and that is the part worth keeping: the words are
     * evidence about what is written, never a claim about what is a button. So the model is given each line with
     * a point it may tap, and is told that tapping the point is a coordinate tap — not a click on a named element.
     *
     * The quality line is Mika's `treeQuality`: it says whether the text is the whole story or only part of it.
     */
    internal fun displayLoopTextScreen(
        language: String,
        lines: List<dev.pocketagent.agent.display.OcrLineView>,
        quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
        done: List<String> = emptyList(),
    ): String {
        val chinese = language.startsWith("zh")
        return buildString {
            if (done.isNotEmpty()) {
                appendLine(if (chinese) "这一单已经做过的（不要重复）：" else "Already done in this task (do not repeat these):")
                done.forEachIndexed { index, line -> appendLine("  ${index + 1}. $line") }
                appendLine(if (chinese) "现在屏幕上写着：" else "Now the screen shows:")
            }
            appendLine(
                if (chinese) {
                    "这个页面不给无障碍树，下面是从截图里认出来的文字。每行后面是它的中心点（像素）。"
                } else {
                    "This page gives no accessibility tree. Below is the text recognised from a screenshot; each " +
                        "line is followed by its centre point in pixels."
                },
            )
            appendLine(
                if (chinese) {
                    "认出来的字只能说明「屏上写着什么」，不能说明它是不是按钮。要按某一行，就用 tap_text 给它的序号；" +
                        "点的是那一行的中心，属于坐标点击。"
                } else {
                    "Recognised words say what is written, not whether it is a button. To press a line, call " +
                        "tap_text with its index; the tap lands on that line's centre and is a coordinate tap."
                },
            )
            quality?.quality?.let { q ->
                val wire = q.wire
                appendLine(
                    if (chinese) {
                        "树质量：$wire" + (quality.reason?.let { "（$it）" } ?: "")
                    } else {
                        "treeQuality: $wire" + (quality.reason?.let { " ($it)" } ?: "")
                    },
                )
            }
            lines.forEachIndexed { index, line ->
                appendLine("- [$index] \"${line.text}\" at (${line.x}, ${line.y})")
            }
        }
    }

    fun plannerSystem(language: String): String {
        val chinese = language.startsWith("zh")
        val reasoning = if (chinese) {
            "Write all of your reasoning in Simplified Chinese (简体中文), because the user reads it."
        } else {
            "Write all of your reasoning in English, because the user reads it."
        }
        val apps = if (chinese) {
            "选用户要用的那个 App：app 填它的显示名，pkg 填它的包名（例如 dev.pocketagent.m0target）。" +
                "你看不到屏幕，所以 steps 只写你打算先做的几步；真正点击什么会在屏幕上边看边决定。"
        } else {
            "Pick the app the user is asking for: `app` is its display name and `pkg` is its package name " +
                "(for example dev.pocketagent.m0target). You cannot see the screen, so `steps` is only the first " +
                "few things you intend to try; what to tap is worked out on screen."
        }
        val sendFields = if (chinese) {
            "to / body 只有「替用户把一条消息发出去」的任务才填（to 是收件人，body 是正文）。" +
                "其它任务（打开某个 App 看看、改设置之类）把 to 和 body 留空字符串，不要编一个。"
        } else {
            "`to` and `body` are for a task that sends a message for the user (a recipient and the text). " +
                "For any other task (open an app and look, change a setting) leave both as empty strings — " +
                "do not invent a recipient."
        }
        return "You plan one Android task. Reply with one JSON object only: " +
            "{\"title\":string,\"app\":string,\"pkg\":string,\"to\":string,\"body\":string,\"steps\":[string]}\n" +
            reasoning + "\n" + apps + "\n" + sendFields
    }
}
