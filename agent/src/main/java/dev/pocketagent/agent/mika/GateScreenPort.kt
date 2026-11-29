package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import com.wangzan101.mika.core.uistate.UiStates
import com.wangzan101.mika.core.uistate.normalize
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.KeySpec
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.FlowResult

/**
 * F5: the one action path between Mika's loop and this app's gate.
 *
 * Mika's loop decides *what* to do; this class decides whether it may, and is the only place a device input is
 * asked for. Everything it protects is the host's own contract, not Mika's:
 *
 *  - **The gate decides, not the loop.** Every action becomes an [ActionRequest] submitted through
 *    [ApprovalEngine], which owns `DispatchGate`, the stop latch and the send ledger. The loop never reaches an
 *    input backend, so there is no second path to bypass.
 *  - **A stale observation commits zero times.** [ActionRequest.observationGeneration] is the generation of the
 *    observation the model was looking at; a frame captured after that is refused by the engine before any input.
 *    [BoundObservation] carries the same facts the loop's own stamp does, so the two cannot disagree.
 *  - **Unknown is not success.** [ActionStatus.UNKNOWN] maps to `ToolOutcome.Uncertain` and reaches the model as an
 *    error it must reconcile, never as something that happened.
 *  - **A refusal is typed and costs nothing.** A refused action returns [ActionResult.Failed] with the gate's own
 *    code, which the loop puts on the call's `callId` as an error result.
 *
 * The port is a [ScreenPort] because that is Mika's seam, but every method that could touch the phone funnels
 * through [submit]; [ScreenPort.snapshot] is the only read, and it comes from the host's own observation backend
 * (F2's ElementCollect path) rather than a second traversal.
 *
 * ## The alias layer (F5C item 1)
 *
 * The host's refs are not unique — every Settings row carries `android:id/title` — so resolving a model's ref with
 * `firstOrNull { it.ref == ref }` is a coin toss between rows, and Mika's `@eN` argument check
 * (`mika-loop-core/.../tool/Args.kt`) is right to demand one. This port therefore mints `@e1..@eN` per read and keeps
 * a table **keyed by `snapshotId`**: alias → the exact host element. The model only ever sees those aliases, and an
 * alias read against any other snapshot — older, newer, or never issued — is refused here, before a request exists,
 * so a stale or invented ref costs zero submits.
 *
 * Why not `RefStabilizer` (`mika-loop-core/.../uistate/RefStabilizer.kt`)? Its numbering and its stale rules are the
 * ones this layer wants, but its table is `@eN → port ref **string**`, and the port would then resolve that string
 * back to an element with `firstOrNull` — the duplicate-ref coin toss again, with the ambiguity merely moved. The
 * table here holds the element itself, keyed by snapshot, so the numbering and the identity travel together.
 * (`stableRefs` stays off on this path: a second numbering layer over the same duplicate refs could only disagree.)
 */
