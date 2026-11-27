package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.KeySpec
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.withoutBlockedApp
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.ObservationFacts
import java.util.UUID

/**
 * One line of the screen the model reads.
 *
 * b20: [state] is the control's state (`on`/`off`/`partial`/`selected`/`focused`/`disabled`, plus the app's own short
 * sentence), null when there is nothing to say. It never enters [ref]: a ref is an identity the gate checks, and a
 * state that changes between two reads must not look like a different control.
 */
data class PlanningNode(
    val ref: String?,
    val role: ElementRole,
    val label: String?,
    val state: String? = null,
    /**
     * The element said it is a search input (Mika's `searchField`, read from the platform's field class).
     *
     * The prompt names it once, in the rules line, because the measured failure was a model saying "the search bar has
     * no ref, so I can't tap it" while an unnamed clickable row right below it was the one it needed. The flag adds no
     * ref and changes no rule: it only says which row a query belongs in.
     */
    val searchField: Boolean = false,
)

class DisplayPlanningView private constructor(
    val stamp: ObservationStamp,
    private val window: Window,
    val nodes: List<PlanningNode>,
    private val targets: Map<String, Element>,
    /**
     * Every element this view may *scroll*, which is not the same set as [targets] (c18 item 10).
     *
     * [targets] holds only what can be tapped, and on Android that is the wrong question for a container: a
     * RecyclerView reports `scrollable = true` and `clickable = false`, so it never reaches [targets] and the search
     * had nothing to swipe when its rows carried no ref of their own. The requirement is narrow on purpose — a
     * candidate must still be an element of the current window with a single, real ref — so this is the same
     * uniqueness rule applied to a different predicate, not a second way to name a node.
     */
    private val scrollables: Map<String, Element> = emptyMap(),
    /**
     * The screen as its picture described it, when the tree could not.
     *
     * Non-null means this view was built from recognised text: there are no element refs to tap, only points, and
     * the model is told so. Empty for a normal tree view.
     */
    val textLines: List<OcrLineView> = emptyList(),
    /** The display this view was read from, for a tool that has to read it again. */
    val displayId: Int = 0,
    /** How much of the screen the tree described, when a picture had to be read. */
    val treeQuality: dev.pocketagent.agent.display.ocr.TreeCheck? = null,
    /**
     * The element this run last typed into, from the observation it was typed on (c13 R1).
     *
     * A ref cannot describe it: refs are minted per read and two reads share none. What survives a read is the
     * element's own identity — package, window, the platform's view id, its role, its position — so the *element* is
     * what the loop remembers, and a later view matches it by those parts rather than by a name.
     *
     * Null means the run has not typed into anything, or the last typed field was forgotten (a package switch).
     */
    val lastTypedElement: Element? = null,
    /**
     * M06b: this view is a proven screenshot with neither a tree nor readable text.
     *
     * The only tools the planner may offer are locate / ask_user / done; the step enforces that list, so a model
     * answering with a node tool cannot act on a ref this view never had.
     */
    val visionOnly: Boolean = false,
) {
    /**
     * A ref that two elements share cannot be resolved to one of them, and one whose element was relabelled is
     * no longer the thing the model chose. Both have no name here: [PlanningNode.ref] is null for them, so the
     * model can read the label but cannot act on it.
     */
    /**
     * The target a target-less action carries.
     *
     * Back names no element, so the fields that would identify one are empty. The display still travels, because
     * the gate refuses a request whose display is not the task's, and the package is the app the run may touch.
     */
    /** The app this view belongs to; the wait needs it to rebuild a view from a later observation. */
    val packageName: String get() = window.pkg

    fun backTarget(): ActionTarget = ActionTarget(
        ref = "",
        pkg = window.pkg,
        windowId = window.windowId,
        windowType = window.type,
        displayId = window.displayId,
    )

    /**
     * Where a swipe in [direction] travels, computed from the screen the observation actually described.
     *
     * Never from numbers the model wrote: a gesture that starts on the wrong control is not recoverable, so the model
     * picks a direction and this picks where. The span is the biggest list on the screen, or everything on it when no
     * node says it scrolls, inset by a fifth on each side — a swipe that starts or ends on a screen edge is the one
     * the system's own gesture navigation steals (back, home, the notification shade). It used to be the biggest
     * single element: on a settings page that is one row, and the page moved 185 px a swipe (5560, 2026-11-23).
     *
     * Null when the observation described nothing with a usable box: a page with no tree has no geometry to swipe
     * across, and a fraction of the display would be a guess about a screen nobody read.
     */
    fun swipePath(direction: SwipeDirection): SwipePath? {
        val seen = targets.values.map { it.bounds to it.scrollable }
            .filter { (b, _) -> b.right > b.left && b.bottom > b.top }
        if (seen.isEmpty()) return null
        val area = seen.filter { it.second }.map { it.first }
            .maxByOrNull { (it.right - it.left).toLong() * (it.bottom - it.top) }
            ?: dev.pocketagent.contracts.Bounds(
                seen.minOf { it.first.left }, seen.minOf { it.first.top },
                seen.maxOf { it.first.right }, seen.maxOf { it.first.bottom },
            )
        val w = area.right - area.left
        val h = area.bottom - area.top
        val left = area.left + w / 5
        val right = area.right - w / 5
        val top = area.top + h / 5
        val bottom = area.bottom - h / 5
        if (right <= left || bottom <= top) return null
        val cx = (left + right) / 2
        val cy = (top + bottom) / 2
        // [direction] is where the content you want is, so the finger travels the other way (Mika's convention).
        return when (direction) {
            SwipeDirection.DOWN -> SwipePath(cx, bottom, cx, top)
            SwipeDirection.UP -> SwipePath(cx, top, cx, bottom)
            SwipeDirection.RIGHT -> SwipePath(right, cy, left, cy)
            SwipeDirection.LEFT -> SwipePath(left, cy, right, cy)
        }
    }

    /**
     * The targets in this view that are the same *element* as [previous], from an earlier read.
     *
     * Identity is the parts a re-read preserves: package, window, the platform view id, and the role. Bounds are the
     * tie-breaker for the case the requirement names — two editable fields in one list share all of those except their
     * position, and their boxes differ. Returned as a list on purpose: more than one match is a fact the caller has to
     * handle (abstain), not something to resolve by taking the first.
     */
    fun matchingTargets(previous: Element): List<ActionTarget> {
        // c13c K6: bounds are a **tie-breaker**, not a condition. They used to be required, and the keyboard opening
        // after a SetText moves the whole page up — so on the very next read the field that was just typed into had
        // zero matches and the loop abstained (KeyNeedsField) on the field it had itself just filled. The parts a
        // re-read preserves are package, window, view id and role; when that set still has more than one member (two
        // editable rows sharing all four), position is what separates them. More than one even then means abstain.
        val byIdentity = targets.entries.filter { (_, element) ->
            element.pkg == previous.pkg &&
                element.windowId == previous.windowId &&
                element.ref == previous.ref &&
                element.role == previous.role
        }
        if (byIdentity.size <= 1) return byIdentity.map { target(it.key) }.filterNotNull()
        return byIdentity
            .filter { (_, element) -> element.bounds == previous.bounds }
            .map { target(it.key) }
            .filterNotNull()
    }

    /**
     * The element a `scroll_to` swipes on (c14).
     *
     * The spec's order, in one place so it cannot drift from the test:
     *  1. a node that says it scrolls, belonging to this run's package, with the **largest area** — a list, a feed, a
     *     page. Its area is what makes it the one that moves the content the model is looking through;
     *  2. otherwise the old rule: the first list item, then any named element. The contract's roles are coarse (no
     *     container role), so on a page whose tree does not mark containers, a row's own ref still scrolls the list it
     *     belongs to — which is how a real gesture works.
     *
     * Null when there is nothing to scroll: swiping a random point would act on an element the model never named.
     */
    fun scrollContainer(): String? {
        val biggest = scrollables.entries
            .filter { (_, element) ->
                element.pkg == window.pkg &&
                    element.bounds.right > element.bounds.left && element.bounds.bottom > element.bounds.top
            }
            .maxByOrNull { (_, element) ->
                (element.bounds.right - element.bounds.left).toLong() *
                    (element.bounds.bottom - element.bounds.top)
            }
        return biggest?.key ?: untilTargetFallback()
    }

    /**
     * The container a tree names by role instead, for a page whose elements do not say `scrollable`.
     *
     * Kept from the first version: the contract's roles are coarse and many trees mark no container at all, so a row's
     * own ref is what scrolls the list it belongs to.
     *
     * (Deliberately a named function rather than a nested expression, so a test can assert that the fallback is the
     * *last* resort and not the first — c18 item 10.)
     */
    internal fun untilTargetFallback(): String? =
        nodes.firstOrNull { it.role == ElementRole.LIST_ITEM }?.ref
            ?: nodes.firstOrNull { it.role == ElementRole.OTHER && it.ref != null }?.ref

    /** Whether this view has an element that says it scrolls, whatever it is clickable as (c18 item 10). */
    fun hasScrollableContainer(): Boolean = scrollables.isNotEmpty()

    /** The window this view was built for, so a retry can prove it is still the same one (c18 item 3). */
    fun windowId(): Int = window.windowId

    fun target(ref: String): ActionTarget? = (targets[ref] ?: scrollables[ref])?.let { element ->
        ActionTarget(
            ref = element.ref,
            pkg = window.pkg,
            windowId = window.windowId,
            windowType = window.type,
            role = element.role,
            label = element.label,
            activity = window.activity,
            displayId = window.displayId,
        )
    }

    companion object {
        /**
         * Why [from] refused, when it did.
         *
         * The distinction is the point: `NO_SCREEN` means there is nothing readable at all (the app is not on
         * this display, another app is in front, the window has no content) and a run that stays here is
         * genuinely blind. `NOTHING_ACTIONABLE` means the page *is* there and drawn, it simply has no node the
         * loop may act on yet (mid-load, a list still empty) — waiting is the right answer, and counting it as
         * "I cannot read the screen" is what reported a page that was visibly on screen as unreadable.
         */
        enum class Refusal {
            /** Nothing readable: the app is not on this display, the window is gone, or the read came back empty. */
            NO_SCREEN,

            /**
             * The screen *is* readable, and it belongs to an app this run may not act on (TOOLS-1124 A1–A3).
             *
             * Kept apart from [NO_SCREEN] because the two are different facts and the owner got the wrong one: on
             * 5560 a tap handed the frame to `settings.intelligence`, the loop refused 30 readable reads, and the
             * card claimed it could not read a screen it had read 30 times. Nothing was unreadable. Mixing the two
             * again would bring that sentence back.
             */
            OTHER_APP_IN_FRONT,

            NOTHING_ACTIONABLE,
        }

        /**
         * Why the window's own nodes were all unusable, when that is *all* it had.
         *
         * [Refusal.NOTHING_ACTIONABLE] covers two very different pages: a list that is still filling in (the Wi-Fi
         * page: three rows and then many) and a window the accessibility service cannot describe at all (WeChat on
         * a virtual display: `elements=0`). The first is worth waiting on; the second is not, and on vivo it was
         * waited on until the run's time budget while the picture fallback had no picture either. This names the
         * second case so the loop can hand back instead of awaiting a list that will never fill.
         */
        enum class EmptyWindow { NO_NODES, ALL_INVISIBLE, ALL_SENSITIVE }

        /** What the last [from] call found when it refused with NOTHING_ACTIONABLE; null otherwise. */
        private val lastEmptyWindow = ThreadLocal<EmptyWindow?>()

        fun emptyWindow(): EmptyWindow? = lastEmptyWindow.get()

        /** What the last [from] call refused, on this thread. Read immediately after a null answer. */
        private val lastRefusal = ThreadLocal<Refusal?>()

        fun refusal(): Refusal? = lastRefusal.get()

        /**
         * A view built from the picture's text, for a screen whose tree could not describe it.
         *
         * The nodes list is empty on purpose: there is nothing the model may name by ref here. What it gets is the
         * recognised lines and their points, which the step turns into coordinate taps.
         */
        fun fromText(
            stamp: ObservationStamp,
            packageName: String,
            windowId: Int,
            windowType: WindowType,
            displayId: Int,
            lines: List<OcrLineView>,
            quality: dev.pocketagent.agent.display.ocr.TreeCheck? = null,
        ): DisplayPlanningView = DisplayPlanningView(
            stamp = stamp,
            // A view from text has no window object to point at; the fields a target needs are carried directly,
            // and `ref` is empty because no element was named.
            window = Window(pkg = packageName, type = windowType, windowId = windowId, displayId = displayId),
            nodes = emptyList(),
            targets = emptyMap(),
            textLines = lines,
            treeQuality = quality,
            displayId = displayId,
        )

        /** The caller supplies the task's trusted route and an already masked S3 observation. */
        /**
         * M06b: a view for a screen whose tree and OCR are both empty but whose frame is proven to be this moment.
         *
         * No nodes and no text lines: the model's only screen-reading tool here is `locate`, which asks a vision
         * model about the screenshot. [visionOnly] is the marker the planner and the step use to keep the tool list
         * to locate / ask_user / done.
         */
        fun fromVision(
            stamp: ObservationStamp,
            packageName: String,
            windowId: Int,
            windowType: WindowType,
            displayId: Int,
        ): DisplayPlanningView = DisplayPlanningView(
            stamp = stamp,
            window = Window(pkg = packageName, type = windowType, windowId = windowId, displayId = displayId),
            nodes = emptyList(),
            targets = emptyMap(),
            textLines = emptyList(),
            treeQuality = null,
            displayId = displayId,
            visionOnly = true,
        )

        /** The caller supplies the task's trusted route and an already masked S3 observation. */
        /**
         * Where a refusal is reported.
         *
         * A seam rather than `android.util.Log` directly: this module's planning layer is pure JVM (its tests
         * run without an Android runtime, where `Log.i` throws "not mocked"), and the line still has to reach
         * logcat on a device.
         */
        var logger: (String) -> Unit = {}

        /** One package: the shape every existing caller and test uses. */
        fun from(
            observation: Observation,
            displayId: Int,
            packageName: String,
            lastTypedElement: Element? = null,
        ): DisplayPlanningView? = from(observation, displayId, setOf(packageName), lastTypedElement)

        /**
         * The same read, for a run that may act on more than one package (TOOLS-1124 A1–A3).
         *
         * [packageNames] is the run's allowed set, not a single target: a tap in Settings that hands the frame to
         * `settings.intelligence` is the same task continuing, and refusing it was the measured bug. An empty set is
         * a caller error and is treated as "nothing is ours", which refuses rather than acting on anything.
         */
        fun from(
            observation: Observation,
            displayId: Int,
            packageNames: Set<String>,
            /** The field this run last typed into, so a submit key can bind to it (c12 5a, fixed in c13 R1). */
            lastTypedElement: Element? = null,
        ): DisplayPlanningView? {
            lastRefusal.remove()
            lastEmptyWindow.set(null)
            if (observation.generation < 0 || observation.contentVersion < 0) {
                lastRefusal.set(Refusal.NO_SCREEN)
                return null
            }
            if (!observation.isOnDisplay(displayId)) {
                lastRefusal.set(Refusal.NO_SCREEN)
                return null
            }
            val safe = observation.withoutBlockedApp()
            if (safe.blockedApp) {
                lastRefusal.set(Refusal.NO_SCREEN)
                return null
            }
            // A window that is not the task's app is not a view the loop may act on. This is the check that used
            // to live in the observation backend; keeping it here is what makes "another app is in front" a
            // refusal at the planning layer rather than an empty screen that looks like a broken observation.
            // No window of the task's app in front: the app is not on this display (or something else is).
            val window = ObservationFacts.foregroundWindow(safe) ?: run {
                lastRefusal.set(Refusal.NO_SCREEN)
                return null
            }
            if (window.pkg !in packageNames) {
                // Readable, but not ours to act on. Readable is the point: the loop's caller turns this into
                // OTHER_APP_IN_FRONT and says so, instead of "I cannot read the screen".
                lastRefusal.set(Refusal.OTHER_APP_IN_FRONT)
                return null
            }
            if (window.windowId <= 0) {
                lastRefusal.set(Refusal.NO_SCREEN)
                return null
            }

            val elements = safe.elements.filter { it.pkg == window.pkg && it.windowId == window.windowId }
            // One line, only when this is about to answer "no view", and it says *which* rule refused. Without
            // it the loop's NO_VIEW is indistinguishable from a backend that read nothing: on the device a page
            // was loaded and readable (`elements=3`) and the run still reported "I cannot read the screen".
            val refused = when {
                elements.isEmpty() -> "no_elements_for_window"
                elements.none { it.visible } -> "all_invisible"
                elements.all { it.sensitiveField || (it.role == ElementRole.EDIT_TEXT && it.sensitive) } ->
                    "all_sensitive"
                else -> "no_nodes"
            }
            val occurrences = elements.groupingBy { it.ref }.eachCount()
            val turn = UUID.randomUUID().toString()
            val targets = mutableMapOf<String, Element>()
            val scrollables = mutableMapOf<String, Element>()
            val nodes = elements.asSequence()
                .filter { it.visible && !it.sensitiveField && !(it.role == ElementRole.EDIT_TEXT && it.sensitive) }
                .mapIndexed { index, element ->
                    val ref = "n$index-$turn".takeIf {
                        element.actionable && element.ref.isNotBlank() && occurrences[element.ref] == 1
                    }
                    if (ref != null) targets[ref] = element
                    // c18 item 10: a container is scrollable, not clickable. Same uniqueness rule, different predicate,
                    // and the ref is the same one a tap on that element would have used.
                    if (element.scrollable && element.ref.isNotBlank() && occurrences[element.ref] == 1) {
                        scrollables["n$index-$turn"] = element
                    }
                    PlanningNode(
                        ref = ref,
                        role = element.role,
                        label = element.label,
                        searchField = element.searchField,
                        state = StateLine.of(
                            checkable = element.checkable,
                            checked = element.checked,
                            selected = element.selected,
                            enabled = element.enabled,
                            focused = element.focused,
                            stateDescription = element.stateDescription,
                            secret = element.sensitiveField || element.sensitive,
                        ),
                    )
                }
                .toList()
            if (nodes.isEmpty()) {
                // A page with visible content but nothing actionable is not a missing screen: it is a list that
                // has not filled in, or a layout still being measured. The loop waits for it rather than
                // reporting the owner's app as unreadable.
                // A window of the task's own app is on this display with nodes in it: the page is there. Whether
                // any of those nodes is *usable* is the other question, and only "no window, or no nodes at all"
                // means the screen cannot be read. (The device's Wi-Fi page reported three nodes before the list
                // filled in — overwhelmingly the NOTHING_ACTIONABLE case, not a missing screen.)
                val kind = Refusal.NOTHING_ACTIONABLE
                lastRefusal.set(kind)
                lastEmptyWindow.set(
                    when (refused) {
                        "no_elements_for_window" -> EmptyWindow.NO_NODES
                        "all_invisible" -> EmptyWindow.ALL_INVISIBLE
                        "all_sensitive" -> EmptyWindow.ALL_SENSITIVE
                        else -> null
                    },
                )
                logger(
                    "planning-view refused=$refused kind=$kind window=${window.pkg}/${window.windowId} " +
                        "elements=${safe.elements.size} inWindow=${elements.size} " +
                        "visible=${elements.count { it.visible }} " +
                        "roles=${elements.groupingBy { it.role }.eachCount()}",
                )
                return null
            }
            lastEmptyWindow.set(null)
            return DisplayPlanningView(
                safe.stamp(), window, nodes, targets, scrollables, displayId = displayId,
                lastTypedElement = lastTypedElement,
            )
        }
    }
}

