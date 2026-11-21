/*
 * W4b: a recorded route — the shape, and the rules about what may be replayed.
 *
 * Target key and stop rules are Poki's (`core/Routines.swift`, `SkillTarget` 27–120, `Skill` 123–240; AGPL-3.0,
 * see NOTICE). Changes this app needed, each stated where it matters:
 *
 *   - **parameters are names only.** Poki stores `params: [name: recordedValue]` and shows the value in the memory
 *     page. This app never writes a parameter value to disk: the value is the thing that changes (a recipient, a
 *     message body, a search term), and a route file is exactly the kind of file a person backs up. Recorded values
 *     are redacted in [RoutineParameter.name] and never stored;
 *   - **no `dismiss` list**: Poki lets a saved route close dialogs whose labels the *agent* wrote. That is a second
 *     input path chosen without an observation, and it is the thing this repository's gate exists to prevent. A
 *     step whose target is not on a still screen stops the replay instead;
 *   - **`optional` steps are not ported** for the same reason: "this step might not be there" is a decision to make
 *     against a fresh screen, which is the loop's job;
 *   - **a secret step is a hard stop**, like Poki's: the value was never recorded, so a replay can only stop and let
 *     the owner type it.
 */
package dev.pocketagent.routines

/**
 * How an element is named so that a later screen can be checked for *the same* element.
 *
 * Three signals, in the order they are trusted, and the reason each exists:
 *  - [identifier] is the platform's resource id (`pkg:id/send`). It survives translation and relayout, so it is the
 *    strongest evidence when the target app publishes one;
 *  - [label] is what the element reads. Stable for a button whose text is its function ("发送"), and the only signal
 *    an app without ids gives us;
 *  - [role] separates two elements that share a label (a heading "发送" and the button "发送").
 *
 * [x] and [y] are fractions of the window, recorded so that several otherwise-identical matches can be told apart.
 * They are **not** what a tap uses: the tap goes to the element the current screen resolved, so a route never taps a
 * bare coordinate. A fraction rather than a pixel so the same route works at another density.
 */
data class RoutineTarget(
    val role: String,
    val label: String?,
    val identifier: String?,
    /** Fraction of the window's width, 0..1, or -1 when it was not recorded. */
    val xFraction: Double = -1.0,
    val yFraction: Double = -1.0,
) {
    /** Whether this target was recorded at a place, which is what tells apart two matches with the same name. */
    val hasPlace: Boolean get() = xFraction >= 0.0 && yFraction >= 0.0

    /** A target named only by its label: what a parameterised step looks up when the text is a parameter. */
    fun withLabel(newLabel: String?): RoutineTarget = copy(label = newLabel)
}

/**
 * Why a replay stopped.
 *
 * Every one of these means "hand it back to the model", not "try again": a route that half-ran is a screen in a
 * state the route was not recorded for, and the model is the only thing that can decide what to do with it.
 */
enum class RoutineStopReason {
    /** The target element is not on the screen at all. */
    TARGET_MISSING,

    /** Elements matched, but not one of them — the screen is a different page that happens to share words. */
    TARGET_AMBIGUOUS,

    /** The screen after the step does not carry the text the recording expected. */
    EXPECTATION_MISSING,

    /** The step's action needs a value the owner did not give. */
    PARAMETER_MISSING,

    /** A secret the recording deliberately did not keep; only a person can type it. */
    SECRET_STEP,

    /** The engine refused the action, or could not dispatch it. Never retried. */
    GATE_REFUSED,

    /** The gate wanted the owner and nobody was there to approve it. */
    NEEDS_APPROVAL,

    /** This route has stopped too many times in a row to be offered again. */
    STALE,
}

/** One recorded action. */
data class RoutineStep(
    /** `tap` / `long_press` / `type` / `scroll` / `back`. The same verbs the loop uses, so a step is readable. */
    val action: String,
    val target: RoutineTarget? = null,
    /**
     * For `type`: the text as recorded, with parameters written as `{{name}}`.
     *
     * The recorded *values* are substituted out at record time, so this field never holds a recipient or a message
     * body — only the shape of the sentence with holes in it.
     */
    val text: String? = null,
    /**
     * Texts that must be on screen once the step is done (Poki's `expect`).
     *
     * Read from the observation with no model; a step that left none of them is a step on a different screen.
     */
    val expect: List<String> = emptyList(),
) {
    /** The parameters this step needs, in the order they appear. */
    val parameters: List<String>
        get() = PARAMETER.findAll(text.orEmpty()).map { it.groupValues[1] }.distinct().toList()

    companion object {
        /** `{{name}}` — deliberately narrow, so a message body containing braces is not mistaken for a parameter. */
        val PARAMETER = Regex("""\{\{([A-Za-z0-9_]{1,24})}}""")
    }
}

/**
 * One saved route.
 *
 * [params] is the list of parameter **names**; the values live in the conversation that fills them in, never here.
 * [runs] and [failuresInARow] are the staleness ledger (Poki's rule: two failures in a row is stale).
 */