internal class GateScreenPort(
    private val engine: ApprovalEngine,
    /** The display this run is on; a frame from another display is not this run's screen. */
    private val displayId: Int,
    private val packageName: String,
    private val runId: String,
    private val clock: () -> Long,
    /** The observation the loop should read, already captured through F2's path. */
    private val observe: () -> Observation,
    /** The stamp of what the backend holds right now, for the submit-time staleness check. */
    private val latestStamp: () -> ObservationStamp?,
    /** Refusals and accepts are both evidence; the session writes them to the run record. */
    private val onAction: (GateAction) -> Unit = {},
    /**
     * F5C item 4: the model's tool call id for the call in flight, when the adapter knows it.
     *
     * The target ref cannot be the call id: two taps on one row are two calls with one ref, and the gate's
     * at-most-once bookkeeping would see them as one. The adapter otherwise sets [currentCallId] per execution; with
     * neither the port uses its own sequence, which is unique per action too.
     */
    private val toolCallId: () -> String? = { null },
) : ScreenPort {

    /** One action as the gate saw it, for the run record and for a test to assert on. */
    data class GateAction(
        /** The model's tool call id (or the port's own action key when the adapter had none). */
        val toolCallId: String,
        /** The alias the model named, when the action named one. Never the device's own ref. */
        val ref: String?,
        val kind: String,
        val status: ActionStatus,
        val code: String? = null,
        val atMs: Long,
        /** The observation the action was bound to; a refusal names the one that was refused. */
        val snapshotId: String? = null,
    )

    /** One read the model may act on: its id, its frame, and the exact host elements behind its aliases. */
    private class Issued(
        val id: String,
        val generation: Long,
        /** Every element the screen showed, in observation order (what a point is hit-tested against). */
        val elements: List<Element>,
        /** The elements the model was shown, alias → host element. Only these resolve. */
        val byAlias: Map<String, Element>,
        val frameWidth: Int,
        val frameHeight: Int,
    )

    /** Every action this port attempted, in order. */
    val actions: MutableList<GateAction> = java.util.Collections.synchronizedList(mutableListOf())

    /**
     * What the run should do with an app when the task ends — a marker table, nothing is touched.
     *
     * F5C (c): `phone_app_after_task` is offered unconditionally by Mika's tool group, and a port that does not
     * provide this answers every call with `after_task_unavailable`. Ours did not, so the tool was advertised and
     * could never work: VD01 20261128-152547 called it at turns 4, 5 and 6 (two calls in one turn) and at turn 7
     * concluded "The app_after_task tool isn't available" — which was true, and cost the run the turns it needed to
     * finish. The marks are read by [afterTaskMarks] when the run ends; the host owns what to do with them.
     */
    override val afterTask: com.wangzan101.mika.core.uistate.AfterTaskMarks =
        com.wangzan101.mika.core.uistate.AfterTaskMarks()

    /**
     * The read the model is working on, and the only one whose aliases resolve.
     *
     * A snapshot is the identity of one look at the screen; an alias from any other look names an element of *that*
     * look, which may be a different row now. Refusing every other id is the wrong-epoch rule at its cheapest point.
     */
    @Volatile
    private var current: Issued? = null

    /** Reads this port issued, newest last — kept so a refusal can say "stale" rather than "unknown". */
    private val issued = object : LinkedHashMap<String, Issued>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Issued>?): Boolean = size > ISSUED_MEMORY
    }

    private var minted = 0
    private var actionSeq = 0

    /**
     * The model's id for the call being executed, set by the adapter as the dispatcher starts each one
     * ([com.wangzan101.mika.core.tool.ToolDispatcher.onCallId]).
     *
     * A field rather than a lookup because the value the run wants is the loop's own, which exists only while a call
     * is executing; the constructor's [toolCallId] stays for a caller that can answer it without a dispatcher.
     */
    @Volatile
    var currentCallId: String? = null

    /**
     * CAP-2: the field the last text write went into.
     *
     * A submitting key names no element of its own, and the read the model holds was captured before the write, so
     * its `focused` flag cannot answer "which field is focused now". This is the one fact the port itself knows.
     */
    @Volatile
    private var lastTyped: Element? = null

    private fun callId(): String? = currentCallId ?: toolCallId()

    /**
     * The last action the device accepted but has not finished, if any.
     *
     * Stop reports this separately from how long the loop took to stop: an input already handed to the backend
     * cannot be recalled, and calling it part of the stop latency would hide a real action from the record.
     */
    fun inFlightAction(): GateAction? = actions.lastOrNull { it.status == ActionStatus.DISPATCHED }

    /** The generation the model's frames are stamped with; a submit must carry it or a newer one. */
    val observationGeneration: Long get() = current?.generation ?: 0L

    override suspend fun snapshot(): ScreenSnapshot {
        val obs = observe()
        val read = issue(obs)
        current = read
        return render(obs, read)
    }

    /**
     * A read that does not renumber (Mika's own rule for `peek`: 「读一屏但不登记编号」).
     *
     * Minting a new snapshotId here would make the observation the model is holding stale a moment after it was
     * issued, and every real tap would be refused for a frame the model never saw: `ScreenSession` peeks before each
     * action and on every effect check. Elements therefore keep the alias they were issued under; a control that
     * appeared since is shown under its host ref, which resolves to nothing and is refused if named.
     */
    override suspend fun peek(): ScreenSnapshot {
        val obs = observe()
        val read = current ?: return snapshot()
        return render(obs, read)
    }

    override suspend fun screenshotPng(): ByteArray? = null

    override suspend fun tapRef(ref: String, snapshotId: String): ActionResult {
        val read = lookup(snapshotId) ?: return refused(unknownSnapshot(snapshotId), snapshotId)
        val named = read.byAlias[ref] ?: return refuse(ref, "tap", "ref_not_in_observation", snapshotId)
        // A row's words are usually a child TextView that the accessibility click does nothing on; the thing to tap
        // is the control around it. Same rule as a point tap, applied to the element's own centre, so an alias and a
        // point on one row cannot disagree about which element the tap means.
        val target = named.takeIf { it.actionable }
            ?: controlAt(read, centreX(named), centreY(named), named)
            ?: return refuse(ref, "tap", "element_not_actionable", snapshotId)
        return submit(target, ref, "tap", ActionParams.Tap, read)
    }

    /**
     * F5C item 2: a point tap, in the frame the observation advertised.
     *
     * The loop converts the model's 0–999 coordinates with `toPx(x, snapshot.width)`, so what arrives here is device
     * pixels in exactly that frame (`render` advertises the read's own frame, never a new one). The point is
     * hit-tested against the read the model was given and becomes a tap on the smallest actionable element that
     * contains it; `point_not_addressable` is only for a point nothing actionable contains.
     */
    override suspend fun tapXY(x: Int, y: Int): ActionResult {
        val read = current ?: return refused("point_not_addressable", null)
        val hit = controlAt(read, x, y, null) ?: return refused("point_not_addressable", read.id)
        // Submitted as an element tap: the gate judges a named element, which is the thing the point landed on.
        return submit(hit, null, "tap", ActionParams.Tap, read)
    }

    override suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult {
        val named = ref ?: return refused("no_target_ref", snapshotId)
        val read = lookup(snapshotId ?: current?.id) ?: return refused(unknownSnapshot(snapshotId), snapshotId)
        val element = read.byAlias[named] ?: return refuse(named, "type", "ref_not_in_observation", read.id)
        val result = submit(element, named, "type", ActionParams.SetText(text), read)
        // A write the gate refused did not reach the screen; one the device accepted (even if its own read-back
        // could not prove it) did. Only the former must not be offered as an Enter target.
        if (result !is ActionResult.Failed || result.reason == "text_not_landed") lastTyped = element
        return result
    }

    /**
     * Clear a field.
     *
     * CAP-2 addendum (G1 gap #2): `ref = null` is Mika's "the focused field" — `ScreenPort.clearAt` calls
     * `tapXY` then `clearText(null, null)`, and refusing it meant a point-based clear could never work. The
     * focused editor of the read the model is looking at is the field; with none focused the refusal is typed.
     */
    override suspend fun clearText(ref: String?, snapshotId: String?): ActionResult {
        val read = lookup(snapshotId ?: current?.id) ?: return refused(unknownSnapshot(snapshotId), snapshotId)
        val element = if (ref != null) {
            read.byAlias[ref] ?: return refuse(ref, "clear", "ref_not_in_observation", read.id)
        } else {
            read.elements.firstOrNull { it.focused && it.role == ElementRole.EDIT_TEXT }
                ?: return refused("no_focused_field", read.id)
        }
        return submit(element, ref, "clear", ActionParams.SetText(""), read)
    }

    override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult {
        val requested = snapshotId ?: current?.id
        val read = lookup(requested) ?: return refused(unknownSnapshot(snapshotId), snapshotId)
        val named = ref?.let { r -> read.byAlias[r] ?: return refuse(r, "scroll", "ref_not_in_observation", read.id) }
        val target = named ?: read.elements.firstOrNull { it.scrollable }
        ?: return refused("no_scrollable_target", read.id)
        return submit(target, ref, "scroll", ActionParams.Scroll(if (down) "forward" else "backward"), read)
    }

    /**
     * A swipe names two points and no element.
     *
     * Kept refused: the host models a swipe as its own kind and judges it by the point the finger lands on, and
     * turning a refused gesture into a submitted one is a widening of what the loop can do that this task does not
     * cover. `phone_gesture` (multi-point paths) reaches the same place.
     *
     * F5C item 3: its own code, not `point_not_addressable`. Sharing that string with [tapXY] is what misled the
     * model on VD01 20261128-144751 turn 11: it had tapped a point and been told `point_not_addressable`, then
     * wrote "scrolling failed earlier with point_not_addressable" and reached for a swipe — the refusal of a
     * *gesture* read as the refusal of a *scroll*. A tool that cannot do something says which tool cannot.
     */
    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): ActionResult =
        refused("gesture_not_addressable", current?.id)

    /**
     * F5C item 3: back, through the old loop's own global-action path (`ActionParams.Back`, the window as target).
     *
     * Not a tap on a guessed "up" control: back names no element, which is why the gate can judge it and why it can
     * never reach something the model was not shown. It goes through [submitTarget] like every other action, so the
     * stop latch, the ledger and the display binding are the same ones.
     */
    override suspend fun back(): ActionResult = submitGlobal("back", ActionParams.Back)

    /**
     * One key press.
     *
     * A key that **submits** (Enter, Search) sends whatever is focused, so the gate refuses a bare one by name
     * (`key_submit_needs_field`): there is no element an approval could be bound to. The engine already models the
     * correct shape — an [ActionParams.EditorAction] on the field the text went into (`DisplayAgentStep.kt:1349`) —
     * and the device layer turns it into a tap on the keyboard's own action key (or, when the IME is not shown, the
     * same ENTER press the old loop makes). This port binds it to the focused editable field of the read the model
     * is looking at, or failing that to the field the last write went into, and only refuses when there is no such
     * field at all. Approval is unchanged: the gate classifies an editor action as `IME_SUBMIT` and asks the
     * authenticator (hands-off still only covers what the send guard does not call a send).
     *
     * Measured: Messages 20261129-095514 typed the recipient and then `phone_press_key` Enter was refused, so the
     * run could not confirm the recipient and ended "not done"; Chrome 20261129-094931 typed the URL and its Enter
     * was refused as well. Mika's own `phone_type_text` calls this for `pressEnter`, so the refusal also made that
     * argument dead on this path.
     */
    override suspend fun pressKey(keyCode: Int): ActionResult {
        val spec = KeySpec.of(keyCode)
        if (spec == null || !spec.submits) return submitGlobal("key", ActionParams.Key(keyCode))
        val read = current ?: return refused("key_submit_needs_field", null)
        val typed = lastTyped
        val field = read.elements.firstOrNull { it.role == ElementRole.EDIT_TEXT && it.focused }
            ?: typed?.let { t -> read.elements.firstOrNull { it.ref == t.ref && it.pkg == t.pkg && it.windowId == t.windowId } }
            ?: return refused("key_submit_needs_field", read.id)
        return submit(field, null, "editor", ActionParams.EditorAction(spec.wire), read)
    }

    /**
     * A launch is not an input event, so it does not go through this port.
     *
     * The host launches apps through its own seam (`EngineSession`'s launcher, which checks the app is installed and
     * allowed); routing it through the action gate here would be a second launch path with its own rules. Mika's
     * phone_launch_app tool is therefore supplied by the host adapter, and this port refuses it rather than pretend.
     */
    override suspend fun openApp(packageName: String, cold: Boolean): ActionResult = refused("launch_not_an_input", null)

    override suspend fun waitStable(timeoutMs: Long): Boolean = true

    override suspend fun listApps(): List<Pair<String, String>> = emptyList()

    // ---- the one place an input is asked for -------------------------------------------------

    private fun lookup(snapshotId: String?): Issued? {
        if (snapshotId == null) return current
        val read = issued[snapshotId] ?: return null
        // Only the read the model is looking at resolves: an older one describes rows that may have moved.
        return read.takeIf { it === current }
    }

    private fun unknownSnapshot(snapshotId: String?): String =
        if (snapshotId != null && issued.containsKey(snapshotId)) "snapshot_stale" else "snapshot_unknown"

    private fun submit(
        element: Element,
        alias: String?,
        kind: String,
        params: ActionParams,
        read: Issued,
    ): ActionResult = submitTarget(
        ActionTarget(
            ref = element.ref,
            pkg = element.pkg,
            windowId = element.windowId,
            windowType = WindowType.APPLICATION,
            role = element.role,
            label = element.label ?: element.value,
            // The run's own display: the engine checks the whole observation is on it, so an action on a virtual
            // display must say so or it would be refused as "wrong display" for a screen that is exactly right.
            displayId = displayId,
        ),
        alias, kind, params, read,
    )

    /**
     * An action that names no element, only the window it acts on — the old loop's `backTarget()`.
     *
     * The window is read fresh, because nothing here depends on an alias: the honest target is whatever app is in
     * front now. No readable window is a refusal rather than a guessed package; a back the gate cannot bind to an app
     * is not one it should dispatch.
     */
    private fun submitGlobal(kind: String, params: ActionParams): ActionResult {
        val obs = observe()
        val window = foreground(obs) ?: return refused("no_foreground_window", current?.id)
        val read = current ?: issue(obs).also { current = it }
        return submitTarget(
            ActionTarget(
                ref = "",
                pkg = window.pkg,
                windowId = window.windowId,
                windowType = window.type,
                displayId = displayId,
            ),
            null, kind, params, read,
        )
    }

    private fun submitTarget(
        target: ActionTarget,
        alias: String?,
        kind: String,
        params: ActionParams,
        read: Issued,
    ): ActionResult {
        val key = callId()?.takeIf { it.isNotBlank() } ?: "a${++actionSeq}"
        val request = ActionRequest(
            actionId = "$runId-$key-${clock()}",
            // F5C item 4: the model's call, never the target ref. Two taps on one row are two calls.
            toolCallId = key,
            observationGeneration = read.generation,
            target = target,
            params = params,
            deadline = clock() + ACTION_DEADLINE_MS,
        )
        // Recorded as *dispatched* before the call returns: an input the device has accepted is in flight from the
        // moment it is handed over, and stop has to be able to report that fact even if the commit is still running.
        val at = record(key, alias, kind, ActionStatus.DISPATCHED, null, read.id)
        // The gate may refuse for any of its own reasons; the loop only ever sees a typed result.
        val result: FlowResult = runCatching { engine.submit(request) }.getOrElse {
            synchronized(actions) { if (at < actions.size) actions.removeAt(at) }
            return refuse(alias, kind, "gate_error", read.id)
        }
        val status = result.action.status
        val code = result.action.reason
        val final = GateAction(key, alias, kind, status, code, clock(), read.id)
        synchronized(actions) { if (at < actions.size && actions[at].toolCallId == key) actions[at] = final else actions += final }
        onAction(final)
        return when (status) {
            ActionStatus.COMPLETED -> ActionResult.Ok(changed = true)
            ActionStatus.DISPATCHED -> ActionResult.Ok(changed = null)
            // The host cannot say what happened: the model must reconcile, never be told it worked.
            ActionStatus.UNKNOWN -> ActionResult.Failed("unknown_outcome")
            ActionStatus.NOT_DISPATCHED -> ActionResult.Failed(code ?: "refused")
        }
    }

    // ---- aliases ------------------------------------------------------------------------------

    /** The elements a read may expose. A blocked app is not readable: its screen is handed over empty. */
    private fun exposed(obs: Observation): List<Element> = if (obs.blockedApp) emptyList() else obs.elements

    /**
     * Mint `@e1..@eN` for one read, over the rows Mika will actually show.
     *
     * Numbering starts again per read on purpose: `analysis/@e4` and `network/@e4` are different rows, and a table
     * keyed by snapshot is what keeps them apart. A wrapper the table would not print (no name, no action, no scroll)
     * gets no alias, so every alias names something the model can point at.
     */
    private fun issue(obs: Observation): Issued {
        val elements = exposed(obs)
        val id = "s${++minted}"
        val byAlias = LinkedHashMap<String, Element>(elements.size)
        elements.filter(::shown).forEachIndexed { i, e -> byAlias["@e${i + 1}"] = e }
        val read = Issued(
            id = id,
            generation = obs.generation,
            elements = elements,
            byAlias = byAlias,
            frameWidth = elements.maxOfOrNull { it.bounds.right } ?: 0,
            frameHeight = elements.maxOfOrNull { it.bounds.bottom } ?: 0,
        )
        issued[id] = read
        return read
    }

    /** Whether Mika's element table prints this row — the same predicate as `UiElement.meaningful`. */
    private fun shown(e: Element): Boolean =
        !(e.label.isNullOrBlank() && e.value.isNullOrBlank()) || e.actionable || e.scrollable ||
            e.role == ElementRole.EDIT_TEXT

    /**
     * The host's observation as Mika's snapshot, with [read]'s aliases.
     *
     * The frame advertised is the read's own, never the fresh observation's: the model's coordinates were converted
     * against that frame, so a re-read that saw a slightly different set of rows must not move the grid under them.
     */
    private fun render(obs: Observation, read: Issued): ScreenSnapshot {
        val elements = exposed(obs)
        // By identity, so a peek that moved nothing keeps every alias and one that moved a row does not hand its alias
        // to whatever now sits at the same index.
        val aliasOf = read.byAlias.entries.associate { (a, e) -> identity(e) to a }
        val window = foreground(obs)
        return ScreenSnapshot(
            snapshotId = read.id,
            packageName = window?.pkg ?: packageName,
            elements = elements.map { e -> toElement(e, aliasOf[identity(e)] ?: e.ref, read.frameWidth, read.frameHeight) },
            width = read.frameWidth,
            height = read.frameHeight,
            // A blocked app is not readable: the loop must not be handed its labels.
            protected = obs.blockedApp,
            hasWindow = obs.windows.isNotEmpty(),
        )
    }

    private fun identity(e: Element): String =
        "${e.pkg}\u0000${e.windowId}\u0000${e.ref}\u0000${e.label}\u0000${e.value}\u0000${e.bounds}"

    /**
     * The control a point means: the smallest actionable element containing it.
     *
     * Smallest, not largest: a page-level container contains every point on the screen and tapping it is a tap on
     * nothing. Null when nothing actionable contains the point — the one case that is `point_not_addressable`.
     */
    private fun controlAt(read: Issued, x: Int, y: Int, exclude: Element?): Element? =
        read.elements
            .filter { e ->
                e !== exclude && e.visible && e.actionable &&
                    x >= e.bounds.left && x < e.bounds.right && y >= e.bounds.top && y < e.bounds.bottom
            }
            .minByOrNull { (it.bounds.right - it.bounds.left).toLong() * (it.bounds.bottom - it.bounds.top) }

    private fun centreX(e: Element): Int = (e.bounds.left + e.bounds.right) / 2

    private fun centreY(e: Element): Int = (e.bounds.top + e.bounds.bottom) / 2

    private fun foreground(obs: Observation): Window? =
        obs.windows.lastOrNull { it.type == WindowType.APPLICATION } ?: obs.windows.lastOrNull()

    private fun refused(code: String, snapshotId: String?): ActionResult {
        record(key(), null, "refused", ActionStatus.NOT_DISPATCHED, code, snapshotId)
        return ActionResult.Failed(code)
    }

    private fun refuse(ref: String?, kind: String, code: String, snapshotId: String?): ActionResult {
        record(key(), ref, kind, ActionStatus.NOT_DISPATCHED, code, snapshotId)
        return ActionResult.Failed(code)
    }

    private fun key(): String = callId()?.takeIf { it.isNotBlank() } ?: "a${++actionSeq}"

    /** Appends one entry and answers its index, so the caller can replace it with the final status. */
    private fun record(
        toolCallId: String,
        ref: String?,
        kind: String,
        status: ActionStatus,
        code: String?,
        snapshotId: String?,
    ): Int {
        val action = GateAction(toolCallId, ref, kind, status, code, clock(), snapshotId)
        synchronized(actions) { actions += action; return actions.size - 1 }
    }

    /**
     * The host's observation as Mika's element table.
     *
     * Centres stay in device pixels (the port's own unit, which `ScreenJson` normalises against the frame); bounds and
     * the frame are in that same pixel space and become the 0–999 grid the model's coordinates use, so a point, a
     * row's centre and the loop's `toPx` all mean the same place.
     */
    /**
     * The host's element as Mika's [UiElement], with every fact the table can print (CAP-2 addendum, G1 gap #3).
     *
     * `resourceId`, `states`, `hint`/`placeholder`, `searchField` and `editable` were dropped here: the model could
     * not see that a switch is on, `ActionEffect` could not see a toggle happen, and `phone_extract`/`phone_dialog`
     * read the (still empty) window tree. `editable` is the host's own answer: after CAP-2 the host role is
     * `EDIT_TEXT` exactly when the node reports `isEditable` (ACTION_SET_TEXT) or is an EditText —
     * `ElementRoles.of`. `ScreenSnapshot.windows` stays empty for now: the observation carries no window tree, so
     * `phone_extract`/`phone_dialog` still answer empty until a later task builds it; the port can only say that
     * much.
     */
    private fun toElement(e: Element, alias: String, width: Int, height: Int): UiElement = UiElement(
        ref = alias,
        role = roleOf(e),
        name = e.label ?: e.value.orEmpty(),
        centerX = centreX(e),
        centerY = centreY(e),
        bounds = listOf(
            normalize(e.bounds.left, width), normalize(e.bounds.top, height),
            normalize(e.bounds.right, width), normalize(e.bounds.bottom, height),
        ),
        resourceId = readableResourceId(e.ref),
        clickable = e.actionable,
        editable = e.role == ElementRole.EDIT_TEXT,
        scrollable = e.scrollable,
        // The words on an empty field are its placeholder, not content: `hint` marks the row, `placeholder` is the
        // text. Both come from the collector's own `hint` (ElementCollect.kt), never from the label.
        hint = e.role == ElementRole.EDIT_TEXT && e.value.isNullOrEmpty() && !e.hint.isNullOrEmpty(),
        focused = e.focused,
        secret = e.sensitiveField,
        placeholder = e.hint?.takeIf { e.role == ElementRole.EDIT_TEXT },
        searchField = e.searchField,
        states = buildSet {
            if (e.checked == true) add(UiStates.CHECKED)
            if (e.selected) add(UiStates.SELECTED)
            if (!e.enabled) add(UiStates.DISABLED)
        },
    )

    /**
     * Mika's `readableResourceId` (`ScreenReader.kt:310`): the short id after the last `/`, only when it is a word
     * (`^[A-Za-z0-9_]{4,}$` with at least three letters) — `android:id/title` is a word too, but so is every row
     * on Settings; the value is the extract/query contract, not an identity. A positional `path:` ref is never an id.
     */
    private fun readableResourceId(ref: String): String? {
        if (ref.startsWith("path:")) return null
        val short = ref.substringAfterLast('/')
        return short.takeIf {
            Regex("^[A-Za-z0-9_]{4,}$").matches(it) && Regex("[A-Za-z]{3}").containsMatchIn(it)
        }
    }

    /** The host's role names, as the strings Mika's element table prints. */
    private fun roleOf(e: Element): String = when (e.role) {
        ElementRole.TEXT -> "text"
        ElementRole.EDIT_TEXT -> "edittext"
        ElementRole.BUTTON -> "button"
        ElementRole.IMAGE -> "image"
        ElementRole.LIST_ITEM -> "listitem"
        ElementRole.CHECKBOX -> "checkbox"
        ElementRole.OTHER -> "other"
    }

    private companion object {
        /** One action's own budget; the engine's gate re-checks the stop latch inside it. */
        const val ACTION_DEADLINE_MS = 10_000L

        /** How many reads the port remembers, so a refusal can say "stale" rather than "unknown". */
        const val ISSUED_MEMORY = 8
    }
}

/**
 * The observation a run is looking at, with the identity a stale check needs.
 *
 * Kept separate from [GateScreenPort] so the loop's model of "what I was looking at" and the gate's do not drift:
 * this is built from the same [Observation] the port hands to the snapshot.
 */
internal data class BoundObservation(
    val displayId: Int,
    val generation: Long,
    val packageName: String?,
    val capturedAtMs: Long,
) {
    /** Whether this binding still describes [obs]: same display, same or newer generation, same app. */
    fun bindsTo(obs: Observation): Boolean =
        obs.displayId == displayId && obs.generation >= generation && obs.windows.firstOrNull()?.pkg == packageName

    companion object {
        fun of(obs: Observation) = BoundObservation(
            displayId = obs.displayId,
            generation = obs.generation,
            packageName = obs.windows.firstOrNull()?.pkg,
            capturedAtMs = obs.capturedAt,
        )
    }
}