/**
 * The answer marker for a calendar event that was handed to its own editor.
 *
 * A marker rather than a sentence so this module stays free of user-facing copy; the session renders it through
 * `TextKey.CalendarHandedOver`. It is deliberately a value the model could never produce, so it cannot be confused
 * with a model-written answer.
 */
internal const val CALENDAR_HANDED_OVER = "\u0000calendar-handed-over"

/** A search target on the step line: enough to recognise it, never the whole text of a long label. */
private fun labelize(text: String): String = if (text.length <= 24) text else text.take(22) + "…"

/**
 * The line a verified step shows the owner. Built from the dispatched request, so it names what happened
 * (which role, which label) rather than what the model intended to do.
 */
internal fun DisplayPlanningView.stepLine(tool: DisplayTool): String {
    val node = nodes.firstOrNull { it.ref == (tool as? DisplayTool.NodeAction)?.ref }
    val label = node?.label?.takeIf { it.isNotBlank() } ?: node?.role?.name?.lowercase()
    return when (tool) {
        is DisplayTool.Tap -> "tap:" + (label ?: "node")
        is DisplayTool.Type -> "type:" + (label ?: "field")
        is DisplayTool.Scroll -> "scroll:" + tool.direction.name.lowercase()
        is DisplayTool.LongPress -> "long_press:" + (label ?: "node")
        is DisplayTool.Swipe -> "swipe:" + tool.direction.name.lowercase()
        is DisplayTool.PressKey -> "key:" + tool.key.wire
        // The view that produced a TapText has no nodes; its lines are the labels.
        is DisplayTool.TapText -> "tapText:#${tool.index}"
        is DisplayTool.Locate -> "locate:" + labelize(tool.wanted)
        DisplayTool.Wait -> "wait"
        is DisplayTool.Malformed -> "malformed:" + tool.name
        is DisplayTool.NoAction -> "no_action"
        is DisplayTool.AppOpened -> "open_app:" + labelize(tool.name)
        is DisplayTool.Back -> "back"
        is DisplayTool.Done -> "done"
        is DisplayTool.AskUser -> "ask"
        is DisplayTool.SystemAction -> "system:" + tool.intent.javaClass.simpleName
        is DisplayTool.ScrollTo -> "scroll_to:" + labelize(tool.text)
        is DisplayTool.WaitUntil -> "wait_until:" + labelize(tool.text) + if (tool.gone) " (gone)" else ""
    }
}