data class Routine(
    val id: String,
    val name: String,
    val appPackage: String,
    val targetTitle: String,
    val steps: List<RoutineStep>,
    val params: List<String>,
    val runs: Int = 0,
    val failuresInARow: Int = 0,
    /** The step and reason of the last stop, for the memory page's one line. */
    val lastStopStep: Int? = null,
    val lastStopReason: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
) {
    /**
     * Whether this route is too unreliable to offer again.
     *
     * Two, Poki's number: one failure is a screen that moved, two in a row is a route that no longer fits the app.
     */
    val stale: Boolean get() = failuresInARow >= STALE_AFTER

    /** The app a replay would have to be in; empty means the route never recorded one. */
    val appKnown: Boolean get() = appPackage.isNotBlank()

    fun recordRun(succeeded: Boolean, stepIndex: Int?, reason: RoutineStopReason?, nowMs: Long): Routine = copy(
        runs = runs + 1,
        failuresInARow = if (succeeded) 0 else failuresInARow + 1,
        lastStopStep = if (succeeded) lastStopStep else stepIndex,
        lastStopReason = if (succeeded) lastStopReason else reason?.name?.lowercase(),
        updatedAt = nowMs,
    )

    companion object {
        /** Two stops in a row, and the route is no longer offered. Poki's `stale` threshold. */
        const val STALE_AFTER = 2
    }
}

/** What one replay did. */
sealed interface RoutineOutcome {
    /** Every step ran and its expectation held. */
    data class Completed(val steps: Int) : RoutineOutcome

    /**
     * A step could not be replayed. [step] is the index that stopped, and the owner's screen is wherever that step
     * left it — which is why the model takes over from here rather than the route trying again.
     */
    data class Stopped(
        val step: Int,
        val reason: RoutineStopReason,
        val detail: String? = null,
    ) : RoutineOutcome
}

/**
 * Which route fits a task, if any.
 *
 * Deterministic and model-free, like the rest of the selection path: Poki scores saved skills by term overlap against
 * the task and boosts the ones in the app being driven (`matchingSkills`, 820–840). The rules are kept, with one
 * addition this app needs: a **stale route is never offered**, and an exact app match is required, because this
 * app's tasks are always scoped to one package.
 */
object RoutineMatch {
    /** A route must score at least this to be proposed; below it, the ordinary loop is a better bet. */
    const val MIN_SCORE = 6

    /** Term overlap is worth this much per shared term (Poki uses 3). */
    const val TERM_SCORE = 3

    /** Being in the task's own app is worth this much (Poki uses 4). */
    const val APP_SCORE = 4

    /**
     * The best route for [task] in [pkg], or null.
     *
     * [pkg] is required: a route recorded in another app cannot be replayed here, and offering one would be a
     * proposal that fails on its first step.
     */
    fun best(routines: List<Routine>, task: String, pkg: String, now: Long = 0L): Routine? =
        ranked(routines, task, pkg, now).firstOrNull()

    /** Every route that fits, best first; the UI lists them and the loop takes the first. */
    fun ranked(routines: List<Routine>, task: String, pkg: String, now: Long = 0L): List<Routine> {
        if (pkg.isBlank()) return emptyList()
        val taskTerms = terms(task)
        return routines
            .filter { !it.stale && it.appKnown && it.appPackage == pkg && it.steps.isNotEmpty() }
            .mapNotNull { routine ->
                // App is required, so its score is a constant addition rather than a filter: keeping it in the score
                // makes MIN_SCORE mean the same thing for every route.
                val term = terms(routine.name + " " + routine.targetTitle).intersect(taskTerms).size
                val score = term * TERM_SCORE + APP_SCORE
                if (score < MIN_SCORE) null else routine to score
            }
            .sortedWith(compareByDescending<Pair<Routine, Int>> { it.second }.thenByDescending { it.first.updatedAt })
            .map { it.first }
    }

    /** Task terms: Han bigrams and lowercase Latin words, minus the words every task has. */
    fun terms(text: String): Set<String> {
        val out = HashSet<String>()
        val latin = StringBuilder()
        val han = StringBuilder()
        fun flushLatin() {
            if (latin.length >= 2 && latin.toString() !in STOP_LATIN) out += latin.toString()
            latin.clear()
        }
        fun flushHan() {
            if (han.length == 1) {
                // A single Han character is a term ("辣"), but only when the whole run is one character.
                out += han.toString()
            } else {
                for (i in 0 until han.length - 1) {
                    val bigram = han.substring(i, i + 2)
                    if (bigram !in STOP_HAN) out += bigram
                }
            }
            han.clear()
        }
        for (c in text.lowercase()) {
            when {
                Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN -> {
                    flushLatin()
                    han.append(c)
                }
                c.isLetterOrDigit() -> {
                    flushHan()
                    latin.append(c)
                }
                else -> {
                    flushLatin()
                    flushHan()
                }
            }
        }
        flushLatin()
        flushHan()
        return out
    }

    /** Words that appear in every task, so sharing them says nothing. Poki's list, trimmed to the common ones. */
    private val STOP_LATIN = setOf(
        "an", "and", "are", "for", "from", "get", "how", "the", "then", "this", "that", "use",
        "what", "when", "where", "with", "you", "your", "please", "open", "show",
    )

    private val STOP_HAN = setOf(
        "帮我", "给我", "替我", "看看", "看下", "查看", "查下", "一下", "一个", "现在", "今天",
        "手机", "里面", "请问", "想要", "我要", "可以", "怎么",
    )
}
