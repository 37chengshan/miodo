package dev.pocketagent.agent

/**
 * W5a: a task that walks more than one app.
 *
 * The types here exist to make an invalid plan impossible to *construct*, not to be checked later on a device:
 * a slot two steps both produce, a step that needs a value produced after it, a subtask list whose first entry
 * disagrees with the plan's own app. All of those are decided by shape, so they are refused where the plan is
 * read.
 *
 * The design (`loop/specs/W5A-DESIGN.md`) explains why the app set comes from a confirmation the owner sees
 * once rather than from scanning their words: a 28-request corpus showed the scan finds no app at all in 54% of
 * real cross-app requests and exactly one in 43%, missing the second app that makes the task cross-app at all.
 */

/**
 * A named value one subtask produces and another consumes.
 *
 * An identifier rather than free text on purpose: it travels into a prompt and into the gate's refusal sentence,
 * and free text in either is how a model puts an instruction where a value was expected.
 */
@JvmInline
value class SlotName(val raw: String) {
    init {
        require(isValid(raw)) { "slot name must be [a-z][a-z0-9_]{0,31}: $raw" }
    }

    companion object {
        private val PATTERN = Regex("[a-z][a-z0-9_]{0,31}")
        fun isValid(raw: String): Boolean = PATTERN.matches(raw)
        /**
         * Parse a model-written name, or null when it is not one.
         *
         * A camelCase identifier is the same name in another spelling and is folded to snake_case (11-22 device: the
         * eco model wrote `wifiName` and the whole plan was refused as unreadable). Both ends of a slot fold alike,
         * and anything that is not an ASCII identifier still fails, so free text cannot get through.
         */
        fun of(raw: String?): SlotName? = raw?.trim()?.let { fold(it) }?.takeIf { isValid(it) }?.let { SlotName(it) }

        private val CAMEL_HUMP = Regex("(?<=[a-z0-9])([A-Z])")

        private fun fold(name: String): String =
            if (name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' }) {
                name.replace(CAMEL_HUMP, "_$1").lowercase()
            } else {
                name
            }
    }
}

/**
 * How a slot's value is compared when a message is about to be sent.
 *
 * `TEXT` is exact and is the default: a person's name or an address must not be "close enough". The others
 * exist because the screen and the message legitimately spell the same value differently — a page says `18°`,
 * the message says `18°C`.
 */
enum class SlotShape(val wire: String) {
    TEXT("text"),
    PHONE("phone"),
    TIME("time"),
    URL("url"),
    NUMBER("number"),

    ;

    companion object {
        /** A wire name as a shape, or null when it is not one we know (never guessed). */
        fun of(wire: String?): SlotShape? = entries.firstOrNull { it.wire.equals(wire?.trim(), ignoreCase = true) }
    }
}

/** "This step's prompt must contain slot [slot], of this shape." */
data class SlotNeed(val slot: SlotName, val shape: SlotShape)

/**
 * One app's share of a cross-app task.
 *
 * [pkg] is checked against the run's confirmed app set when the subtask is entered, not here: this file knows
 * the shape of a plan, and only the session knows what the owner confirmed.
 */
data class Subtask(
    /** The line the card shows: a phrase, cut by [LoopOutcome.shortStep] when the model writes a paragraph. */
    val title: String,
    val app: String,
    val pkg: String,
    /** Values this step needs from earlier steps. Empty is the common case. */
    val needs: List<SlotNeed> = emptyList(),
    /** The value this step produces, or null when it only acts. */
    val produces: SlotName? = null,
)

/**
 * The apps one task may use, as confirmed by the owner on the plan card.
 *
 * A value rather than a set of checks scattered through the session: "is this app allowed" is asked in several
 * places (launch, retry, mid-task switch) and they must all answer the same thing.
 */
data class AllowedApps(val packages: Set<String>) {
    fun allows(pkg: String): Boolean = pkg in packages

    /**
     * Whether a running stage may go on in [pkg] after its screen changed to it.
     *
     * The owner approved apps. A page with no launcher icon is part of one of them (Settings' search is another
     * package); an app the owner could open by hand is one they would have been asked about.
     */
    fun mayFollow(pkg: String, launchable: Boolean): Boolean = allows(pkg) || !launchable

    companion object {
        /** A single-app plan: the one app it names. */
        fun of(pkg: String): AllowedApps = AllowedApps(setOf(pkg))

        /** Every distinct app a plan's subtasks name, plus the plan's own — what the confirmation card shows. */
        fun of(plan: AgentPlan): AllowedApps =
            AllowedApps((plan.subtasks.map { it.pkg } + plan.pkg).filter { it.isNotBlank() }.toSet())
    }
}