sealed interface DisplayTool {
    sealed interface NodeAction : DisplayTool {
        val ref: String
        val params: ActionParams
    }

    data class Tap(override val ref: String) : NodeAction {
        override val params = ActionParams.Tap
    }

    data class Type(override val ref: String, val text: String) : NodeAction {
        override val params get() = ActionParams.SetText(text)
    }

    data class Scroll(override val ref: String, val direction: ScrollDirection) : NodeAction {
        override val params get() = ActionParams.Scroll(direction.wire)
    }

    /**
     * TOOLS-1124 §2: one key press from [KeySpec]'s closed set.
     *
     * Its own tool rather than a `tap` on a search glyph: a key needs no element, so it works on a page whose search
     * box the tree cannot describe, and it carries the task's display explicitly.
     */
    data class PressKey(val key: KeySpec) : DisplayTool

    /**
     * TOOLS-1124 §2: a finger moving across the screen, for the pages a container scroll cannot move.
     *
     * [direction] is where the *content* goes (Mika's convention: "down" means further down the page, so the finger
     * travels up). The two points are computed by the step from the view's own bounds, never written by the model:
     * a coordinate it invented could start the gesture on a sensitive control.
     */
    data class Swipe(val direction: SwipeDirection) : DisplayTool

    /**
     * TOOLS-1124 §2: press and hold the element with this ref.
     *
     * A list row's menu is reached by holding it, and until this existed the loop could only tap and hope. It is a
     * [NodeAction], so the request names a ref the view minted; the gate classifies the *element* exactly as it does
     * for a tap (SensitivityRules: LongPress takes the tap branch), and the device layer refuses a sensitive hold
     * outright rather than giving it a path the semantic click does not have.
     */
    data class LongPress(override val ref: String) : NodeAction {
        override val params = ActionParams.LongPress
    }

    /**
     * Tap a point the model read off the picture.
     *
     * Not a [NodeAction]: it names no element, so it can never claim a semantic click on something the model was
     * not shown. The gate treats it as `TAP_XY` — a coordinate tap — which is exactly what it is.
     */
    data class TapText(val index: Int, val x: Int, val y: Int) : DisplayTool

    /**
     * M06b: ask a vision model to locate one described thing on the screenshot, then tap its centre.
     *
     * [label] is the text the element should show, when the planner knows it; it travels to the locator as the
     * name check (`expectedLabel`). The outcome is only ever a coordinate tap (see `VisionConfirm`).
     */
    data class Locate(val wanted: String, val label: String? = null) : DisplayTool

    data object Wait : DisplayTool

    /**
     * A system action: an alarm, a timer, a calendar event, a settings page.
     *
     * Its own tool because it is its own kind of thing — it does not look at the screen and does not touch a ref.
     * Reusing `tap` for it would make the gate judge a target that does not exist.
     */
    data class SystemAction(val intent: dev.pocketagent.sysintent.SystemIntent) : DisplayTool

    /**
     * Scroll until the text is on screen.
     *
     * A separate tool rather than `scroll` repeated by the model: the loop is read → swipe → read, and a model
     * doing it by hand spends a turn per swipe and can act on a screen it has not read since the move.
     */
    /**
     * Scroll until [text] is on screen (c14), in [direction], for at most [maxSwipes] swipes.
     *
     * [direction] is where the *content* goes, the same convention as `scroll` — "down" (FORWARD) means look further
     * down the page. A model that needs to look up passes BACKWARD.
     */
    data class ScrollTo(
        val text: String,
        val maxSwipes: Int = 12,
        val direction: ScrollDirection = ScrollDirection.FORWARD,
    ) : DisplayTool

    /**
     * Wait until the text is on screen, or gone from it.
     *
     * [gone] is the "wait until the spinner is gone" case, which is a different wait from "wait until it appears":
     * on a screen with no spinner the first is already satisfied, and the second would time out.
     */
    data class WaitUntil(val text: String, val gone: Boolean = false, val timeoutMs: Long = 10_000) : DisplayTool

    /** The system back key: the one action that names no node, so it can never reach an unshown element. */
    data object Back : DisplayTool

