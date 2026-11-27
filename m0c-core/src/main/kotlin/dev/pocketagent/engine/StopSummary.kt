/*
 * Ported from Mika — https://github.com/wangzan101/Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Original: core/src/main/kotlin/com/wangzan101/mika/core/agent/StopSummary.kt
 *   Apache-2.0, Copyright Mika authors. See NOTICE at the repository root.
 *
 * Changes from upstream: Mika asks a *model* to write the summary, with a plain fallback when there is none.
 * This port uses only the plain path. Two reasons, both product decisions rather than simplifications: the whole
 * point of W3a is an account the owner can trust, and a model-written account of a run that just failed is a
 * second thing that can be wrong — and this repo's loop has no free "explain what happened" call to spend.
 */
package dev.pocketagent.engine

/**
 * What to tell the owner after a run stopped early.
 *
 * The questions someone has when a task halts are concrete: how far did it get, what did it already change, and
 * what did it not do. All three are answerable from the run record, so this answers them from the record and
 * never guesses.
 *
 * The distinction between "did" and "changed something" matters and is not cosmetic: opening an app did nothing
 * to the owner's data, while a completed send did. A summary that lumps them together teaches the owner to worry
 * about the wrong runs.
 */
object StopSummary {

    /** One line per fact, in the order a person wants them. */
    data class Summary(
        val didCount: Int,
        val changedCount: Int,
        val lastAction: String?,
        val notDone: List<String>,
        /** Steps that were submitted but whose effect was never judged: the honest "unknown" bucket. */
        val unknownCount: Int,
    ) {
        val stoppedEarly: Boolean get() = true
    }

    /**
     * Builds the summary from a timeline.
     *
     * [plannedSteps] is what the run intended, when that is known (the plan's step list). Anything after the last
     * completed step is "not done" — reported by *what was planned*, because "step 4 of 7" tells the owner
     * nothing unless they know what steps 5 to 7 were.
     */
    fun from(
        timeline: List<RunRecord.Step>,
        plannedSteps: List<String> = emptyList(),
    ): Summary {
        val actions = timeline.filterNot { it.action in diagnosticEvents }
        val done = actions.filter { it.effect == ActionEffect.Kind.Done.wire }
        val changed = done.count { changesSomething(it.action) }
        val unknown = actions.count { it.effect == null || it.effect == ActionEffect.Kind.SmallChange.wire }
        return Summary(
            didCount = done.size,
            changedCount = changed,
            lastAction = actions.lastOrNull()?.let { last ->
                last.target?.let { "${last.action}: $it" } ?: last.action
            },
            notDone = notDone(actions.size, plannedSteps),
            unknownCount = unknown,
        )
    }

    private val diagnosticEvents = setOf("blank", "observe", "stopped", "done")

    /**
     * Which actions change the owner's data, as opposed to looking at it.
     *
     * One entry, and it is the honest size of the set: `type` writes into the app's field, which is the only thing
     * this loop can leave behind — every other action is navigation or reading. `back` is *not* here despite
     * being able to discard a half-filled form, because that is a consequence of leaving rather than a change the
     * run made to the owner's content.
     */
    private fun changesSomething(action: String): Boolean = action == "type"

    /** The planned steps the run did not reach. */
    private fun notDone(reached: Int, planned: List<String>): List<String> =
        if (reached >= planned.size) emptyList() else planned.drop(reached)

    /**
     * The summary as lines the owner is shown.
     *
     * Plain sentences built from the counts, not a template with holes: every number here has a reason to be
     * shown, and a line with a zero is left out rather than printed as "0 things changed".
     */
    fun lines(summary: Summary, language: String): List<String> {
        val chinese = language.startsWith("zh")
        val out = mutableListOf<String>()
        if (summary.didCount > 0) {
            out += if (chinese) {
                "停之前做完了 ${summary.didCount} 步"
            } else {
                "It finished ${summary.didCount} step${if (summary.didCount == 1) "" else "s"} before stopping"
            }
        }
        if (summary.changedCount > 0) {
            out += if (chinese) {
                "其中 ${summary.changedCount} 步改了 App 里的内容"
            } else {
                "${summary.changedCount} of those changed something inside the app"
            }
        }
        if (summary.unknownCount > 0) {
            // The honest bucket: an action whose effect was never judged is not "did nothing".
            out += if (chinese) {
                "有 ${summary.unknownCount} 步的结果确认不了，请自己看一眼"
            } else {
                "${summary.unknownCount} step${if (summary.unknownCount == 1) "" else "s"} could not be confirmed; " +
                    "please check"
            }
        }
        if (summary.notDone.isNotEmpty()) {
            out += if (chinese) {
                "没做：${summary.notDone.joinToString("、")}"
            } else {
                "Not done: ${summary.notDone.joinToString(", ")}"
            }
        }
        if (out.isEmpty()) {
            out += if (chinese) "还没开始做就被停下了" else "It stopped before doing anything"
        }
        return out
    }
}
