/*
 * Ported from Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Project: wangzan101/Mika — https://github.com/wangzan101/Mika
 *   Source:  core/src/main/kotlin/com/wangzan101/mika/core/agent/TurnPolicy.kt (afterEmpty)
 *   Apache-2.0, Copyright Mika authors. See third_party/mika/LICENSE and NOTICE.
 *
 * Changes from upstream:
 *  - package moved to dev.pocketagent.agent.display
 *  - Mika's turn policy covers several failures; only the silent turn is ported here, because the others are
 *    either already classified elsewhere in this code base (auth, credit, truncation) or not our shape
 */
package dev.pocketagent.agent.display

/**
 * What a turn means when the model produced words but no tool call.
 *
 * A turn with no call used to become [DisplayTool.Wait]: the loop re-read the same screen and asked again, so a
 * model that narrates its intentions ("now I will tap the Wi-Fi row") burned the budget saying so. The reminder
 * is what makes the next turn different.
 *
 * A bounded number of times ([MAX_REMINDERS]), not every turn: a model that ignores the reminder would otherwise spin "say something" → nothing →
 * "say something" until the budget runs out, which is exactly the loop this exists to prevent.
 */
class ReplyFallback {
    private var reminders = 0

    /**
     * @param text the assistant's text for this turn, or null when the provider sent none.
     * @param hasToolCall whether the turn carried a call (in which case nothing here applies).
     */
    fun judge(text: String?, hasToolCall: Boolean): ReplyVerdict {
        if (hasToolCall) return ReplyVerdict.Fine
        if (reminders >= MAX_REMINDERS) return ReplyVerdict.GiveUp
        reminders++
        return if (text.isNullOrBlank()) ReplyVerdict.Empty else ReplyVerdict.TalkOnly
    }

    /** A run that recovered does not carry the reminder into the next stall of a different kind. */
    fun reset() {
        reminders = 0
    }

    companion object {
        /**
         * Reminders in a row before the run ends. Upstream and PhoneGo give one; the model this app ships with talked
         * without acting in about one turn in five on 5560 (11-24), so one would end a long task by chance.
         */
        const val MAX_REMINDERS = 2

        /** The same judgement without state, for a caller that only wants the classification. */
        fun judge(text: String?, hasToolCall: Boolean): ReplyVerdict = when {
            hasToolCall -> ReplyVerdict.Fine
            text.isNullOrBlank() -> ReplyVerdict.Empty
            else -> ReplyVerdict.TalkOnly
        }
    }
}

sealed interface ReplyVerdict {
    /** The turn carried a call (or the caller should behave as before). */
    data object Fine : ReplyVerdict

    /** The model said what it would do and did nothing: remind it. */
    data object TalkOnly : ReplyVerdict

    /** The turn had no text and no call at all. */
    data object Empty : ReplyVerdict

    /** It was reminded [ReplyFallback.MAX_REMINDERS] times and did it again: stop treating words as a plan. */
    data object GiveUp : ReplyVerdict
}
