package dev.pocketagent.agent.display

import dev.pocketagent.agent.ModelPrompts
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.agent.OutgoingAttachment
import dev.pocketagent.agent.promptParts
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ToolSpec
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.Turn
import dev.pocketagent.agent.usage.UsageAttempts
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.RoleBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/**
 * The loop's planner, backed by the model.
 *
 * One turn, one tool call: the model reads the nodes the observation produced and answers with the single next
 * thing to do. It is deliberately not asked for a plan — a plan made without seeing the screen is what the old
 * `steps` guess was, and the screen is the only thing that knows what is actually tappable.
 *
 * The model is never given `open_app`: which app to open is decided before the loop starts, from the owner's
 * sentence, so a model cannot wander into an app the owner did not ask for. Everything it *can* name refers to a
 * ref minted for this observation, which is why a stale or invented ref is refused rather than resolved.
 */
internal class ModelDisplayPlanner(
    private val client: ChatClient,
    private val model: String,
    private val language: String,
    private val timeoutMs: Long = 25_000,
    attachments: List<OutgoingAttachment> = emptyList(),
    private val trace: dev.pocketagent.agent.ModelTrace? = null,
    private val observeThought: (() -> ScreenThought)? = null,
    /** The provider streams, so a call that went silent is noticed at once and one still thinking is left to finish. */
    private val streams: Boolean = false,
    /**
     * W5c: the other providers to try when this one cannot answer right now.
     *
     * Null is the single-provider world and every existing caller and test keeps it. A non-null list is only
     * consulted after [client]'s provider has failed in a way that produced nothing — a wrong key or an empty
     * account is reported, never walked, for the same reason the planner does not walk it.
     */
    private val failover: dev.pocketagent.agent.display.PlannerFailover? = null,
    /**
     * The frozen main binding this planner's client was built from, or null for a test/replay with a bare client.
     *
     * It is what the usage row and a verified mark name, so a screen step is attributed to the account that actually
     * received it (review P1, Old-screen billing). The fallback bindings live in [failover].
     */
    private val binding: RoleBinding.Ready? = null,
    /** The settings (address, model, level) the main client was built from; null for a bare test client. */
    private val settings: ModelSettings? = null,
    /** The user message this run belongs to, carried from the send that started it. */
    private val requestId: String? = null,
    /** The run this planner was built for; a late callback still books to it (never to the next active run). */
    private val runId: String? = null,
    /**
     * The bundled guide for the app this task drives, or null when there is none.
     *
     * Resolved once when the loop is built, not per turn: the segment must be byte-identical across turns for the
     * provider's prefix cache to hold, and re-resolving per turn would also mean re-reading an asset on every
     * step. Null (the default) keeps every existing caller and test working unchanged.
     */
    private val knowledge: String? = null,
    /** The owner's date as `YYYY-MM-DD`, or null when it could not be read (see [ModelPrompts.displayLoopSystem]). */
    private val today: String? = null,
    /**
     * What is installed on this phone, read when the plan needs it (TOOLS-1124 §2).
     *
     * A lambda rather than a list so a planner built once does not answer with a list from before the owner installed
     * something. Null (the default) is the old world: `list_apps` then answers "unavailable" instead of pretending the
     * phone has no apps, and every existing caller and test keeps working unchanged.
     */
    private val installedApps: (() -> List<dev.pocketagent.agent.knowledge.AppNameResolver.InstalledApp>)? = null,
    /**
     * Launches [pkg] on the task's own display, or answers false when it cannot (TOOLS-1124 §2).
     *
     * The loop cannot do this itself: the app has to be started through the lease's shell on the display the run is
     * bound to, which is the session's business. Null means this host cannot open an app mid-run, and `open_app` then
     * answers "not available here" rather than leaving the model to guess that the tap failed.
     */
    private val openApp: ((pkg: String) -> Boolean)? = null,
    /**
     * Whether [pkg] could be opened at all: installed, has a launcher entry, not on the blocklist (TOOLS-1124
     * follow-up §3).
     *
     * Checked *before* [openApp], so the answer does not depend on the launch seam repeating the same judgement — a
     * seam that forgot one of them would turn a bank app into an ordinary tap-away from the run. Null means this host
     * cannot answer, and then the blocklist and the installed list are still checked below.
     */
    private val launchable: ((pkg: String) -> dev.pocketagent.agent.LaunchTarget.Refusal?)? = null,
    /**
     * F8-FILE: the owner's granted folders, or null when this host has none.
     *
     * Null is not "a sandbox that refuses everything": the four file tools are then not announced at all, because a
     * model told about `write_file` on a phone where no folder is granted spends a turn learning that. The sandbox
     * itself is still the only thing that touches a provider, and its approval seam is the owner's card.
     */
    private val files: dev.pocketagent.agent.files.FileTools? = null,
    /**
     * M9: one call's cost, after it finished, for the usage book.
     *
     * Here rather than in the loop because this is the one place a display step's request is made — a callback
     * belongs to the seam that owns the request, and every caller (a run, a continuation, a fresh start) then
     * records through the same path without its own copy of the bookkeeping.
     *
     * [step] is the loop's turn, [attempt] the logical attempt (`askTwice` may send one step twice), and [turn] the
     * transport's own answer, or null when it failed. The book deduplicates on those coordinates, so a success and a
     * terminal callback cannot be counted twice.
     */
    private val onUsage: ((UsageSample) -> Unit)? = null,
    // Reads a screen the tree could not describe (see `TextScreenPlanner`). Both capabilities on one planner:
    // the loop picks the vocabulary by what the view has, not by which implementation it holds.
) : DisplayPlanner, TextScreenPlanner, TurnAwarePlanner, VisionPlanner {

    /** One model call, as the usage book wants it: who, which attempt, and what the provider said it cost. */
    data class UsageSample(
        val model: String,
        val step: Int,
        val attempt: Int,
        val turn: dev.pocketagent.llm.Turn?,
        val phase: String = "screen",
        /** The account that actually made the call; empty only for a test/replay with no binding. */
        val accountId: String = "",
        /** The wire format that actually made the call. */
        val providerId: String = "",
        /** `main` or `fallback`, as the chain names it. */
        val role: String = "main",
        /** The user message this call counts toward, for "requests today". */
        val requestId: String? = null,
        /** The run frozen when this planner was built; null for a bare test client. */
        val runId: String? = null,
        /**
         * The one book identity for this actual dispatch, minted before the request and reused by its terminal
         * callback, so a success and a failure report of the same send can never become two rows.
         */
        val attemptId: String? = null,
    )

    interface ScreenThought {
        fun append(piece: String)
        fun finish()
    }

    /** One reminder per run when the model talks instead of acting (Mika's TurnPolicy.afterEmpty). */
    private val reply = ReplyFallback()
    private val textAttachments = attachments.promptParts(includeImages = false)
    private var images = attachments.filter { it.isImage }.promptParts()

    private fun promptParts(text: String): List<Part> =
        (listOf(Part.Text(text)) + textAttachments + images).also { images = emptyList() }

    /**
     * Watched while a model request is in flight (VD-1124 a22).
     *
     * A request can take minutes on a hidden display; if the display goes away meanwhile the run has nothing to read
     * afterwards, and waiting out the model only delays the owner's answer. [ask] asks this on its own cadence, and a
     * true answer cancels the in-flight call.
     *
     * Null (every test, a host with no device layer) means nothing is watched and the call runs as before.
     */
    var whileWaiting: (() -> Boolean)? = null

    /**
     * How many answers *inside one step* a turn may spend: `list_apps`/`open_app`, and the file tools (F8-FILE).
     *
     * Three is the measured chain: find the package, open the app, act. A fourth is a model that is not converging,
     * and the answer it gets is a sentence saying so rather than another chance. File calls share the same counter
     * because the failure is the same one: a model asking question after question instead of acting on a screen it
     * has already read.
     */
    private val MAX_IN_TURN_ASKS = 3

    /**
     * The reminder owed to the model on its next request, if any.
     *
     * It has to travel in the *request*, not just in the verdict: a reminder the model never reads is a comment.
     * Set when a turn talked instead of acting, cleared as soon as it has been sent.
     */
    private var pendingReminder: String? = null

    override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool =
        next(userText, nodes, done, TurnContext(turn = 0, maxTurns = Int.MAX_VALUE))

    override suspend fun next(
        userText: String,
        nodes: List<PlanningNode>,
        done: List<String>,
        context: TurnContext,
    ): DisplayTool {
        val request = ChatRequest(
            model = model,
            messages = listOf(
                Message.System(ModelPrompts.displayLoopSystem(language, knowledge, today)),
                Message.User(
                    promptParts(
                        userText + "\n\n" + ModelPrompts.displayLoopScreen(nodes, done) +
                                ModelPrompts.turnNotice(context) + takeReminder(),
                    ),
                ),
            ),
            tools = offered(context),
            stream = false,
            timeoutMs = timeoutMs,
            // a20: this loop's whole job is to act. A prose answer here spends four to six seconds and the turn,
            // and three in a row end the run as MODEL_NO_ACTION (measured on 5560, `turn tool=NoAction`).
            requireToolUse = true,
        )
        val turn = ask(request, step = context.turn, phase = "screen")
        return turnToTool(turn, answered = request, nodes = nodes, step = context.turn, phase = "screen")
    }

    override suspend fun nextFromText(
        userText: String,
        lines: List<dev.pocketagent.agent.display.OcrLineView>,
        quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
        done: List<String>,
    ): DisplayTool {
        val request = ChatRequest(
            model = model,
            messages = listOf(
                Message.System(ModelPrompts.displayLoopSystem(language, knowledge, today)),
                Message.User(
                    promptParts(
                        userText + "\n\n" + ModelPrompts.displayLoopTextScreen(language, lines, quality, done) +
                                takeReminder(),
                    ),
                ),
            ),
            tools = offered(),
            stream = false,
            timeoutMs = timeoutMs,
            // a20: this loop's whole job is to act. A prose answer here spends four to six seconds and the turn,
            // and three in a row end the run as MODEL_NO_ACTION (measured on 5560, `turn tool=NoAction`).
            requireToolUse = true,
        )
        val turn = ask(request, phase = "screen-text")
        // A page read from its picture can still ask which apps exist: the answer travels as text and the next turn
        // is planned against the same lines, so there is nothing to rebuild.
        return turnToTool(turn, answered = request, nodes = null, phase = "screen-text")
    }

    /**
     * M06b: one turn for a screen with neither a tree nor readable text.
     *
     * The system prefix is untouched — the vision section is appended to the user message, so the provider's
     * prefix cache stays valid and this path cannot change how a normal turn is phrased. Only the three tools a
     * vision-only screen supports are offered.
     */
    override suspend fun nextVision(
        userText: String,
        done: List<String>,
        context: TurnContext,
    ): DisplayTool {
        val request = ChatRequest(
            model = model,
            messages = listOf(
                Message.System(ModelPrompts.displayLoopSystem(language, knowledge, today)),
                Message.User(
                    promptParts(
                        userText + "\n\n" + ModelPrompts.displayLoopVision(language, done) +
                                ModelPrompts.turnNotice(context) + takeReminder(),
                    ),
                ),
            ),
            tools = VISION_TOOLS,
            stream = false,
            timeoutMs = timeoutMs,
            // a20: this loop's whole job is to act. A prose answer here spends four to six seconds and the turn,
            // and three in a row end the run as MODEL_NO_ACTION (measured on 5560, `turn tool=NoAction`).
            requireToolUse = true,
        )
        val turn = ask(request, step = context.turn, phase = "vision")
        return turnToTool(turn, step = context.turn, phase = "vision")
    }

    /**
     * The tools this planner may name right now (TOOLS-1124 follow-up §2).
     *
     * `open_app` is left out when [openApp] is null. Announcing a tool whose only possible answer is "unavailable on
     * this host" spends a turn to learn something the prompt could have said by omission — and a model that reads it
     * as a real option will keep picking it. `list_apps` stays: reading the list is useful even when nothing here can
     * launch, and its answer is a fact rather than a failure.
     */
    private fun offered(context: TurnContext? = null): List<ToolSpec> {
        val names = context?.withheld.orEmpty()
        // The file tools are offered only while the owner has a folder to give: with none, every one of them would
        // answer "not authorized", which is a turn spent learning something the prompt can say by omission.
        val folders = files?.takeIf { it.hasGrants() }?.let { dev.pocketagent.agent.files.FileTools.SPECS }.orEmpty()
        return (TOOLS + folders).filter {
            it.name !in names && (it.name != "open_app" || openApp != null)
        }
    }

    /** The reminder this request owes the model, consumed as it is read. */
    private fun takeReminder(): String {
        val line = pendingReminder ?: return ""
        pendingReminder = null
        return "\n\n$line"
    }

    /**
     * A provider turn as the loop's vocabulary.
     *
     * Three things can be wrong with a turn that carries no call, and they are not the same:
     *
     *  - the call is there but written into the text (DeepSeek's DSML, Qwen's `<tool_call>`). Mika's repair
     *    rebuilds it and we act on it; if it cannot be rebuilt the markup is stripped so the owner is never shown
     *    gibberish.
     *  - the model narrated what it would do and did nothing. Waiting would re-read the same screen and ask
     *    again, so it is told once; after that the silence stands and the loop moves on.
     *  - nothing at all was said. Same reminder, different wording.
     */
    private suspend fun turnToTool(
        turn: dev.pocketagent.llm.Turn,
        answered: ChatRequest? = null,
        nodes: List<PlanningNode>? = null,
        /**
         * How many app-tool answers this turn has already spent (TOOLS-1124 follow-up §1).
         *
         * Passed explicitly rather than inferred from recursion depth: the previous version recursed without
         * [answered], so the *second* ask built no request and the whole chain collapsed to a wait. A named counter
         * makes "at most [MAX_IN_TURN_ASKS]" a fact about this function rather than about how it happens to call itself.
         */
        asks: Int = 0,
        /** The loop's turn and the path it was read on, carried so a nested ask reports where it happened. */
        step: Int = 0,
        phase: String = "screen",
    ): DisplayTool {
        // The two app tools are questions about the phone, not actions on the screen: they are answered here and the
        // model is asked once more with the answer. One extra call per ask, capped, and the loop still sees one tool.
        when (val answer = answerInsideTurn(turn, answered, asks)) {
            // The turn is over. A wait says exactly that: nothing was done to this screen, and the loop's next read
            // is the app that was just opened.
            AppAnswer.Stop -> return DisplayTool.Wait
            is AppAnswer.Opened -> {
                // It acted: a reminder from an earlier talking turn is spent.
                reply.reset()
                return DisplayTool.AppOpened(answer.name)
            }
            is AppAnswer.Continue -> {
                val second = ask(answer.request, step = step, phase = phase)
                return turnToTool(second, answer.request, nodes, asks + 1, step, phase)
            }
            null -> Unit
        }
        val text = turn.text
        if (turn.toolCalls.isEmpty() && text != null && LeakedToolMarkup.hasLeak(text)) {
            val scan = LeakedToolMarkup.scan(text)
            val recovered = scan.calls.firstOrNull()
            if (recovered != null) {
                val safeName = recovered.name.filter { c -> c.isLetter() || c == '_' }.take(32)
                val parsed = parse(
                    dev.pocketagent.llm.ToolCall(id = "leaked", name = recovered.name, argumentsJson = recovered.argsJson),
                )
                if (parsed == null) {
                    DisplayPlanningView.logger("turn call unusable name=$safeName source=leaked")
                    return DisplayTool.Malformed(safeName)
                }
                // a21 item 8: a call recovered from prose is a real call, so it earns the same reset as one the
                // provider sent properly. Without it, a run that recovered kept carrying the "you only talked"
                // reminder into the next turn and was reminded again for a turn that had acted.
                reply.reset()
                return parsed
            }
        }
        val call = turn.toolCalls.firstOrNull()
        val verdict = reply.judge(text, hasToolCall = call != null)
        if (call == null) DisplayPlanningView.logger("turn without a call verdict=${verdict.javaClass.simpleName}")
        return when (verdict) {
            ReplyVerdict.Fine -> {
                if (call == null) {
                    // "Fine" with no call cannot happen (judge is told hasToolCall), but the expression below must
                    // still be exhaustive without inventing an action.
                    reply.reset()
                    DisplayTool.Wait
                } else {
                    val safeName = call.name.filter { c -> c.isLetter() || c == '_' }.take(32)
                    val parsed = parse(call)
                    if (parsed == null) {
                        // a21 item 7: an unknown tool or a call missing its argument is the model's own output being
                        // unusable. It is not a wait (the model did not ask for time), and it must NOT clear the
                        // reminder counter — a model that alternates "talk" and "nonsense" would otherwise never be
                        // reminded. The loop tells it what was wrong and spends the mechanical budget.
                        DisplayPlanningView.logger("turn call unusable name=$safeName")
                        DisplayTool.Malformed(safeName)
                    } else {
                        reply.reset()
                        parsed
                    }
                }
            }
            // A reminder, carried in the *next request* (see [takeReminder]), which is what makes the next turn different
            // from this one.
            ReplyVerdict.TalkOnly -> {
                pendingReminder = ModelPrompts.replyReminder(language, talked = true)
                DisplayTool.NoAction(final = false)
            }
            ReplyVerdict.Empty -> {
                pendingReminder = ModelPrompts.replyReminder(language, talked = false)
                DisplayTool.NoAction(final = false)
            }
            // Reminded already and it did it again: the model will not act (c15). This used to be a wait, which the loop
            // counts as a look at an unchanged screen, and the run ended by telling the owner their phone was stuck.
            ReplyVerdict.GiveUp -> DisplayTool.NoAction(final = true)
        }
    }

    /**
     * Answers one request, asking [whileWaiting] meanwhile: a display that went away stops the call in flight, and
     * nothing else is asked for it. [DisplayGoneWhileWaiting] is its own exception, so it is not a provider's failure.
     */
    private suspend fun ask(request: ChatRequest, step: Int = 0, phase: String = "screen"): Turn {
        val run = currentCoroutineContext()
        val gone = AtomicBoolean()
        val inFlight = AtomicReference<PendingTurn?>()
        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        val watcher = whileWaiting?.let { watch ->
            CoroutineScope(Dispatchers.IO).launch {
                while (true) {
                    delay(WHILE_WAITING_POLL_MS)
                    // One failed query is not "the display is gone": only a confirmed absence cancels.
                    if (!runCatching { watch() }.getOrDefault(false)) continue
                    gone.set(true)
                    inFlight.get()?.cancel()
                    return@launch
                }
            }
        }
        // The caller's own first client is the chain's main entry. A test/replay passes no binding; production's
        // `from` always does, so its rows name the account and level that were dispatched.
        val primary = BoundDisplayModel(binding, settings, client, "main")
        val send = { asked: ChatRequest, bound: BoundDisplayModel ->
            val attempt = trace?.begin("screen", asked)
            val thought = observeThought?.invoke()
            var reasoningSeen = false
            val listener = object : dev.pocketagent.llm.TurnListener {
                override fun onReasoning(piece: String) {
                    reasoningSeen = true
                    attempt?.onReasoning(piece)
                    thought?.append(piece)
                }
                override fun onText(piece: String) { attempt?.onText(piece) }
                override fun onToolDelta() { attempt?.onToolDelta() }
            }
            // M9: which logical attempt this send is. `askTwice` may send the same step twice, and a retry is a
            // second request that cost a second token block — the book counts attempts, not steps.
            val attemptNo = attempts.incrementAndGet()
            // P1-3: unique per actual dispatch, and stable for this send's terminal callback. `UsageAttempts` is the
            // process-wide issuer, so a second stage's planner starting at attempt 1 cannot collide with this one.
            val dispatchId = UsageAttempts.current.next(runId, "screen-$phase-$step", attemptNo)
            val sample: (dev.pocketagent.llm.Turn?) -> UsageSample = { turn ->
                UsageSample(
                    model = bound.settings?.model ?: model,
                    step = step,
                    attempt = attemptNo,
                    turn = turn,
                    phase = phase,
                    accountId = bound.binding?.accountId.orEmpty(),
                    providerId = bound.binding?.providerId.orEmpty(),
                    role = bound.role,
                    requestId = requestId,
                    runId = runId,
                    attemptId = dispatchId,
                )
            }
            try {
                bound.client.start(asked, listener).let { pending ->
                    inFlight.set(pending)
                    if (gone.get()) pending.cancel()
                    pending.await()
                }.also { turn ->
                    if (!reasoningSeen) turn.reasoning?.let { thought?.append(it) }
                    attempt?.finish(turn)
                    onUsage?.invoke(sample(turn))
                }
            } catch (failure: Throwable) {
                attempt?.finish(null, failure)
                // A failed request still happened: recorded with no token block, so the count of real calls is true.
                onUsage?.invoke(sample(null))
                throw failure
            } finally {
                thought?.finish()
            }
        }
        // One member's logical call: `askTwice` owns the retry rule, and the failover hands each member its own
        // retargeted request and client.
        val call = { bound: BoundDisplayModel, asked: ChatRequest ->
            // A fallback's own adapter decides whether it streams; carrying the main planner's flag into it would
            // send stream=true to a provider that only speaks whole replies (a Malformed before any HTTP).
            val streamsHere = bound.settings?.let { dev.pocketagent.llm.ProviderClients.supportsStreaming(it) } ?: streams
            askTwice(asked, run, gone, streamsHere) { next -> send(next, bound) }
        }
        try {
            return failover?.send(request, primary, call) ?: call(primary, request)
        } catch (e: LlmError) {
            if (gone.get()) throw DisplayGoneWhileWaiting()
            throw e
        } finally {
            watcher?.cancel()
        }
    }

    /**
     * One reply that could not be used, or never came, is asked for again. Nothing has been done to the phone yet, and a
     * run of ten turns ended on its first bad one. A provider that answered no (key, quota, rate) is not asked twice.
     */
    private fun askTwice(
        request: ChatRequest,
        run: kotlin.coroutines.CoroutineContext,
        gone: AtomicBoolean,
        streamsHere: Boolean = streams,
        send: (ChatRequest) -> Turn,
    ): Turn = try {
        // Without a stream a hang looks like a long thought: half the time, so it is asked again while the owner waits.
        send(if (streamsHere) streamed(request) else request.copy(timeoutMs = request.timeoutMs / 2))
    } catch (e: LlmError) {
        // The kind and the rule it broke, up to the first thing quoted: what follows can be what the provider sent.
        DisplayPlanningView.logger(
            "model-failed kind=${e.javaClass.simpleName}" +
                ((e as? LlmError.Http)?.let { " code=${it.code}" } ?: "") +
                ((e as? LlmError.Malformed)?.let { " rule=" + brokenRule(it.detail) } ?: ""),
        )
        if (e !is LlmError.Malformed && e !is LlmError.Empty && e !is LlmError.Truncated && e !is LlmError.Timeout) throw e
        if (gone.get()) throw e
        run.ensureActive()
        send(if (streamsHere) streamed(request) else request)
    }

    private fun streamed(request: ChatRequest) =
        request.copy(stream = true)

    /** The display went away while the model was thinking: the run cannot read it any more (VD-1124 a22). */
    class DisplayGoneWhileWaiting : Exception("display gone while waiting for the model")

    /**
     * The second request an `list_apps`/`open_app` call earns, or null when this turn is an ordinary action.
     *
     * The answer is appended as a user turn in the *same* message shape the loop already uses (the screen, then the
     * answer), so the model sees it exactly where it expects to read state. The system prefix is untouched, which
     * keeps the provider's prefix cache valid across the pair.
     */
    /**
     * What one app-tool call earns: another request, or the end of this turn.
     *
     * [Stop] is its own value rather than a null `ChatRequest`, because null already means "this was not an app
     * tool" and the caller must then go on to parse the turn normally. Collapsing the two would either drop a real
     * action or continue the conversation against a screen that no longer exists.
     */
    private sealed interface AppAnswer {
        data class Continue(val request: ChatRequest) : AppAnswer
        data object Stop : AppAnswer
        data class Opened(val name: String) : AppAnswer
    }

    /**
     * The answer a turn's tool call owes *inside this step*, or null when it is an ordinary action.
     *
     * Two families live here: the app tools (which app to work in next, answered from the phone) and the file tools
     * (F8-FILE: what the owner granted, answered from the sandbox). Both are questions about something other than the
     * screen — answering one costs a second call instead of a step — so they share one counter and one shape, and
     * neither can be answered by acting.
     */
    private suspend fun answerInsideTurn(
        turn: dev.pocketagent.llm.Turn,
        answered: ChatRequest?,
        asks: Int,
    ): AppAnswer? {
        if (answered == null) return null
        val call = turn.toolCalls.firstOrNull() ?: return null
        val fileTools = files
        val isFileTool = call.name in dev.pocketagent.agent.files.FileTools.NAMES
        if (!isFileTool && call.name != "list_apps" && call.name != "open_app") return null
        if (asks >= MAX_IN_TURN_ASKS) {
            // Over budget: the model is told in plain words and gets no further request. It travels as the pending
            // reminder — the same channel a "you talked instead of acting" nudge uses — because the alternative,
            // one more request carrying only a refusal, is a fourth call and a loop that never ends.
            pendingReminder = "${call.name}: asked $MAX_IN_TURN_ASKS times already in this step, which is the limit. " +
                "Do not ask again; act on what you have, or use ask_user / done."
            return AppAnswer.Stop
        }
        val section = when {
            // A file call answers with what the sandbox came to. A write may ask the owner first, which is a
            // suspension inside this step: the loop's budget is paused around it by the host, exactly as it is
            // around the approval card.
            isFileTool -> fileTools?.let { runCatching { it.answer(call.name, call.argumentsJson) }.getOrNull() }
                ?: "${call.name}: unavailable on this host."
            call.name == "list_apps" -> listAppsSection(call.argumentsJson)
            else -> when (val outcome = openAppSection(call.argumentsJson)) {
                // Opened: the turn ends here. The screen the request describes is the one that was just left, so a
                // second question would be answered against stale nodes — and the model would then act on them
                // inside this same step. The loop reads the new app instead.
                is OpenOutcome.Opened -> return AppAnswer.Opened(outcome.name)
                is OpenOutcome.Refused -> outcome.sentence
            }
        }
        return AppAnswer.Continue(
            answered.copy(messages = answered.messages.map { message ->
                if (message is Message.User) message.copy(parts = message.parts.filterNot { it is Part.Image }) else message
            } + Message.User(listOf(Part.Text(section)))),
        )
    }

    /** The answer `list_apps` owes the model, in the one line format the prompt already uses. */
    private fun listAppsSection(argumentsJson: String): String {
        val query = runCatching { JSONObject(argumentsJson).optString("query") }.getOrNull().orEmpty()
        val read = installedApps
        // "This host cannot see the app list" and "the phone has no apps" are different facts, and answering with the
        // second would be the C4 failure again.
        if (read == null) return "list_apps: unavailable on this host. Do not claim the phone has no apps."
        val result = InstalledAppList.render(query, read())
        return buildString {
            append("list_apps")
            if (query.isNotBlank()) append(" query=").append(query)
            append(" (").append(if (result.truncated) "showing ${result.lines.size} of ${result.total}" else "${result.total} apps")
            append("):\n")
            if (result.lines.isEmpty()) {
                append("no app matches")
            } else {
                append(result.lines.joinToString("\n"))
            }
            append("\nTo open one, call open_app with its package.")
        }
    }

    /**
     * The answer `open_app` owes the model.
     *
     * Every path says what happened in words: opened, not installed, not openable here, or the launch failed. A model
     * told only "false" retries the same package, and a model told nothing assumes it worked.
     */
    private fun openAppSection(argumentsJson: String): OpenOutcome {
        val pkg = runCatching { JSONObject(argumentsJson).optString("package").trim() }
            .getOrNull().orEmpty()
        if (pkg.isEmpty()) {
            return OpenOutcome.Refused("open_app: no package given. Pass the package from list_apps.")
        }
        return openAppAnswer(pkg)
    }

    /**
     * What `open_app` came to, as the one distinction the turn needs.
     *
     * [Opened] is not "the sentence was written" — it is the one case where continuing the conversation in this turn
     * would be wrong. The request the model was working from describes the screen of the app it just left: every ref,
     * the stamp, and the package in the prompt are that app's. Asking again with that request made the model pick a
     * tap on a node that is no longer in front (review finding, 9d6efd9).
     */
    private sealed interface OpenOutcome {
        /** The launch happened. The turn ends; the loop's next read is the new app. */
        data class Opened(val name: String) : OpenOutcome

        /** Not opened, with the sentence to say. The screen has not changed, so the conversation can continue. */
        data class Refused(val sentence: String) : OpenOutcome
    }

    private fun openAppAnswer(pkg: String): OpenOutcome {
        // The blocklist first, and by itself: banks, wallets and password managers are refused whatever the launch
        // seam thinks, because this is the layer that decides what the model may even attempt. The sentence is final
        // and offers no retry — a model told "try another package" after naming a bank would try the next one.
        if (dev.pocketagent.engine.AppBlocklist.blocked(pkg)) {
            return OpenOutcome.Refused(
                "open_app: $pkg cannot be opened by this app (it is on the list of apps the agent never drives). " +
                    "This is not retryable; ask the owner or finish.",
            )
        }
        // The launcher question, when the host can answer it: an app with no launcher entry cannot be started, and
        // finding that out here is one turn instead of a failed launch nobody can explain.
        launchable?.invoke(pkg)?.let {
            return OpenOutcome.Refused(
                "open_app: $pkg cannot be opened here (${it.name.lowercase()}). Use list_apps to find another " +
                    "app, or ask the owner.",
            )
        }
        val read = installedApps
        if (read != null && read().none { it.pkg == pkg }) {
            return OpenOutcome.Refused(
                "open_app: $pkg is not installed on this phone. Use list_apps to find the right package.",
            )
        }
        val launch = openApp ?: return OpenOutcome.Refused(
            "open_app: unavailable on this host. Do not assume $pkg is open.",
        )
        val ok = runCatching { launch(pkg) }.getOrDefault(false)
        // Opened stops the turn: from here the only truthful thing to say about the screen is the next read's, and
        // the request in hand describes the app that was just left.
        return if (ok) {
            OpenOutcome.Opened(read?.invoke()?.firstOrNull { it.pkg == pkg }?.label ?: pkg)
        } else {
            OpenOutcome.Refused(
                "open_app: $pkg could not be opened here (launch failed). Do not retry it; ask the owner or finish.",
            )
        }
    }

    /** Weekday names to `java.util.Calendar` numbers (1 = Sunday), ignoring anything unrecognised. */
    private fun weekdays(array: org.json.JSONArray?): List<Int> {
        if (array == null) return emptyList()
        val names = listOf("SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT")
        return (0 until array.length()).mapNotNull { i ->
            val raw = array.optString(i).trim().uppercase().take(3)
            names.indexOf(raw).takeIf { it >= 0 }?.plus(1)
        }.distinct()
    }

    /**
     * A tool call as the loop's vocabulary, or [DisplayTool.Wait] for anything unrecognised.
     *
     * Waiting is the safe answer: the loop re-observes and asks again, so a malformed call costs one turn rather
     * than acting on a guess. An unknown *ref* is not handled here — it is refused later, which is where it can
     * be told apart from a ref that simply went stale.
     */
    private fun parse(call: dev.pocketagent.llm.ToolCall): DisplayTool? {
        val args = runCatching { JSONObject(call.argumentsJson) }.getOrNull() ?: return null
        return when (call.name) {
            "tap" -> args.optString("ref").takeIf { it.isNotBlank() }?.let { DisplayTool.Tap(it) }
            "tap_text" -> {
                val index = args.optInt("index", -1)
                if (index < 0) null else DisplayTool.TapText(index, 0, 0)
            }
            // TOOLS-1124 §2: the hold a list row's menu needs. The ref is validated through the same view as a tap;
            // sensitivity is the gate's job, not this parser's, so nothing here decides what may be held.
            "long_press" -> args.optString("ref").takeIf { it.isNotBlank() }
                ?.let { DisplayTool.LongPress(it) }
            // An unknown direction is not used: acting on the nearest one would move the screen somewhere the model did
            // not ask for, and the next turn can read where it actually is.
            // A key outside the closed set is not used, never the nearest one: "home" would leave the app the task is
            // working in, and there is deliberately no Home in the vocabulary to fall back to.
            "press_key" -> dev.pocketagent.contracts.KeySpec.fromWire(args.optString("key").lowercase())
                ?.let { DisplayTool.PressKey(it) }
            "swipe" -> when (args.optString("direction").lowercase()) {
                "up" -> DisplayTool.Swipe(SwipeDirection.UP)
                "down" -> DisplayTool.Swipe(SwipeDirection.DOWN)
                "left" -> DisplayTool.Swipe(SwipeDirection.LEFT)
                "right" -> DisplayTool.Swipe(SwipeDirection.RIGHT)
                else -> null
            }
            "type" -> {
                val ref = args.optString("ref")
                val text = args.optString("text")
                if (ref.isBlank() || text.isEmpty()) null else DisplayTool.Type(ref, text)
            }
            "scroll" -> {
                val ref = args.optString("ref")
                val direction = when (args.optString("direction").lowercase()) {
                    "backward", "back", "up" -> ScrollDirection.BACKWARD
                    else -> ScrollDirection.FORWARD
                }
                if (ref.isBlank()) null else DisplayTool.Scroll(ref, direction)
            }
            "back" -> DisplayTool.Back
            "wait" -> DisplayTool.Wait
            // Blank text falls back to Wait rather than scrolling to "": an empty search would swipe the whole
            // budget looking for nothing.
            "scroll_to" -> args.optString("text").takeIf { it.isNotBlank() }?.let {
                DisplayTool.ScrollTo(
                    text = it,
                    maxSwipes = args.optInt("max_swipes", 12).coerceIn(1, 40),
                    // c14: where the content goes, the same vocabulary as `scroll`. Anything unrecognised is "further
                    // down the page", which is what an unqualified "scroll to it" means.
                    direction = when (args.optString("direction").lowercase()) {
                        "up", "backward", "back" -> ScrollDirection.BACKWARD
                        else -> ScrollDirection.FORWARD
                    },
                )
            }
            "set_alarm" -> {
                val hour = args.optInt("hour", -1)
                val minute = args.optInt("minute", -1)
                if (hour !in 0..23 || minute !in 0..59) {
                    null
                } else {
                    DisplayTool.SystemAction(
                        dev.pocketagent.sysintent.SystemIntent.SetAlarm(
                            hour = hour,
                            minute = minute,
                            label = args.optString("label").takeIf { it.isNotBlank() },
                            days = weekdays(args.optJSONArray("days")),
                            vibrate = args.optBoolean("vibrate", false),
                        ),
                    )
                }
            }
            "set_timer" -> {
                val seconds = args.optInt("seconds", 0)
                // A zero-second timer is not an action; the clock app would either ignore it or ring at once.
                if (seconds <= 0) null
                else DisplayTool.SystemAction(
                    dev.pocketagent.sysintent.SystemIntent.SetTimer(
                        seconds = seconds,
                        label = args.optString("label").takeIf { it.isNotBlank() },
                    ),
                )
            }
            "add_calendar_event" -> {
                val title = args.optString("title")
                val begin = args.optLong("begin_ms", 0L)
                if (title.isBlank() || begin <= 0L) {
                    null
                } else {
                    DisplayTool.SystemAction(
                        dev.pocketagent.sysintent.SystemIntent.AddEvent(
                            title = title,
                            beginMs = begin,
                            endMs = args.optLong("end_ms", 0L).takeIf { it > begin },
                            allDay = args.optBoolean("all_day", false),
                            location = args.optString("location").takeIf { it.isNotBlank() },
                            description = args.optString("description").takeIf { it.isNotBlank() },
                        ),
                    )
                }
            }
            // TOOLS-1124 follow-up §5: the three intents that leave this app. Each is judged by the engine before it
            // is sent (OUTWARD_INTENT), so this parser only carries the text and the scheme check happens in the
            // contract — a bad scheme comes back as a refusal the loop reports, not as a wait that looks like a hang.
            "open_link" -> args.optString("url").takeIf { it.isNotBlank() }
                ?.let { DisplayTool.SystemAction(dev.pocketagent.sysintent.SystemIntent.OpenLink(it)) }
            "share_text" -> {
                val pkg = args.optString("package").trim()
                val text = args.optString("text")
                if (pkg.isEmpty() || text.isEmpty()) {
                    null
                } else {
                    DisplayTool.SystemAction(dev.pocketagent.sysintent.SystemIntent.ShareText(pkg, text))
                }
            }
            "clipboard" -> args.optString("text").takeIf { it.isNotEmpty() }
                ?.let { DisplayTool.SystemAction(dev.pocketagent.sysintent.SystemIntent.WriteClipboard(it)) }
            "open_settings" -> dev.pocketagent.sysintent.SettingsPage
                .fromWire(args.optString("page"))
                // An unknown page is not "open something similar": the whitelist is the whole guarantee.
                ?.let { DisplayTool.SystemAction(dev.pocketagent.sysintent.SystemIntent.OpenSettings(it)) }
            "wait_until" -> args.optString("text").takeIf { it.isNotBlank() }?.let {
                DisplayTool.WaitUntil(
                    text = it,
                    gone = args.optBoolean("gone", false),
                    timeoutMs = args.optLong("timeout_ms", 10_000L).coerceIn(500L, 60_000L),
                )
            }
            "done" -> DisplayTool.Done(args.optString("answer"))
            "ask_user" -> args.optString("question").trim().takeIf { it.isNotEmpty() }?.let { question ->
                val offered = args.optJSONArray("choices")
                val choices = if (offered == null) emptyList() else
                    (0 until minOf(offered.length(), 8)).mapNotNull { index ->
                        (offered.opt(index) as? String)?.trim()?.take(100)?.takeIf { it.isNotBlank() }
                    }.distinct().takeIf { it.size >= 2 }.orEmpty()
                DisplayTool.AskUser(question, choices = choices)
            }
            "need_verification" -> DisplayTool.AskUser(
                args.optString("reason"),
                dev.pocketagent.obstacle.HumanReason.CAPTCHA,
            )
            "locate" -> args.optString("wanted").takeIf { it.isNotBlank() }?.let {
                DisplayTool.Locate(it, args.optString("label").takeIf { label -> label.isNotBlank() })
            }
            // a21 item 7: a name that is not in the vocabulary is not a wait. Null says "this call could not be
            // used", which the caller turns into a malformed turn (and does not clear the reminder for).
            else -> null
        }
    }

    internal companion object {
        private val TOOL_ARGUMENTS = Regex("^tool call \\S+ arguments: ")

        /** For the log: the rule's own fixed words, never what the provider sent. A tool call's broken arguments say how. */
        internal fun brokenRule(detail: String): String = detail
            .replace(TOOL_ARGUMENTS, "tool arguments - ")
            .takeWhile { c -> c.isLetterOrDigit() || c in " .[]_-" }
            .take(60)

        /**
         * How often [whileWaiting] is asked while a request is in flight.
         *
         * Short enough that a display lost mid-request is noticed in well under a second (the measured 0.5 s a
         * dispatch-time check already took), long enough that the platform is not polled in a hot loop: each answer
         * is a binder call on the engine's side.
         */
        internal const val WHILE_WAITING_POLL_MS = 250L

        /**
         * The loop's planner for this phone's configured model.
         *
         * Settings and key are read now, so a newly saved model takes effect on the next task; an unusable
         * configuration throws rather than falling back to a default nobody chose.
         */
        internal fun from(
            context: android.content.Context,
            /** The app this loop will drive; its bundled guide is resolved once here, not per turn. */
            pkg: String? = null,
            /**
             * A4: the session's launch seam for `open_app` in the middle of a task.
             *
             * Null on a host that owns no display (a replay, a preview): the loop then answers "unavailable on this
             * host" instead of pretending. The session passes its own, because it is the only owner of the lease the
             * new app has to be started on — and of the engine that has to be rebuilt for the new package.
             */
            openApp: ((pkg: String) -> Boolean)? = null,
            attachments: List<OutgoingAttachment> = emptyList(),
            trace: dev.pocketagent.agent.ModelTrace? = null,
            observeThought: (() -> ScreenThought)? = null,
            /**
             * F8-FILE: the owner's granted folders, with the approval seam of *this* run.
             *
             * Null on a host that has no sandbox (a preview, a replay): the four file tools are then not announced,
             * and nothing in the loop can reach a provider.
             */
            files: dev.pocketagent.agent.files.FileTools? = null,
            /** M9: where each call's cost goes, when the host keeps a usage book. Null records nothing. */
            onUsage: ((UsageSample) -> Unit)? = null,
            /**
             * P0-1a: the reader and the snapshot the session froze when this run started.
             *
             * Null is "resolve now", which a preview and an old caller keep; the session always passes its own so the
             * loop walks the chain it approved, not one rebuilt at the first screen step. The credential itself is
             * still read at dispatch through [dev.pocketagent.model.ModelSnapshots.credentialOf], which refuses a
             * binding whose account moved since the snapshot.
             */
            models: dev.pocketagent.model.ModelSnapshots? = null,
            snapshot: dev.pocketagent.model.ModelRunSnapshot? = null,
            /** The user message this run belongs to, for "requests today". */
            requestId: String? = null,
            /** The run this loop is part of; a callback after Stop must still book to it. */
            runId: String? = null,
        ): ModelDisplayPlanner {
            val snapshots = models ?: dev.pocketagent.model.ModelSnapshots.forApp(context)
            val snap = snapshot ?: snapshots.snapshot()
            val main = snap.main as? dev.pocketagent.model.RoleBinding.Ready
                ?: throw IllegalStateException("model settings are not usable: ${snap.blockedBy}")
            val pair = snapshots.pairOf(main)
                ?: throw IllegalStateException("model settings are not usable")
            trace?.redactCredential(pair.key.value)
            // P1: the snapshot's fallback slots, each attached at dispatch through its own origin-verified read. A
            // run whose main 429s now moves to the backup instead of asking the same main client again.
            val rest = snap.chain.drop(1)
            val failover = if (rest.isEmpty()) {
                null
            } else {
                PlannerFailover(
                    rest = rest,
                    attach = { binding ->
                        snapshots.pairOf(binding)?.let { fallback ->
                            trace?.redactCredential(fallback.key.value)
                            BoundDisplayModel(
                                binding = binding,
                                settings = fallback.settings,
                                client = dev.pocketagent.llm.ProviderClients.create(fallback.settings, fallback.key),
                                role = "fallback",
                            )
                        }
                    },
                )
            }
            return ModelDisplayPlanner(
                trace = trace,
                observeThought = observeThought,
                client = dev.pocketagent.llm.ProviderClients.create(pair.settings, pair.key),
                model = pair.settings.model,
                binding = main,
                settings = pair.settings,
                requestId = requestId,
                runId = runId,
                failover = failover,
                attachments = attachments.filter { !it.isImage || dev.pocketagent.llm.ProviderClients.supportsImages(pair.settings) },
                streams = dev.pocketagent.llm.ProviderClients.supportsStreaming(pair.settings),
                language = dev.pocketagent.agent.ModelPrompts.reasoningLanguage(
                    context.resources.configuration.locales[0].language,
                ),
                knowledge = knowledgeFor(context, pkg),
                // The owner's date, read once when the loop is built. A model asked "what is on today" without
                // one invents a day; the format is the one a person writes (PhoneGo agent.py:1912).
                today = todayFor(context),
                // TOOLS-1124 §2: read on demand, not cached, so an app installed a minute ago is findable.
                installedApps = {
                    runCatching { dev.pocketagent.agent.InstalledApps(context.applicationContext).installed() }
                        .getOrDefault(emptyList())
                },
                // The launch seam is the session's: on a device the session owns the display lease the app has to be
                // started on, and this host has no business starting anything on the owner's own screen.
                openApp = openApp,
                // What CAN be opened is answerable here (installed, launcher entry, blocklist), and that answer must
                // not wait on the seam: it is what decides whether the model is told "no" at all.
                launchable = { pkg ->
                    when (val r = dev.pocketagent.agent.InstalledApps(context.applicationContext).resolve(pkg)) {
                        is dev.pocketagent.agent.InstalledApps.Result.Ready -> null
                        is dev.pocketagent.agent.InstalledApps.Result.Refused -> r.reason
                    }
                },
                files = files,
                onUsage = onUsage,
            )
        }

        /**
         * The owner's calendar date as `YYYY-MM-DD`, or null when the phone will not give one.
         *
         * Null is not a fallback the prompt invents around: it simply omits the line, because a guessed date is
         * worse than no date at all — the model would read a plausible wrong screen.
         */
        private fun todayFor(context: android.content.Context): String? = runCatching {
            val zone = java.util.TimeZone.getDefault()
            val format = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            format.timeZone = zone
            format.format(java.util.Date())
        }.getOrNull()

        /** Loaded once per process; the asset tree does not change while the app runs. */
        @Volatile
        private var store: dev.pocketagent.agent.knowledge.KnowledgeStore? = null

        private fun knowledgeFor(context: android.content.Context, pkg: String?): String? {
            if (pkg.isNullOrBlank()) return null
            val loaded = store ?: dev.pocketagent.agent.knowledge.KnowledgeStore
                .load(dev.pocketagent.agent.knowledge.AssetKnowledgeSource(context.assets))
                .also { store = it }
            val language = dev.pocketagent.agent.ModelPrompts.reasoningLanguage(
                context.resources.configuration.locales[0].language,
            )
            return dev.pocketagent.agent.knowledge.KnowledgePrompt
                .forTask(loaded, pkg = pkg, nameOrAlias = null, language = language)
        }

        /**
         * The tools the model may name.
         *
         * `open_app` is deliberately absent: the entry point opened the app before the loop ran, and letting the
         * model ask for another one would make "which app" a decision nobody approved.
         */
        /**
         * M06b: the whole vocabulary of a vision-only screen.
         *
         * Three tools, and no tree tools on purpose: the view has no refs, so `tap`/`type`/`scroll` could only be
         * answered with an invalid ref. `locate` is the one way to act; `ask_user` and `done` are the ways out.
         */
        val VISION_TOOLS = listOf(
            ToolSpec(
                "locate",
                "Ask a vision model to find one described thing on this screenshot and tap its centre. " +
                    "Only this screen has neither a tree nor readable text.",
                """{"type":"object","properties":{"wanted":{"type":"string"},"label":{"type":"string"}},"required":["wanted"]}""",
            ),
            ToolSpec("done", "Answer the owner's question from what you can see or have found.", """{"type":"object","properties":{"answer":{"type":"string"}},"required":["answer"]}"""),
            ToolSpec("ask_user", "Ask only when a necessary owner decision is missing. Offer two to eight distinct choices when known. Never request passwords or confirmation codes.", """{"type":"object","properties":{"question":{"type":"string"},"choices":{"type":"array","items":{"type":"string"},"minItems":2,"maxItems":8}},"required":["question"]}"""),
        )

        val TOOLS = listOf(
            ToolSpec(
                "list_apps",
                "Which apps are installed on this phone. Optional query matches the name or the package.",
                """{"type":"object","properties":{"query":{"type":"string"}}}""",
            ),
            ToolSpec(
                "open_app",
                "Open an installed app on this task's own screen, to work in it instead. The package must come from list_apps.",
                """{"type":"object","properties":{"package":{"type":"string"}},"required":["package"]}""",
            ),
            ToolSpec(
                "tap_text",
                "Tap the recognised line with this index (a coordinate tap on its centre). Only on a page that gives no accessibility tree.",
                """{"type":"object","properties":{"index":{"type":"integer"}},"required":["index"]}""",
            ),
            ToolSpec("tap", "Tap the element with this ref.", """{"type":"object","properties":{"ref":{"type":"string"}},"required":["ref"]}"""),
            ToolSpec(
                "press_key",
                "Press one key: enter/search to run a search or send a field, back to leave the screen, tab/escape/delete for editing. No other key exists.",
                """{"type":"object","properties":{"key":{"type":"string","enum":["enter","search","back","tab","escape","delete"]}},"required":["key"]}""",
            ),
            ToolSpec(
                "swipe",
                "Swipe the screen in a direction, for a page whose list ignores scroll or for a horizontal page. " +
                    "direction is where the content you want is: down = further down the page, up = further up. The points are this " +
                    "screen's own, never yours.",
                """{"type":"object","properties":{"direction":{"type":"string","enum":["up","down","left","right"]}},"required":["direction"]}""",
            ),
            ToolSpec(
                "long_press",
                "Press and hold the element with this ref, for a row menu or a drag handle. A sensitive control is refused by the approval gate.",
                """{"type":"object","properties":{"ref":{"type":"string"}},"required":["ref"]}""",
            ),
            ToolSpec("type", "Replace the text of the field with this ref.", """{"type":"object","properties":{"ref":{"type":"string"},"text":{"type":"string"}},"required":["ref","text"]}"""),
            ToolSpec(
                "scroll",
                // TOOLS-1124 c11 requirement 4: the tool has to say which node is the scroll target, because the
                // measured failure was a model scrolling a search bar. Naming any node still works (the device layer
                // falls back to a scrollable ancestor or container), but the model should aim at the list.
                "Scroll a list or container. Give the ref of the scrollable container (a list, a feed, a page), not a " +
                    "single row or a search bar; forward = further down or right, backward = back up or left. If the node cannot scroll, an " +
                    "ancestor is used, and if nothing can scroll you get nothing_to_scroll — use swipe instead.",
                """{"type":"object","properties":{"ref":{"type":"string"},"direction":{"type":"string","enum":["forward","backward"]}},"required":["ref","direction"]}""",
            ),
            ToolSpec("back", "Press the system back key.", """{"type":"object","properties":{}}"""),
            ToolSpec("wait", "Wait for the screen to change.", """{"type":"object","properties":{}}"""),
            ToolSpec(
                "scroll_to",
                "Scroll until this text is visible. Do not guess where it is: this reads after every swipe and " +
                    "stops when the text appears, when the list ends, or after max_swipes. Use direction=\"up\" to " +
                    "look back up the page.",
                """{"type":"object","properties":{"text":{"type":"string"},"max_swipes":{"type":"integer"},"direction":{"type":"string","enum":["down","up"]}},"required":["text"]}""",
            ),
            ToolSpec(
                "wait_until",
                "Wait until this text appears, or until it is gone. Read again before deciding anything.",
                """{"type":"object","properties":{"text":{"type":"string"},"gone":{"type":"boolean"},"timeout_ms":{"type":"integer"}},"required":["text"]}""",
            ),
            ToolSpec(
                "set_alarm",
                "Set an alarm with the phone's clock app, instead of tapping through it.",
                """{"type":"object","properties":{"hour":{"type":"integer"},"minute":{"type":"integer"},"label":{"type":"string"},"days":{"type":"array","items":{"type":"string","enum":["MON","TUE","WED","THU","FRI","SAT","SUN"]}},"vibrate":{"type":"boolean"}},"required":["hour","minute"]}""",
            ),
            ToolSpec(
                "set_timer",
                "Start a countdown with the phone's clock app.",
                """{"type":"object","properties":{"seconds":{"type":"integer"},"label":{"type":"string"}},"required":["seconds"]}""",
            ),
            ToolSpec(
                "add_calendar_event",
                "Open the calendar's own editor with this event filled in; the owner saves it there.",
                """{"type":"object","properties":{"title":{"type":"string"},"begin_ms":{"type":"integer"},"end_ms":{"type":"integer"},"all_day":{"type":"boolean"},"location":{"type":"string"},"description":{"type":"string"}},"required":["title","begin_ms"]}""",
            ),
            ToolSpec(
                "open_link",
                "Open one web page (http or https only) in the browser. Needs the owner's approval; other schemes are refused.",
                """{"type":"object","properties":{"url":{"type":"string"}},"required":["url"]}""",
            ),
            ToolSpec(
                "share_text",
                "Open one app's own share sheet with this text. Nothing is sent by this call: the owner sends it there.",
                """{"type":"object","properties":{"package":{"type":"string"},"text":{"type":"string"}},"required":["package","text"]}""",
            ),
            ToolSpec(
                "clipboard",
                "Put text on the clipboard, for a field that accepts pasting but not typing. Needs the owner's approval. There is no way to read the clipboard.",
                """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}""",
            ),
            ToolSpec(
                "open_settings",
                "Open one of the phone's settings pages. Only whitelisted pages; it does not change anything by itself.",
                """{"type":"object","properties":{"page":{"type":"string","enum":["wifi","bluetooth","location","notifications","app_details","battery","display","sound","date"]}},"required":["page"]}""",
            ),
            ToolSpec("done", "Answer the owner's question from what is on screen.", """{"type":"object","properties":{"answer":{"type":"string"}},"required":["answer"]}"""),
            ToolSpec("ask_user", "Ask only when a necessary owner decision is missing. Offer two to eight distinct choices when known. Never request passwords or confirmation codes.", """{"type":"object","properties":{"question":{"type":"string"},"choices":{"type":"array","items":{"type":"string"},"minItems":2,"maxItems":8}},"required":["question"]}"""),
            ToolSpec(
                "need_verification",
                "Hand a human check (slider, puzzle, picture grid) to the owner; the task continues after they solve it.",
                """{"type":"object","properties":{"reason":{"type":"string"}},"required":["reason"]}""",
            ),
        )
    }
}