    /**
     * The model answered with words, or nothing, and no tool call (c15). [final] once it has been reminded enough.
     *
     * Its own value rather than [Wait], which is what it used to become: a `wait` is the model *asking* for time, and
     * the loop treats it as a deliberate look at the screen. A talking turn is the model doing nothing, and folding
     * the two together is how three of them became "the screen stopped changing" on 5560 — the screen was fine.
     */
    /**
     * The model called something, but the call could not be carried out as written: an unknown tool name, an
     * argument of the wrong shape, or a required argument missing.
     *
     * Its own value rather than [Wait] (VD-1124 a21 item 7). A `wait` is the model deliberately asking for time, and
     * the loop treats it as a look; folding a broken call into it told the model nothing, cleared the reminder
     * counter (the turn "had a call"), and answered "the screen did not change" for a screen nobody touched.
     *
     * [name] is the tool the model named, already reduced to letters/underscore for a log line — never the arguments,
     * which can hold the owner's words.
     */
    data class Malformed(val name: String) : DisplayTool

    data class NoAction(val final: Boolean) : DisplayTool

    /**
     * `open_app` put [name] in front, inside the model's turn.
     *
     * Its own value rather than [Wait]: a wait leaves no line in the model's history, and a model that could not see
     * it had opened the app opened it again, and the one before it, until the run gave up (5560, 11-24).
     */
    data class AppOpened(val name: String) : DisplayTool
    data class Done(val answer: String) : DisplayTool
    /** [reason] set: a hand-over (a drawn captcha the owner solves on the phone), not a question. */
    data class AskUser(
        val question: String,
        val reason: dev.pocketagent.obstacle.HumanReason? = null,
        val choices: List<String> = emptyList(),
    ) : DisplayTool
}

enum class ScrollDirection(val wire: String) { FORWARD("forward"), BACKWARD("backward") }

/**
 * Where the content to be seen is (TOOLS-1124 §2).
 *
 * Named from the reader's point of view, as Mika's `scroll` is: "down" means the content below comes up, so the
 * finger travels up the glass. A gesture vocabulary named after the finger is the one people get backwards.
 */
enum class SwipeDirection { UP, DOWN, LEFT, RIGHT }

/** The two points of a swipe, in the observation's own pixel frame: where the finger goes down and where it lifts. */
data class SwipePath(val fromX: Int, val fromY: Int, val toX: Int, val toY: Int)

fun interface DisplayPlanner {
    /**
     * @param done what this run has already verified, in order — so the model does not repeat itself. Empty on
     *   the first turn.
     */
    suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool
}

/**
 * A planner that can also work from a picture's text, for a screen with no accessibility tree.
 *
 * Kept separate from [DisplayPlanner] so every existing planner (tests, replays) stays a valid one-argument
 * lambda: a loop whose planner cannot read text simply has no fallback, which is the old behaviour.
 */
fun interface TextScreenPlanner {
    suspend fun nextFromText(
        userText: String,
        lines: List<OcrLineView>,
        quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
        done: List<String>,
    ): DisplayTool
}

/**
 * M06b: a planner that can plan a screen with no tree and no readable text, using `locate`.
 *
 * Separate from [TextScreenPlanner] for the same reason: a planner that cannot offer the vision tool stays valid
 * for every other view, and a vision-only view with such a planner waits instead of acting.
 */
fun interface VisionPlanner {
    suspend fun nextVision(
        userText: String,
        done: List<String>,
        context: TurnContext,
    ): DisplayTool
}

/** The production adapter checks the planning stamp at ApprovalEngine ingress and uses submit. */
fun interface DisplayActionSubmitter {
    fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult
}

sealed interface DisplayStepResult {
    data object Refresh : DisplayStepResult
    data object InvalidRef : DisplayStepResult

    /**
     * The display went away while the model was thinking (VD-1124 a22).
     *
     * The in-flight request was cancelled and the run has nothing left to read. Its own result rather than
     * [Refresh]: there is no new screen coming, and re-reading would spend the rest of the budget on a display the
     * platform has removed.
     */
    data object DisplayGone : DisplayStepResult

    /**
     * The model's call could not be parsed (an unknown tool, a missing or malformed argument).
     *
     * Distinct from [Wait] and from [InvalidRef]: it is the model's own output that was unusable, so the loop tells it
     * what was wrong and gives it another turn under the mechanical budget, and the reminder counter is not cleared.
     */
    data class Malformed(val name: String) : DisplayStepResult
    data object Wait : DisplayStepResult

    /** A wait_until whose condition held: the screen is what the model asked for, so it is not a failed look. */
    data object WaitSatisfied : DisplayStepResult

    /**
     * The planner answered with an action on the run's last turn, where only an answer is allowed.
     *
     * Kept as its own result rather than folded into [Wait]: the loop asks the model once more with the notice
     * that this is the last turn, and a refusal that looks like a wait would just spend the turn.
     */
    data object FinalTurnRefused : DisplayStepResult

    /**
     * A `wait_until` reached its deadline with the screen unchanged.
     *
     * Its own result because the loop answers it differently from a plain wait: the model is told the wait
     * failed, so it can give up on that route instead of spending the rest of the budget waiting for the same
     * thing.
     */
    data class WaitTimedOut(val text: String, val gone: Boolean) : DisplayStepResult
    /**
     * The gate ran. [line] is what the owner reads for this step, derived from the *request* that was actually
     * dispatched (never from what the model asked for), so a model cannot relabel a step in the UI.
     */
    data class Submitted(
        val flow: FlowResult,
        val line: String,
        /**
         * M08b: the action that was actually dispatched.
         *
         * The loop needs it to tell a send from any other completed action; the line is copy, and the request is the
         * fact (its target ref and params are what the gate saw).
         */
        val request: ActionRequest? = null,
    ) : DisplayStepResult
    data class Done(val answer: String) : DisplayStepResult
    data class AskUser(
        val question: String,
        val reason: dev.pocketagent.obstacle.HumanReason? = null,
        val choices: List<String> = emptyList(),
    ) : DisplayStepResult

    /**
     * c12 5a: a submit key with no field to submit.
     *
     * Its own result rather than [Wait]: the model has to be told to tap the field first, and a wait would silently
     * re-read the same screen and be refused again. It is also **not** a mechanical refusal — nothing was dispatched
     * and nothing is retried automatically; the model is asked to change the step.
     */
    data class KeyNeedsField(val key: KeySpec) : DisplayStepResult

    /**
     * c14: a `scroll_to` found its text. The step is appended (this is the only search outcome that is progress) and
     * the loop reads again so the model sees the screen that has it.
     */
    data class ScrollToFound(
        val line: String,
        val swipes: Int = 0,
        /**
         * Whether any gesture was really dispatched (c18 item 5).
         *
         * The loop needs it for two things: the stall watch counts gestures, and `dispatched` in the loop decides
         * whether an unchanged screen may end the run STRANDED. A `scroll_to` that found the text immediately made no
         * gesture at all, so counting it as dispatched would credit the run with movement it never caused.
         */
        val dispatched: Boolean = swipes > 0,
    ) : DisplayStepResult

    /**
     * c14: a `scroll_to` did not find its text. The model is told which way it ended — [reachedEnd] true means the
     * list ended, false means the swipe budget ran out — so its next turn is not the same search again.
     *
     * Deliberately not a `Submitted`: nothing is appended to the task's steps, because a search that found nothing
     * did not do anything the owner asked for.
     */
    data class ScrollToNotFound(
        val text: String,
        val swipes: Int,
        val reachedEnd: Boolean,
        /** Whether any gesture was really dispatched (c18 item 5). */
        val dispatched: Boolean = swipes > 0,
    ) : DisplayStepResult

    /**
     * c18 item 4: the screen stopped having a container to scroll, which is not the same as the list ending.
     *
     * [swipes] is what the search already spent; the loop charges them to the stall watch and tells the model to read
     * the screen again rather than to give up on the text.
     */
    data class ScrollToLostContainer(val swipes: Int) : DisplayStepResult

    /** c18 item 5: the search was cut short by another window; [swipes] were really dispatched and are counted. */
    data class ScrollToInterrupted(val swipes: Int) : DisplayStepResult

    /**
     * c15: the model made no tool call. Not [final]: it is reminded in its next request, and this was not a look at
     * the screen. [final]: the loop ends the run with `MODEL_NO_ACTION` — never STRANDED (the screen is fine) and never
     * as an answer (ordinary prose is a plan, not a result).
     */
    data class NoAction(val final: Boolean) : DisplayStepResult

    /** An app was opened in this turn; [line] is the step it is. The next read is that app. */
    data class AppOpened(val line: String) : DisplayStepResult

    /** M06b: the vision gate refused; [kind] is the rule. The loop maps it to NO_VIEW or a budget nudge. */
    data class VisionRefused(val kind: dev.pocketagent.agent.vision.FrameRefusalKind) : DisplayStepResult

    /** M06b: the look happened but produced no tap. The model gets one nudge and may ask instead. */
    data class VisionMissed(val reason: String) : DisplayStepResult
}

/** S4 single-step skeleton. The caller serializes steps, budgets refreshes and settles after COMPLETED. */
class DisplayAgentStep(
    private val planner: DisplayPlanner,
    private val submitter: DisplayActionSubmitter,
    /**
     * Brackets exactly the gate call.
     *
     * `submit` blocks until the owner answers, and that wait is not the agent spending the run's budget. The
     * bracket lives here rather than around the whole step so a slow *action* still counts against the budget —
     * only the person's thinking time is excluded.
     */
    private val aroundSubmit: (() -> FlowResult) -> FlowResult = { it() },
    /**
     * Reads the screen again, for the tools whose whole job is to wait for it to change.
     *
     * Null keeps the old behaviour (a `wait_until` becomes one refresh), which is what a caller that has no
     * backend — a unit test of the other tools — should get.
     */
    private val readScreen: (() -> Observation)? = null,
    /**
     * Whether an observation's frame was a display that is drawing nothing.
     *
     * A blank display is neither "the text is here" nor "the text is gone": the moment after a task is moved
     * between displays looks exactly like a page whose text has disappeared, and a `gone` wait would report
     * success against a screen nobody can read. The wait keeps looking instead (PhoneGo 5283a24, MIT).
     */
    private val blankRead: (Observation) -> Boolean = { false },
    private val clock: Clock = object : Clock {
        override fun now(): Long = 0L
    },
    /**
     * How long one wait sleeps between reads.
     *
     * A function rather than a fixed delay so a test can pass time without sleeping, and so the interval can be
     * the loop's business rather than this class's opinion.
     */
    private val tick: suspend () -> Unit = { kotlinx.coroutines.delay(WAIT_TICK_MS) },
    /**
     * Brackets the one model call, for a caller that must publish "planning" *while* it runs.
     *
     * The loop uses it to start the slow-model timer. Identity by default, so every existing caller and test is
     * unchanged; the model call itself is untouched.
     */
    private val aroundPlan: suspend (suspend () -> DisplayTool) -> DisplayTool = { block -> block() },
    private val toolStarted: (String) -> Unit = {},
    /**
     * M06b: runs one `locate` on a vision-only view.
     *
     * Null keeps every existing caller and test unchanged: a locate on such a step is a miss, never an action.
     */
    private val visionLocate: (suspend (DisplayPlanningView, DisplayTool.Locate) -> dev.pocketagent.agent.vision.VisionFallback.Outcome)? = null,
    /**
     * Whether the run may take another step, asked before every gesture a `scroll_to` makes (c18 item 6).
     *
     * The search runs inside one model turn, so the loop's own budget check — which happens once per turn — cannot
     * see it: a `scroll_to` with twelve swipes and a settle after each could spend the rest of the run's clock while
     * looking like one quick tool call. Returning false stops the search where it is, with the swipes it really made.
     * Null (the default) means "no budget to consult", which is what a step run on its own in a test has.
     */
    private val mayContinue: () -> Boolean = { true },
) {
    /**
     * Read until [text] appears (or disappears), or until [timeoutMs] of budget time has passed.
     *
     * The loop, not the model, owns this wait: "is it there yet" every 250 ms is exactly the turn-per-read the
     * tool exists to avoid, and the deadline is the only thing that should end it.
     */
    internal suspend fun waitUntil(
        text: String,
        gone: Boolean,
        timeoutMs: Long,
        view: DisplayPlanningView,
    ): WaitUntilResult {
        val read = readScreen ?: return WaitUntilResult.RefreshOnly
        val start = clock.now()
        // The screen in front of us first: it may already be what was asked for.
        if (matches(view, text, gone)) return WaitUntilResult.Found
        while (clock.now() - start < timeoutMs) {
            // On a device this is the sleep that makes the wait cost *time* rather than turns; a test injects a
            // tick that advances its clock instead, which is why this is a parameter and not a delay here.
            tick()
            val observation = read()
            // A display that is drawing nothing is not an answer to "is it there yet": keep waiting.
            if (blankRead(observation)) continue
            val current = DisplayPlanningView.from(observation, view.displayId, view.packageName)
            current ?: continue
            if (matches(current, text, gone)) return WaitUntilResult.Found
        }
        return WaitUntilResult.TimedOut
    }

    private companion object {
        /** How long one `wait_until` read sleeps. Short enough to feel instant, long enough to cost no CPU. */
        const val WAIT_TICK_MS = 150L

        /** The refusals that mean "this did not scroll", as opposed to "this may not be touched". */
        val CANNOT_SCROLL = setOf("scroll_failed", "nothing_to_scroll")

        /** Reads that must all show the same screen before a swipe is taken to have moved nothing. */
        const val END_READS = 4
    }

    /**
     * Scroll until [text] is on screen (c14), as one tool call rather than one per swipe.
     *
     * The shape is [ScreenSearch.scrollTo]'s own and is the whole point: **read, then decide**. Each iteration takes
     * the screen it is about to move (never one from before the last gesture), asks whether the text is on it, and
     * only then swipes the container — through [submitter], so every swipe passes the same gate, the same device
     * check and the same Stop as any other action. Then it settles and reads again.
     *
     * Three ways to stop without the text: the screen did not move (the end of the list, and more swipes are
     * pointless), the swipe budget is spent, or the screen stopped being this run's (a popup, another app). Each says
     * so to the model instead of pretending the step completed.
     *
     * Only [ScrollToResult.Found] may become a step in the task's list: a search that found nothing is not progress,
     * and the old code recorded it as though it were.
     */
    internal suspend fun scrollTo(
        text: String,
        direction: ScrollDirection,
        maxSwipes: Int,
        view: DisplayPlanningView,
        actionId: String,
        deadline: Long,
    ): ScrollToResult {
        val read = readScreen ?: return ScrollToResult.RefreshOnly
        var current = view
        var swipes = 0
        // Set once the list refuses the accessibility scroll. Settings' home page answers the first one and refuses
        // the second with half the list still below it (5560, 11-23): a finger would have moved it, so a finger does.
        var byFinger = false
        while (true) {
            // Read before deciding: the text may already be here, and after a swipe this is the *new* screen.
            if (contains(current, text)) {
                return ScrollToResult.Found(
                    line = current.stepLine(DisplayTool.ScrollTo(text, 0, direction)),
                    swipes = swipes,
                    dispatched = swipes > 0,
                )
            }
            // c18 item 6: the loop asks once per turn; this search is many gestures inside one, so it asks itself.
            if (!mayContinue()) return ScrollToResult.OutOfSwipes(swipes, dispatched = swipes > 0)
            if (swipes >= maxSwipes) return ScrollToResult.OutOfSwipes(swipes, dispatched = swipes > 0)
            // c18 item 4: a screen with no container is *not* the end of the list. It keeps the swipes already made
            // and says what happened, so the model reads "I lost the thing I was scrolling" and not "nothing is there".
            val container = current.scrollContainer()
                ?: return ScrollToResult.NothingToScroll(swipes)
            val target = current.target(container)
                ?: return ScrollToResult.NothingToScroll(swipes)
            val path = if (byFinger) {
                current.swipePath(if (direction == ScrollDirection.BACKWARD) SwipeDirection.UP else SwipeDirection.DOWN)
                    ?: return ScrollToResult.NothingToScroll(swipes)
            } else null
            val id = "$actionId-s$swipes" + if (byFinger) "f" else ""
            val request = ActionRequest(
                actionId = id,
                toolCallId = id,
                observationGeneration = current.stamp.generation,
                target = if (path == null) target else current.backTarget(),
                params = path?.let { ActionParams.Swipe(it.fromX, it.fromY, it.toX, it.toY) }
                    ?: ActionParams.Scroll(direction.wire),
                deadline = deadline,
            )
            val flow = aroundSubmit { submitter.submit(request, current.stamp) }
            if (flow.state != dev.pocketagent.engine.TaskState.COMPLETED) {
                if (!byFinger && flow.action.status == dev.pocketagent.contracts.ActionStatus.NOT_DISPATCHED &&
                    flow.action.reason in CANNOT_SCROLL
                ) {
                    // c18 item 3: the finger retry must start from a *fresh* read of the *same* window. The geometry
                    // that was refused is the geometry that is gone, and a popup of the same package that appeared
                    // in between would have been swiped by the old path — it is a different window, so this stops.
                    byFinger = true
                    var now: Observation? = null
                    for (attempt in 0 until END_READS) {
                        tick()
                        now = read().takeUnless(blankRead)
                        if (now != null) break
                    }
                    val fresh = now?.let { DisplayPlanningView.from(it, current.displayId, current.packageName) }
                    if (fresh == null || fresh.windowId() != current.windowId()) return ScrollToResult.Interrupted(swipes)
                    current = fresh
                    continue
                }
                return ScrollToResult.Refused(flow, request, swipes)
            }
            swipes++
            // A page still sliding (or a display between two frames) looks like one that will not move, so "the list
            // ended" takes several reads that agree. The first one that shows something else is the answer.
            val before = contentRows(current)
            var after: DisplayPlanningView? = null
            for (attempt in 0 until END_READS) {
                // c18 item 6: the poll after a swipe spends wall time too, so it is checked the same way.
                if (!mayContinue()) return ScrollToResult.OutOfSwipes(swipes, dispatched = true)
                tick()
                val observation = read()
                if (blankRead(observation)) continue
                // Another app in front, or nothing readable: this search is over and the loop decides what that means.
                val next = DisplayPlanningView.from(observation, current.displayId, current.packageName)
                    ?: return ScrollToResult.Interrupted(swipes)
                after = next
                if (contentRows(next) != before) break
            }
            current = after ?: return ScrollToResult.Interrupted(swipes)
            if (contentRows(current) == before && !contains(current, text)) {
                return ScrollToResult.ReachedEnd(swipes, dispatched = true)
            }
        }
    }

    /** Whether [text] is on this screen, in the tree or in a recognised picture's lines. */
    private fun contains(view: DisplayPlanningView, text: String): Boolean =
        view.nodes.any { it.label?.contains(text, ignoreCase = true) == true } ||
            view.textLines.any { it.text.contains(text, ignoreCase = true) }

    /**
     * What a swipe has to change: the labelled rows, in order. Never the refs, which are minted per read, and never a
     * row without a label, or a list redrawing its placeholders would look like one that moved.
     */
    private fun contentRows(view: DisplayPlanningView): List<String> =
        view.nodes.mapNotNull { node -> node.label?.takeIf { it.isNotBlank() }?.let { "${node.role}:$it" } }

    /**
     * The field a submit key should act on (c12 5a), as the target the gate will bind.
     *
     * Two rules, in that order:
     *  1. the field this run last typed into, when it is *still* the same element on the latest screen (ref, package
     *     and window all match) — a draft can be typed, then the screen re-laid out, and submitting the new screen's
     *     field at the old ref would be a tap on something the model never named;
     *  2. otherwise the **only** visible EDIT_TEXT on the screen. "Only" is the point: with two search boxes, guessing
     *     submits the wrong one, and the honest answer is to tell the model to tap the field it means.
     *
     * Null means "do not submit", which the step reports as [DisplayStepResult.KeyNeedsField].
     */
    private fun textFieldFor(view: DisplayPlanningView): ActionTarget? {
        // Rule 1 (c13 R1): the element the run typed into, matched on the parts that survive a read — package,
        // window, the platform's view id, its role, and its bounds (two fields of one kind in one list share all of
        // the first four). Exactly one match or none: two candidates is not a choice to guess.
        val typed = view.lastTypedElement
        if (typed != null) {
            val matches = view.matchingTargets(typed)
            if (matches.size == 1) return matches.single()
            // Two or more: the element cannot be told apart from its neighbours, so this rule abstains and rule 2
            // decides — which is the honest answer rather than picking whichever came first.
        }
        // Rule 2: the only visible editable field on the screen.
        val editors = view.nodes.filter { it.role == ElementRole.EDIT_TEXT && it.ref != null }
        return if (editors.size == 1) view.target(editors.single().ref!!) else null
    }

    private fun matches(view: DisplayPlanningView, text: String, gone: Boolean): Boolean {
        val there = view.nodes.any { it.label?.contains(text, ignoreCase = true) == true } ||
            view.textLines.any { it.text.contains(text, ignoreCase = true) }
        return if (gone) !there else there
    }

    /** Ask the planner in the vocabulary the view supports. */
    private suspend fun plan(
        userText: String,
        view: DisplayPlanningView,
        done: List<String>,
        context: TurnContext,
    ): DisplayTool = aroundPlan {
        if (view.visionOnly) {
            // M06b: the only vocabulary this screen supports. No nodes, no text lines: locate or answer.
            (planner as? VisionPlanner)?.nextVision(userText, done, context) ?: DisplayTool.Wait
        } else if (view.textLines.isNotEmpty()) {
            // A view built from a picture has no nodes to name: the planner must be asked in the vocabulary that view
            // supports, or it would answer with refs that cannot resolve.
            val textPlanner = planner as? TextScreenPlanner ?: return@aroundPlan DisplayTool.Wait
            textPlanner.nextFromText(userText, view.textLines, view.treeQuality, done)
        } else {
            val aware = planner as? TurnAwarePlanner
            if (aware != null) aware.next(userText, view.nodes, done, context) else planner.next(userText, view.nodes, done)
        }
    }

    suspend fun run(
        userText: String,
        view: DisplayPlanningView,
        actionId: String,
        deadline: Long,
        latestStamp: () -> ObservationStamp?,
        /**
         * What this run has already verified, in order; empty on the first turn. Last so a caller that does not
         * track history can ignore it.
         */
        done: List<String> = emptyList(),
        /** Where this turn sits in the budget. The default is "a budget that never ends", for callers that have
         *  none — a step run on its own in a test. */
        context: TurnContext = TurnContext(turn = 0, maxTurns = Int.MAX_VALUE),
    ): DisplayStepResult {
        if (stale(latestStamp, view, "before planning")) return DisplayStepResult.Refresh
        // A view built from a picture has no nodes to name: the planner must be asked in the vocabulary that view
        // supports, or it would answer with refs that cannot resolve.
        // a22: the display can go away while the request is in flight. Its own result, because there is no screen to
        // re-read and no model answer to act on.
        val tool = try {
            plan(userText, view, done, context)
        } catch (gone: dev.pocketagent.agent.display.ModelDisplayPlanner.DisplayGoneWhileWaiting) {
            DisplayPlanningView.logger("model-wait display-gone")
            return DisplayStepResult.DisplayGone
        }
        // The kind of turn only, never its arguments: those can hold the owner's words.
        DisplayPlanningView.logger("turn tool=${tool.javaClass.simpleName}")
        toolStarted(tool.javaClass.simpleName)
        // Before the stamp is asked about: opening an app is what moved the screen.
        if (tool is DisplayTool.AppOpened) return DisplayStepResult.AppOpened(view.stepLine(tool))
        if (stale(latestStamp, view, "after planning")) return DisplayStepResult.Refresh
        // The last turn is for answering: an action started there would have its outcome arrive after the run
        // has already ended, so the owner would never learn what it did.
        if (!context.allows(tool)) return DisplayStepResult.FinalTurnRefused
        // A withheld tool is not offered to a model; a replay or a stale call that names it anyway acts on nothing.
        if (tool is DisplayTool.Scroll && "scroll" in context.withheld) return DisplayStepResult.Wait
        if (tool is DisplayTool.ScrollTo && "scroll_to" in context.withheld) return DisplayStepResult.Wait
        if (stale(latestStamp, view, "before submitting")) return DisplayStepResult.Refresh
        return when (tool) {
            DisplayTool.Wait -> DisplayStepResult.Wait
            // a21 item 7: a call that could not be parsed is not a wait and not a broken screen.
            is DisplayTool.Malformed -> DisplayStepResult.Malformed(tool.name)
            // c15: the model made no call. Not a wait: it did not ask for time.
            is DisplayTool.NoAction -> DisplayStepResult.NoAction(tool.final)
            is DisplayTool.AppOpened -> DisplayStepResult.Wait // returned above
            is DisplayTool.Locate -> {
                // M06b: a located point becomes a coordinate tap through the same submitter as every action.
                // There is no second path here: VisionConfirm refuses anything but TapAt, and the gate sees the
                // request exactly as it sees a tree tap.
                val locate = visionLocate ?: return DisplayStepResult.VisionMissed("no_vision")
                when (val outcome = locate(view, tool)) {
                    is dev.pocketagent.agent.vision.VisionFallback.Outcome.Found -> {
                        // H2: the candidate's own picture, so a cropped/scaled frame's point becomes a screen point.
                        val tap = dev.pocketagent.agent.vision.VisionConfirm.tapFor(outcome, outcome.geometry)
                            ?: return DisplayStepResult.VisionMissed("unconfirmed")
                        if (!dev.pocketagent.agent.vision.VisionConfirm.mayAuthorise(tap)) {
                            return DisplayStepResult.VisionMissed("not_a_tap")
                        }
                        val request = ActionRequest(
                            actionId = actionId,
                            toolCallId = actionId,
                            observationGeneration = view.stamp.generation,
                            target = view.backTarget(),
                            params = tap,
                            deadline = deadline,
                        )
                        DisplayStepResult.Submitted(
                            aroundSubmit { submitter.submit(request, view.stamp) },
                            view.stepLine(tool),
                        )
                    }
                    is dev.pocketagent.agent.vision.VisionFallback.Outcome.Refused ->
                        DisplayStepResult.VisionRefused(outcome.kind)
                    is dev.pocketagent.agent.vision.VisionFallback.Outcome.NotFound ->
                        DisplayStepResult.VisionMissed(outcome.reason.name.lowercase())
                    is dev.pocketagent.agent.vision.VisionFallback.Outcome.Unavailable ->
                        DisplayStepResult.VisionMissed(outcome.reason.name.lowercase())
                }
            }
            // Back needs no ref and therefore needs no view lookup; it still goes through the gate.
            DisplayTool.Back -> {
                val request = ActionRequest(
                    actionId = actionId,
                    toolCallId = actionId,
                    observationGeneration = view.stamp.generation,
                    target = view.backTarget(),
                    params = ActionParams.Back,
                    deadline = deadline,
                )
                DisplayStepResult.Submitted(aroundSubmit { submitter.submit(request, view.stamp) }, "back", request)
            }
            is DisplayTool.TapText -> {
                // The model tapped words it read off the picture. The point comes from the line it named, never
                // from its own numbers: a coordinate it invented could land anywhere on the screen.
                val line = view.textLines.getOrNull(tool.index) ?: return DisplayStepResult.InvalidRef
                val request = ActionRequest(
                    actionId = actionId,
                    toolCallId = actionId,
                    observationGeneration = view.stamp.generation,
                    target = view.backTarget(),
                    params = ActionParams.TapAt(line.x, line.y),
                    deadline = deadline,
                )
                DisplayStepResult.Submitted(
                    aroundSubmit { submitter.submit(request, view.stamp) },
                    "tapText:" + line.text,
                    request,
                )
            }
            is DisplayTool.Done -> DisplayStepResult.Done(tool.answer)
            is DisplayTool.AskUser -> DisplayStepResult.AskUser(tool.question, tool.reason, tool.choices)
            // c14: a real search, inside this one step. Read -> found? -> swipe through the gate -> settle -> read,
            // bounded by the tool's own max_swipes and by the screen no longer moving. It used to swipe once and
            // return, so every swipe cost a model turn (about eight seconds each) and a search that found nothing
            // was still recorded as a completed step.
            is DisplayTool.ScrollTo -> when (
                val outcome = scrollTo(tool.text, tool.direction, tool.maxSwipes, view, actionId, deadline)
            ) {
                // Found: the model is shown the screen that has it, and this is the *only* case that earns a step.
                is ScrollToResult.Found ->
                    DisplayStepResult.ScrollToFound(outcome.line, outcome.swipes, outcome.dispatched)
                // Looked to the end and it is not there: the model is told, so its next turn differs from this one.
                is ScrollToResult.ReachedEnd ->
                    DisplayStepResult.ScrollToNotFound(
                        tool.text, outcome.swipes, reachedEnd = true, dispatched = outcome.dispatched,
                    )
                is ScrollToResult.OutOfSwipes ->
                    DisplayStepResult.ScrollToNotFound(
                        tool.text, outcome.swipes, reachedEnd = false, dispatched = outcome.dispatched,
                    )
                // A popup or another app: the search stops and the loop decides, rather than swiping a screen this
                // task may not act on. [swipes] is what it already spent, which the loop turns into a gesture count.
                is ScrollToResult.Interrupted ->
                    DisplayStepResult.ScrollToInterrupted(outcome.swipes)
                // Whatever refused this swipe (Stop, a take-over, the device gate, a stale read) means for a search what
                // it means for any other action, so the loop gets the same result it gets for one.
                is ScrollToResult.Refused ->
                    DisplayStepResult.Submitted(outcome.flow, view.stepLine(tool), outcome.request)
                // c18 item 4: losing the container is not reaching the end. The model is told what actually happened,
                // with the swipes it had made; the loop counts them.
                is ScrollToResult.NothingToScroll ->
                    DisplayStepResult.ScrollToLostContainer(outcome.swipes)
                // No screen reader to search with: the old one-refresh behaviour, for a caller with no backend.
                ScrollToResult.RefreshOnly -> DisplayStepResult.Refresh
            }
            // A wait submits nothing and is satisfied by the loop reading again: there is no gesture to make, and
            // the deadline belongs to the loop, which is the only place that sees it.
            is DisplayTool.WaitUntil -> when (
                waitUntil(tool.text, tool.gone, tool.timeoutMs, view)
            ) {
                // It arrived: the loop reads again and the model sees the screen it was waiting for. A finished wait,
                // not a stale read, so it does not count against the refresh limit.
                WaitUntilResult.Found -> DisplayStepResult.WaitSatisfied
                // It did not: the model is told, so it can decide to answer instead of spending the budget on the
                // same wait. Not a wait result — that would just try again against the same deadline.
                WaitUntilResult.TimedOut -> DisplayStepResult.WaitTimedOut(tool.text, tool.gone)
                // No screen reader to wait on: the old one-refresh behaviour.
                WaitUntilResult.RefreshOnly -> DisplayStepResult.Refresh
            }
            // A system action goes through the gate like everything else. It names no element, so its target is the
            // window as it stands — which is what the gate needs to record, and what a reviewer reads afterwards.
            // A calendar event hands the screen to its own editor and the task is over: the model must not be the
            // one to press save on a screen the owner may not even be able to see. Reported as done with what was
            // sent, so the loop ends here rather than reading the editor as the next step.
            is DisplayTool.SystemAction -> {
                val request = ActionRequest(
                    actionId = actionId,
                    toolCallId = actionId,
                    observationGeneration = view.stamp.generation,
                    target = view.backTarget(),
                    params = ActionParams.System(tool.intent),
                    deadline = deadline,
                )
                val flow = aroundSubmit { submitter.submit(request, view.stamp) }
                if (dev.pocketagent.sysintent.SystemIntents.handsOverAfterSending(tool.intent)) {
                    // The intent opened an editor the owner finishes; the task's part is over. Ending here is the
                    // rule that keeps the model from being the one to press save on a screen the owner cannot see —
                    // and it is stateless, unlike a one-tap allowance that would have to be threaded through the gate.
                    when (flow.state) {
                        // The fact, not a sentence: the answer is rendered through `Texts` by the session, which is
                        // where the app's language lives. This module holds no user-facing copy.
                        dev.pocketagent.engine.TaskState.COMPLETED -> DisplayStepResult.Done(CALENDAR_HANDED_OVER)
                        // Not approved, or it failed to launch: report that instead of pretending the event exists.
                        else -> DisplayStepResult.Submitted(flow, view.stepLine(tool), request)
                    }
                } else {
                    DisplayStepResult.Submitted(flow, view.stepLine(tool), request)
                }
            }
            // A hold names an element like a tap, so it travels through the same resolution and the same gate; only
            // the params differ, which is why the gate can judge it with the tap rules.
            is DisplayTool.LongPress -> {
                val target = view.target(tool.ref) ?: return DisplayStepResult.InvalidRef
                val request = ActionRequest(
                    actionId = actionId,
                    toolCallId = actionId,
                    observationGeneration = view.stamp.generation,
                    target = target,
                    params = tool.params,
                    deadline = deadline,
                )
                DisplayStepResult.Submitted(aroundSubmit { submitter.submit(request, view.stamp) }, view.stepLine(tool), request)
            }
            // A swipe names a direction, not an element: the two points come from the view's own geometry, and the
            // gate judges the start point like a coordinate tap. No geometry means nothing to swipe across, which is
            // a refresh rather than a gesture at an invented place.
            is DisplayTool.Swipe -> {
                val path = view.swipePath(tool.direction) ?: return DisplayStepResult.Refresh
                val request = ActionRequest(
                    actionId = actionId,
                    toolCallId = actionId,
                    observationGeneration = view.stamp.generation,
                    target = view.backTarget(),
                    params = ActionParams.Swipe(path.fromX, path.fromY, path.toX, path.toY),
                    deadline = deadline,
                )
                DisplayStepResult.Submitted(
                    aroundSubmit { submitter.submit(request, view.stamp) },
                    "swipe:" + tool.direction.name.lowercase(),
                    request,
                )
            }
            // A key names no element and touches no pixel, so its target is the window as it stands: the gate needs
            // the display, and the device layer needs to know which screen the key belongs to.
            is DisplayTool.PressKey -> {
                // c12 5a: a submit key needs a field. The gate refuses a bare ENTER/SEARCH with
                // `key_submit_needs_field` because a key names no element, so there is nothing for it to bind to — a
                // real refusal, not a bug in the gate. The step therefore turns the two submit keys into the action
                // the engine already models for "run this field": an EditorAction *on the field the text went into*.
                // Approval and the send guard go through exactly the same submitter, so nothing is bypassed.
                if (tool.key.submits) {
                    val field = textFieldFor(view)
                        ?: return DisplayStepResult.KeyNeedsField(tool.key)
                    val request = ActionRequest(
                        actionId = actionId,
                        toolCallId = actionId,
                        observationGeneration = view.stamp.generation,
                        target = field,
                        params = ActionParams.EditorAction(tool.key.wire),
                        deadline = deadline,
                    )
                    return DisplayStepResult.Submitted(
                        aroundSubmit { submitter.submit(request, view.stamp) },
                        "key:" + tool.key.wire,
                        request,
                    )
                }
                val request = ActionRequest(
                    actionId = actionId,
                    toolCallId = actionId,
                    observationGeneration = view.stamp.generation,
                    target = view.backTarget(),
                    params = ActionParams.Key(tool.key.keyCode),
                    deadline = deadline,
                )
                DisplayStepResult.Submitted(
                    aroundSubmit { submitter.submit(request, view.stamp) },
                    "key:" + tool.key.wire,
                    request,
                )
            }
            is DisplayTool.NodeAction -> {
                val target = view.target(tool.ref) ?: return DisplayStepResult.InvalidRef
                val request = ActionRequest(
                    actionId = actionId,
                    toolCallId = actionId,
                    observationGeneration = view.stamp.generation,
                    target = target,
                    params = tool.params,
                    deadline = deadline,
                )
                DisplayStepResult.Submitted(aroundSubmit { submitter.submit(request, view.stamp) }, view.stepLine(tool), request)
            }
        }
    }

    /**
     * Whether the backend can no longer vouch for [view]'s screen — the check that decides a `Refresh`.
     *
     * The verdict itself is one comparison; the value of this function is the line it writes when the two do not
     * match. On 5560 a null stamp (`peek=null`, a backend that never implemented the peek) made every turn a
     * refresh, and nothing in the log said so: the run's last line was a STRANDED verdict 0.4 s after Settings
     * opened, which reads as "the page would not move" and points at the wrong layer. With the pair printed, the
     * difference between "the screen moved" (peek has a newer stamp) and "the backend cannot answer" (peek is
     * null) is one line of logcat.
     *
     * Silent on the normal path: a matching stamp is the common case, and a line per turn would be the same kind
     * of noise the capture log is deduplicated to avoid.
     */
    private fun stale(
        latestStamp: () -> ObservationStamp?,
        view: DisplayPlanningView,
        phase: String,
    ): Boolean {
        val latest = latestStamp()
        if (latest == view.stamp) return false
        DisplayPlanningView.logger(
            "step-refresh $phase peek=${latest ?: "null"} view=${view.stamp}",
        )
        return true
    }
}

/**
 * Where a turn sits in the run's budget, as the planner sees it.
 *
 * PhoneGo measured real tasks at 17–49 steps and 64–200 seconds; a model that is not told where it is keeps
 * starting work it cannot finish, and the owner gets a run that stops mid-tap with no explanation. This is the
 * smallest thing that fixes that: the number of the turn, the size of the budget, and what to say about it.
 */
data class TurnContext(
    val turn: Int,
    val maxTurns: Int,
    /**
     * Tool names not offered this turn. Scrolling is withheld after [SCROLL_RUN] scrolls in a row (PhoneGo c7c121c,
     * MIT): every scroll changes the picture, so nothing else notices a model scrolling one page twenty times, and a
     * notice alone was measured to be ignored.
     */
    val withheld: Set<String> = emptySet(),
) {
    /** Turns still available *after* this one. */
    val turnsLeft: Int get() = (maxTurns - turn - 1).coerceAtLeast(0)

    /** True on the final turn, when only an answer may be produced. */
    val isLast: Boolean get() = turnsLeft == 0

    /**
     * Which progress notice this turn carries, if any.
     *
     * Halves and three quarters, once each, and never on a budget short enough that "you are halfway" is noise —
     * PhoneGo's `progress_checks=(0.5, 0.75)` with `progress_check_min_rounds=10`.
     */
    val notice: TurnNotice
        get() {
            if (maxTurns < NOTICE_MIN_TURNS) return TurnNotice.NONE
            return when (turn) {
                maxTurns / 2 -> TurnNotice.HALF
                maxTurns * 3 / 4 -> TurnNotice.THREE_QUARTERS
                else -> TurnNotice.NONE
            }
        }

    /**
     * Whether [tool] may run now.
     *
     * The last turn is for answering only. A tap there would start something whose result never reaches the
     * owner: the run ends, and the answer was written before the screen moved.
     */
    fun allows(tool: DisplayTool): Boolean = !isLast ||
        tool is DisplayTool.Done ||
        tool is DisplayTool.AskUser ||
        // a21 item 1: "the model made no call" is not an action, so answer-only does not apply to it. Refusing it
        // here sent the step to FinalTurnRefused and the loop to `TURNS`, reporting a spent budget for a model that
        // would not act — the loop's own NoAction branch is where MODEL_NO_ACTION belongs.
        tool is DisplayTool.NoAction

    companion object {
        /** Below this many turns a "halfway there" notice says nothing useful. PhoneGo: 10. */
        const val NOTICE_MIN_TURNS = 10

        /** Scrolls in a row before `scroll` is withheld until something else is done. PhoneGo: 6. */
        const val SCROLL_RUN = 6
    }
}

/** The two points in a run where the model is reminded that it may not get to the end. */
enum class TurnNotice {
    NONE,
    HALF,
    THREE_QUARTERS,
}

/**
 * A planner that wants to know where the turn sits in the budget.
 *
 * A separate interface from [DisplayPlanner] so every existing planner — the replays, the fixtures, the tests
 * that answer one screen — stays a valid one-argument lambda. A planner that does not implement this is simply
 * never told, which is exactly the old behaviour.
 */
fun interface TurnAwarePlanner {
    suspend fun next(
        userText: String,
        nodes: List<PlanningNode>,
        done: List<String>,
        context: TurnContext,
    ): DisplayTool
}

/** What a `wait_until` found. */
/**
 * What a `scroll_to` search came to (c14).
 *
 * Its own type rather than a boolean because the four ways of *not* finding something are different sentences to the
 * model, and one of them (a popup or another app) is not an answer about the search at all — it is the loop's to
 * handle.
 */
sealed interface ScrollToResult {
    /**
     * The text is on the screen now. [line] is the step the owner reads — the only case that earns one — and [swipes]
     * is how many gestures it took, which the loop charges to the stall watch rather than to the model's turns.
     */
    data class Found(val line: String, val swipes: Int, val dispatched: Boolean = swipes > 0) : ScrollToResult

    /** The screen stopped moving: the list has ended and the text is not below. [swipes] were spent. */
    data class ReachedEnd(val swipes: Int, val dispatched: Boolean = swipes > 0) : ScrollToResult

    /** [maxSwipes] were spent with the screen still moving, and the text is not here (yet). */
    data class OutOfSwipes(val swipes: Int, val dispatched: Boolean = swipes > 0) : ScrollToResult

    /**
     * There is no container to scroll on the *current* screen — which is not the same as the list ending (c18 item 4).
     *
     * [swipes] is what the search had already spent when it lost the container: a page that scrolls twice and then
     * redraws without a container has not "found nothing in zero swipes", and reporting it that way hid both the
     * work done and the reason it stopped. The difference matters to the model as well: "the list ended" says look
     * elsewhere, "I lost the thing I was scrolling" says read the screen again.
     */
    data class NothingToScroll(val swipes: Int) : ScrollToResult

    /**
     * A popup or a different app took the screen. The search stops and hands back: swiping it would move a screen
     * this run may not act on.
     */
    data class Interrupted(val swipes: Int) : ScrollToResult

    /** A swipe was not carried out; [flow] says why, exactly as it would for any other action. */
    data class Refused(val flow: FlowResult, val request: ActionRequest, val swipes: Int = 0) : ScrollToResult

    /** No screen reader (a caller with no backend): the old single-refresh behaviour. */
    data object RefreshOnly : ScrollToResult
}

sealed interface WaitUntilResult {
    /** The screen now shows it (or no longer shows it, for a `gone` wait). */
    data object Found : WaitUntilResult

    /** The deadline passed with the screen as it was. */
    data object TimedOut : WaitUntilResult

    /**
     * There was no screen reader to wait on, so the wait became a single refresh.
     *
     * The old behaviour, kept for a caller with no backend: it is what every unit test of the other tools gets.
     */
    data object RefreshOnly : WaitUntilResult
}

internal fun DisplayStepResult.activityState(): dev.pocketagent.agent.ToolActivityState {
    return when (this) {
        is DisplayStepResult.Submitted -> when {
            flow.action.status == dev.pocketagent.contracts.ActionStatus.UNKNOWN -> dev.pocketagent.agent.ToolActivityState.Uncertain
            flow.state == dev.pocketagent.engine.TaskState.COMPLETED -> dev.pocketagent.agent.ToolActivityState.Completed
            else -> dev.pocketagent.agent.ToolActivityState.Refused
        }
        DisplayStepResult.Refresh -> dev.pocketagent.agent.ToolActivityState.Refresh
        is DisplayStepResult.AskUser -> dev.pocketagent.agent.ToolActivityState.NeedsOwner
        is DisplayStepResult.WaitTimedOut, is DisplayStepResult.ScrollToNotFound, is DisplayStepResult.ScrollToLostContainer,
        is DisplayStepResult.ScrollToInterrupted, is DisplayStepResult.VisionMissed, is DisplayStepResult.VisionRefused,
        DisplayStepResult.InvalidRef, is DisplayStepResult.Malformed, is DisplayStepResult.NoAction,
        DisplayStepResult.FinalTurnRefused, DisplayStepResult.DisplayGone, is DisplayStepResult.KeyNeedsField ->
            dev.pocketagent.agent.ToolActivityState.Refused
        else -> dev.pocketagent.agent.ToolActivityState.Completed
    }
}
