package dev.pocketagent.agent

import android.content.Context
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.TurnListener
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.model.ModelPair
import dev.pocketagent.model.ModelPairState
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.Providers
import dev.pocketagent.model.ModelStorage
import dev.pocketagent.secrets.SecretStore
import org.json.JSONException
import org.json.JSONObject

/**
 * The installed apps as `label = package` lines, or empty when the phone cannot answer.
 *
 * The **whole launcher list**, with no count cap. A cap sorted by lowercase label was what made the model tell tt
 * that Taobao was not installed (C4/C6, vivo 11-23): the list was cut at 40 lines, and Chinese labels sort after
 * Latin ones in UTF-16 order, so 淘宝/微信 and friends fell off the end. The list is what the model may choose a
 * package from, and a missing line is not a smaller prompt — it is a fact the model then denies.
 *
 * Order is by label so the prompt is stable between turns (a provider's prefix cache must not see it shuffle), and
 * duplicates (two launcher activities of one package) are folded to one line.
 */
private fun installedAppsForPrompt(context: Context): List<String> =
    runCatching { installedAppLines(dev.pocketagent.agent.InstalledApps(context.applicationContext).installed()) }
        .getOrDefault(emptyList())

/**
 * The prompt's app lines, from whatever the phone answered.
 *
 * Pure so the rule can be tested without a Context: **every** app is one line (no count cap — see
 * [installedAppsForPrompt]), one line per package, sorted so two turns produce identical bytes.
 */
internal fun installedAppLines(apps: List<dev.pocketagent.agent.knowledge.AppNameResolver.InstalledApp>): List<String> =
    installedAppPairs(apps).map { (pkg, label) -> "$label = $pkg" }

/**
 * The same list as `(package, label)`, after the one dedupe/sort rule [installedAppLines] renders.
 *
 * The Mika path needs pairs: its loop takes `(package, label)` for knowledge matching and app-name labels, while the
 * model reads the rendered lines. Both come from here so a list that says 淘宝 = com.taobao.taobao and the labels
 * the loop resolves cannot disagree — and a second copy of the sort order is how C4/C6 would come back.
 */
internal fun installedAppPairs(
    apps: List<dev.pocketagent.agent.knowledge.AppNameResolver.InstalledApp>,
): List<Pair<String, String>> =
    apps.distinctBy { it.pkg }
        .sortedWith(compareBy({ it.label.lowercase() }, { it.pkg }))
        .map { it.pkg to it.label }

/**
 * The real planner. Settings and the key are read from their stores on **every** plan, so saving a
 * new key, model or provider takes effect for the next message without restarting anything. The key
 * is handed straight to the adapter's header and appears in no log, message or `toString`.
 */
class LlmPlanner(
    private val config: ModelConfigStore,
    private val secrets: SecretStore,
    /**
     * Where a level is read for the failover chain's entries (the main role is read through the snapshot).
     *
     * A store argument rather than a read inside `activeFor`, so the level and the address come from one
     * configuration: the page writes this store, and every request this planner builds asks it.
     *
     * Defaulted from [config]'s own key-value store, which is the same prefs file: a caller that already passes the
     * legacy configuration gets the reasoning store for free, and a test passes its own over memory.
     */
    private val reasoning: dev.pocketagent.model.ReasoningStore = config.reasoning,
    /**
     * M9: where a planning call's cost is written down, or null on a host that keeps no book.
     *
     * A seam rather than a store read for the same reason as [reasoning]: the book belongs to the session (it is the
     * one instance over the app's file), and a planner that built its own would be a second book on one file — each
     * flush rewriting the whole thing and erasing the other's entries.
     *
     * Defaulted to null so every existing caller (a preview, a test) keeps working unchanged; the app passes the
     * session's book through `EngineSession`.
     */
    private val usage: ((dev.pocketagent.agent.usage.UsageWho, dev.pocketagent.llm.Usage?) -> Unit)? = null,
    /** The pair and role a planning call is attributed to, asked per call because the page can change between them. */
    private val usageSource: () -> dev.pocketagent.agent.usage.UsageWho = { dev.pocketagent.agent.usage.UsageWho() },
    /**
     * M9: the ids this planner mints, so a test can drive two "processes" over one book.
     *
     * Defaulted to the process's own; production never passes it.
     */
    private val attempts: dev.pocketagent.agent.usage.UsageAttempts =
        dev.pocketagent.agent.usage.UsageAttempts.current,
    /**
     * The owner's provider list (W5c), or null when none has been configured.
     *
     * Null is the pre-W5c world and stays a first-class case: a single stored provider, its own refusal messages,
     * no switching. A list with one entry behaves the same way, because there is nowhere to switch to.
     *
     * Before `createClient` because that one is passed as a trailing lambda at several call sites, and a parameter
     * after it would silently capture those lambdas.
     */
    private val providers: dev.pocketagent.model.ProviderListStore? = null,
    /**
     * M4: the accounts and roles the model page writes, when the host has them.
     *
     * [providers] answers "which hand-written chain exists"; this answers "which chain the page currently draws". The
     * derived one wins, because it is the one the owner can see: a page showing account B while the planner walks
     * account A is the defect the review's P0 is about.
     */
    private val modelState: (() -> dev.pocketagent.model.ModelSettingsState)? = null,
    /**
     * The one reader a plan uses for accounts, roles and credentials (P0's [dev.pocketagent.model.ModelRunSnapshot]).
     *
     * Defaulted to the app's own stores so a caller that used to pass only a config store keeps working: the snapshot
     * then folds the legacy single-provider setting in exactly as [ModelPair.state] did.
     */
    /**
     * The reader a plan uses, built once per planner.
     *
     * Deliberately **not** a constructor parameter default: it has to see [store] and [legacyOf], and a default that
     * named another parameter cannot be evaluated before the instance exists. Built over this planner's own stores,
     * and over the host's account store when it supplied one — otherwise a planner would plan with the legacy setting
     * while the page shows accounts, which is the disagreement the snapshot exists to prevent.
     */
    private val snapshotsDelegate: (() -> dev.pocketagent.model.ModelSnapshots)? = null,
    /**
     * The accounts store for a host that has one, so the chain a run walks is the chain the model page draws.
     *
     * A function rather than an object because the page may create an account after this planner exists, and the
     * next plan must see it without a restart.
     */
    private val store: () -> dev.pocketagent.model.ProviderSettingsStore? = { null },
    /**
     * The pre-accounts single-provider setting, for a host that has one.
     *
     * Null means "read this planner's own [config]" — a property, not a constructor default, because a default that
     * named another parameter cannot be evaluated before the instance exists.
     */
    private val legacyOf: () -> dev.pocketagent.model.ModelSettings? = { null },
    /**
     * M10a/M10b: the current local time the planner is told, as an ISO-8601 offset date-time, or null when a
     * caller cannot know one.
     *
     * A separate message, not part of the system prefix: the prefix must stay byte-identical across requests or
     * a provider's cache misses on every turn. The clock itself is data — "in half an hour" cannot be converted
     * without it — and is injectable so the eval can pin one and a test can prove the prefix does not move.
     */
    private val now: () -> String? = { java.time.OffsetDateTime.now().toString() },
    /**
     * M10b: the names the planner may answer with (the assistant's and what it calls the owner), already
     * validated by the naming store. Context, not prefix: they change when the owner says so.
     */
    private val names: () -> Pair<String?, String?> = { null to null },
    /**
     * The installed apps the model may choose a package from, as `label = package` lines. Dynamic context, for
     * the same reason as [today]. The phone-backed instance supplies them; a test supplies its own or none.
     */
    private val installedCandidates: () -> List<String> = { emptyList() },
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val createClient: (ModelSettings, dev.pocketagent.secrets.PlannerCredential) -> ChatClient =
        { settings, key -> ProviderClients.create(settings, key) },
) : Planner {

    override val bypassForSingleEntryMika: Boolean = true

    /**
     * The reader a plan uses, built once.
     *
     * Deliberately **not** a constructor parameter default: it has to see [store] and [legacyOf], and a default that
     * named another parameter cannot be evaluated before the instance exists. It is built over the host's account
     * store when it has one — otherwise a planner would plan with the legacy setting while the page shows accounts,
     * which is the disagreement the snapshot exists to prevent — and over this planner's own stores otherwise.
     */
    private val resolvedSnapshots: dev.pocketagent.model.ModelSnapshots by lazy {
        snapshotsDelegate?.invoke()
            ?: store()?.let {
                dev.pocketagent.model.ModelSnapshots(
                    it,
                    secrets,
                    legacy = ::legacySetting,
                    // The same store `activeFor` reads, so the main binding in the snapshot and the client built from
                    // it carry one level: without this the reuse test below could never match on the common path.
                    reasoningLevelOf = reasoning::level,
                )
            }
            ?: dev.pocketagent.model.ModelSnapshots.fromLegacy(config, secrets)
    }

    /** The configured legacy setting, or this planner's own [config] when the host supplied none. */
    private fun legacySetting(): dev.pocketagent.model.ModelSettings? =
        legacyOf() ?: config.takeIf { it.hasSaved() }?.let { runCatching { it.read() }.getOrNull() }


    /**
     * A planner with the app's own stores and, when the host has them, the names it may answer with.
     *
     * [names] is optional so previews and tests that build a planner without a naming store keep working; the
     * app passes the store's two values (see `PrefsPlanner`).
     */
    constructor(
        context: Context,
        names: () -> Pair<String?, String?> = { null to null },
        /** M9: where a planning call's cost goes; see the primary constructor's own seam. */
        usage: ((dev.pocketagent.agent.usage.UsageWho, dev.pocketagent.llm.Usage?) -> Unit)? = null,
        /** The pair and run a planning call is attributed to. */
        usageSource: () -> dev.pocketagent.agent.usage.UsageWho = { dev.pocketagent.agent.usage.UsageWho() },
    ) : this(
        ModelStorage.config(context),
        ModelStorage.secrets(context),
        // Named, because the primary constructor's parameters are not all in the order they read here: a positional
        // argument past `secrets` would land in this slot.
        providers = dev.pocketagent.model.ProviderListStore(
            dev.pocketagent.secrets.PrefsKeyValueStore(
                context.getSharedPreferences("model_providers", Context.MODE_PRIVATE),
            ),
            ModelStorage.secrets(context),
        ),
        // The model settings page's own store: one file for both readers, so the chain a run walks is the one the
        // page draws. Read per plan, so a change applies to the next message with no restart.
        store = {
            dev.pocketagent.model.ProviderSettingsStore.forApp(context)
        },
        // The legacy fold is this planner's own config, which the primary constructor already receives; passing it
        // again here would read `this` before it exists.
        installedCandidates = { installedAppsForPrompt(context) },
        names = names,
        usage = usage,
        usageSource = usageSource,
    )

    companion object {
        /**
         * Streaming budget: 15 s to the first byte, 15 s of silence after that, and 120 s in total. A reply still being
         * written is not a dead one: 13 000 characters of thought took 40 s on 5560, and 60 s cut such a run off.
         */
        const val STREAM_TIMEOUT_MS = 120_000L

        /** A provider that answers in one piece has no silence to notice, so the total stays shorter. */
        const val WHOLE_TIMEOUT_MS = 60_000L

        /** A plan that failed later than this is not asked again: the owner has waited long enough to be told. */
        private const val ASK_AGAIN_WITHIN_MS = 30_000L

        /** Bounded repair retries when the planner returns invalid or incomplete JSON. */
        const val MAX_JSON_REPAIR_RETRIES = 1

        /**
         * The model's instructions, in one place and deliberately not a string resource: see [ModelPrompts].
         * Kept as delegating members so the planner's own code reads as it did.
         */
        fun reasoningLanguage(locale: String): String = ModelPrompts.reasoningLanguage(locale)

        /** The fixed, cacheable prefix. Dynamic context is a separate message; see [plannerMessages]. */
        fun plannerSystemPrompt(language: String): String = ModelPrompts.plannerSystem(language)

        /**
         * The request as the production planner builds it: a fixed system prefix, then (when there is anything to
         * say) one context message — date, installed candidates, the app guide and the memories — then the owner's
         * sentence. A test and the eval both call this so "the prefix is byte-identical" is asserted against the
         * real request shape rather than a copy of it.
         */
        fun plannerMessages(
            language: String,
            userText: String,
            now: String? = null,
            agentName: String? = null,
            ownerName: String? = null,
            candidates: List<String> = emptyList(),
            knowledge: String? = null,
            memory: String? = null,
            history: String? = null,
            openOnAgentScreen: String? = null,
            attachments: List<OutgoingAttachment> = emptyList(),
        ): List<Message> = buildList {
            add(Message.System(ModelPrompts.plannerSystem(language)))
            ModelPrompts.plannerContext(
                language, now, agentName, ownerName, candidates, knowledge, memory, history, openOnAgentScreen,
            )?.let { context -> add(Message.User(listOf(Part.Text(context)))) }
            add(Message.User(listOf(Part.Text(userText)) + attachments.promptParts()))
        }
    }

    override fun plan(userText: String, context: PlanContext): AgentPlan {
        // A new message starts at the top of the owner's chain again. The preference below belongs to one task's
        // retries, not to the process: one transient 429 on main must not make every later message run on the fallback
        // (and never retry index 0) until the app is killed (Gemini P1-2).
        beginPlan(context.requestId)
        // Settings and key are one snapshot, resolved by the same reader the model page writes (M3/P0): never the new
        // address with the previous key, and never a model the page does not show. A role that cannot be called is a
        // typed reason here, not a default that quietly goes somewhere else.
        val snapshots = resolvedSnapshots
        // The session judged attachments against this exact snapshot; dispatch the same one instead of reading a
        // second time (review R6 P1-3). A planner called by an embedder still resolves its own.
        val snapshot = context.modelSnapshot ?: snapshots.snapshot()
        val main = snapshot.main as? dev.pocketagent.model.RoleBinding.Ready
            ?: throw PlannerUnavailable(
                when (snapshot.blockedBy) {
                    dev.pocketagent.model.RoleUnavailable.NotChosen -> "LLM not configured"
                    dev.pocketagent.model.RoleUnavailable.TurnedOff -> "the main model role is turned off"
                    dev.pocketagent.model.RoleUnavailable.AccountGone -> "model settings need repair"
                    dev.pocketagent.model.RoleUnavailable.NoAddress -> "model settings need repair"
                    dev.pocketagent.model.RoleUnavailable.NoKey -> "LLM not configured"
                    dev.pocketagent.model.RoleUnavailable.KeyUnreadable -> "model settings need repair"
                    null -> "LLM not configured"
                },
            )
        // The snapshot decided the role is callable; the credential is read now, and a key that was removed between the
        // two is a refusal rather than a plan against a stale address.
        val pair = snapshots.pairOf(main) ?: throw PlannerUnavailable("LLM not configured")
        val settings = pair.settings
        val client = createClient(settings, pair.key)
        // P1-3: the run coordinates are read **once, before the first request**. The page may be showing another main
        // model by the time an attempt finishes (the owner edited settings while the backup was answering), and a book
        // that re-read it at record time charged every attempt to the newest configuration — including the one that
        // already failed under the old one.
        val usageBase = usage?.let { usageSource() }?.let { base ->
            // The request id is issued by the session before this plan; a caller with none keeps whatever its own
            // attribution lambda supplied (today: nothing).
            if (context.requestId != null && base.requestId != context.requestId) base.copy(requestId = context.requestId) else base
        }
        val trace = context.modelTrace
        trace?.redactCredential(pair.key.value)
        // P0-1a: the production chain comes from the one snapshot resolved above — main plus the owner's fallbacks,
        // with their own levels. A second read rebuilt from the store at send time was the
        // bypass: it froze an old profile address and then read whatever credential the slot held when a fallback was
        // needed, so A's address could travel with B's key. The hand-written list exists only for a host that never
        // wired accounts (an embedder, a test); a host with the account store is never allowed to fall back to it.
        val providerList = if (store() == null) {
            runCatching { providers?.read() }.getOrNull()?.takeIf { it.profiles.isNotEmpty() }
        } else {
            null
        }
        val chain = if (providerList == null) snapshot.chain else null
        // Only the OpenAI-compatible adapter streams. Anthropic and Gemini reject stream=true before
        // sending anything, so they plan without live reasoning; the Turn still fills the row at the end.
        val streaming = ProviderClients.supportsStreaming(settings)
        val owner = names()
        val request = ChatRequest(
            model = settings.model,
            messages = plannerMessages(
                language = context.language,
                userText = userText,
                now = now(),
                agentName = owner.first,
                ownerName = owner.second,
                candidates = installedCandidates(),
                knowledge = context.knowledge,
                memory = context.memory,
                history = context.history,
                openOnAgentScreen = context.openOnAgentScreen,
                attachments = context.attachments,
            ),
            tools = emptyList(),
            // Streaming: the reasoning arrives while the answer is being written, so the thought row
            // can show it live. A provider that sends no reasoning simply never calls the listener.
            stream = streaming,
        )
        var deliveredLive = false
        val pace = ReplyPace(monotonicMs)
        val planBudgetMs = if (request.stream) STREAM_TIMEOUT_MS else WHOLE_TIMEOUT_MS
        val remainingMs = { planBudgetMs - pace.elapsed() }
        // What this request has written so far, for the answer field's visible text (C1). Appended on the transport's
        // worker thread and read by nobody else until the turn finishes, so no lock is needed.
        val replySoFar = StringBuilder()
        var lastVisible: String? = null
        var lastThought: String? = null
        fun publishThought(document: String) {
            val visible = PartialPlanThought.visible(document)
            if (visible != null && visible != lastThought) {
                lastThought = visible
                runCatching { context.thought(visible) }
            }
        }
        val listener = object : TurnListener {
            override fun onReasoning(piece: String) {
                deliveredLive = true
                pace.thought(piece)
                context.reasoning(piece)
            }

            override fun onText(piece: String) {
                replySoFar.append(piece)
                pace.wrote(piece)
                publishThought(replySoFar.toString())
                // C1: the answer the owner will read is a field of a document that is still arriving, so the visible
                // text is taken from everything received so far — not from this piece. A task's JSON yields nothing
                // here, which is why a task plan never flashes a sentence.
                val visible = dev.pocketagent.agent.PartialPlanReply.visible(replySoFar.toString())
                if (visible != null && visible != lastVisible) {
                    lastVisible = visible
                    runCatching { context.reply(visible) }
                }
            }
        }
        val ask: (ChatRequest) -> AttemptedTurn = { req ->
            try {
                planWithFailover(chain, providerList, snapshots, main, usageBase, client, req, listener, trace, remainingMs)
            } catch (e: LlmError) {
                dev.pocketagent.agent.display.DisplayPlanningView.logger("plan-failed kind=${e.javaClass.simpleName} ${pace.line()}")
                throw e
            }
        }
        fun dispatchOnce(req: ChatRequest): AttemptedTurn = try {
            ask(req)
        } catch (e: LlmError) {
            val mayAsk = e is LlmError.Timeout || e is LlmError.Empty || e is LlmError.Malformed || e is LlmError.Truncated
            if (!mayAsk || pace.elapsed() >= ASK_AGAIN_WITHIN_MS) throw e
            ask(req)
        }
        var repairRequest: ChatRequest? = null
        var repairSource: AttemptedTurn? = null
        var lastParseError: PlannerUnavailable? = null
        for (repairAttempt in 0..MAX_JSON_REPAIR_RETRIES) {
            deliveredLive = false
            replySoFar.setLength(0)
            lastVisible = null
            lastThought = null
            val source = repairSource
            val outcome = if (source == null) {
                dispatchOnce(request)
            } else {
                val adjusted = checkNotNull(repairRequest)
                try {
                    source.copy(turn = startOn(source.client, adjusted, listener, trace, source.who, usageBase, remainingMs))
                } catch (failure: Throwable) {
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    if ((chain == null && providerList == null) || remainingMs() <= 0 ||
                        dev.pocketagent.model.ProviderFailover.decideForFailure(failure) !=
                        dev.pocketagent.model.FailoverDecision.NEXT_PROVIDER
                    ) throw failure
                    planWithFailover(
                        chain, providerList, snapshots, main, usageBase, client,
                        request.copy(messages = adjusted.messages), listener, trace, remainingMs, source.who, failure,
                    )
                }
            }
            val turn = outcome.turn
            val parsed = try {
                PlannerJson.parse(turn.text, turn.stop, context)
            } catch (e: PlannerUnavailable) {
                lastParseError = e
                val mayRepair = repairAttempt < MAX_JSON_REPAIR_RETRIES &&
                    remainingMs() > 0 &&
                    PlannerJson.isRetryableParseFailure(e)
                if (!mayRepair) throw e
                dev.pocketagent.agent.display.DisplayPlanningView.logger(
                    "plan-retry attempt=${repairAttempt + 1} reason=${e.message?.take(120)}",
                )
                val badExcerpt = turn.text?.trim()?.take(600).orEmpty()
                val repairPrompt = buildString {
                    append("Your previous output could not be parsed (")
                    append(e.message ?: "invalid JSON")
                    append("). Output ONLY one valid JSON object matching the required schema, with no markdown code fences and no extra text.")
                }
                val repairMessages = buildList {
                    addAll(outcome.request.messages)
                    if (badExcerpt.isNotEmpty()) {
                        add(Message.Assistant(text = badExcerpt, toolCalls = emptyList()))
                    }
                    add(Message.User(listOf(Part.Text(repairPrompt))))
                }
                repairRequest = outcome.request.copy(messages = repairMessages)
                repairSource = outcome
                continue
            }
            runCatching {
                outcome.who.binding?.let { binding -> snapshots.verified.note(binding) }
            }
            val repairTag = if (repairAttempt > 0) " repair=$repairAttempt" else ""
            dev.pocketagent.agent.display.DisplayPlanningView.logger("plan-ok ${pace.line()}$repairTag")
            // A provider with no live pieces gets its row filled from the finished Turn, so an Anthropic
            // or Gemini plan still shows what the model thought. A streaming provider that delivered
            // nothing (a proxy that dropped them) is filled the same way; a streaming one that did
            // deliver must not repeat the whole text as a second piece.
            if (!deliveredLive) turn.reasoning?.takeIf { it.isNotEmpty() }?.let(context.reasoning)
            // Whole-response providers and proxies that omit text deltas use the same explicit progress field.
            publishThought(turn.text.orEmpty())
            return parsed
        }
        throw lastParseError ?: PlannerUnavailable("planner sent invalid JSON")
    }

    /**
     * Runs the request on this planner's provider, and on the next one when this provider is the problem.
     *
     * Three rules, and they are the whole of W5c's runtime half:
     *
     *  - **only a retryable failure moves on.** A wrong key or an empty account is the same on every provider, so
     *    walking the list would spend the owner's quota to arrive at the same sentence eight more times. Those keep
     *    their existing reporting, unchanged.
     *  - **a provider is not revisited within one plan.** [attempted] is per call, and the switch log names both ends,
     *    so a list with a duplicated entry cannot ping-pong.
     *  - **the answer's provider is remembered for the task.** [preferred] survives the call, so the *next* step does
     *    not spend a failing request on the provider that already failed — which is what would happen if every step
     *    started from the top of the list.
     *
     * With no list, or a list of one, this is the single request it has always been.
     */
    private fun planWithFailover(
        chain: List<dev.pocketagent.model.RoleBinding.Ready>?,
        providerList: dev.pocketagent.model.ProviderList?,
        snapshots: dev.pocketagent.model.ModelSnapshots,
        main: dev.pocketagent.model.RoleBinding.Ready,
        /** The run coordinates read once at plan start, before any request could change what the page shows. */
        usageBase: dev.pocketagent.agent.usage.UsageWho?,
        firstClient: ChatClient,
        request: ChatRequest,
        listener: TurnListener,
        trace: ModelTrace?,
        remainingMs: () -> Long,
        failedRepair: AttemptWho? = null,
        repairFailure: Throwable? = null,
    ): AttemptedTurn {
        val carriesImages = request.messages.filterIsInstance<dev.pocketagent.llm.Message.User>().any { message ->
            message.parts.any { it is dev.pocketagent.llm.Part.Image }
        }
        val mainAttempt = AttemptWho(main.accountId, main.providerId, main.modelId, "main", main)
        // The single-provider path has no chain: the request the caller already built (snapshot settings and key) is
        // the one attempt, and it is attributed to the binding that built it.
        if (chain == null && providerList == null) {
            val turn = startOn(firstClient, request, listener, trace, mainAttempt, usageBase, remainingMs)
            return AttemptedTurn(turn, mainAttempt, firstClient, request)
        }
        if (chain != null) {
            return planWithSnapshotChain(
                chain, snapshots, mainAttempt, usageBase, firstClient, request, listener, trace, carriesImages, remainingMs,
                failedRepair, repairFailure,
            )
        }
        return planWithProviderList(
            providerList!!, mainAttempt, usageBase, firstClient, request, listener, trace, remainingMs, failedRepair, repairFailure,
        )
    }

    /**
     * The production chain: main plus the owner's fallbacks, every entry one binding from the snapshot frozen at
     * plan start.
     *
     * P0-1a: a fallback's client is built **only after** [ModelSnapshots.credentialOf] has answered for that
     * binding's own address and wire id. If the account was moved A→B (or its key replaced) after the snapshot,
     * the read returns null and the entry is skipped; it is never paired with the address the snapshot froze. The
     * main attempt reuses the client `plan()` already built from the same snapshot, so its level is the one the
     * page wrote and its key is the one the snapshot paired with the main address.
     */
    private fun planWithSnapshotChain(
        chain: List<dev.pocketagent.model.RoleBinding.Ready>,
        snapshots: dev.pocketagent.model.ModelSnapshots,
        mainAttempt: AttemptWho,
        usageBase: dev.pocketagent.agent.usage.UsageWho?,
        firstClient: ChatClient,
        request: ChatRequest,
        listener: TurnListener,
        trace: ModelTrace?,
        /** True when the request carries a picture; a text-only chain member must be skipped, never sent one. */
        carriesImages: Boolean,
        remainingMs: () -> Long,
        failedRepair: AttemptWho?,
        repairFailure: Throwable?,
    ): AttemptedTurn {
        // Start where the task already is: a task that failed over to slot 1 must not re-fail on main next step.
        val start = chain.indexOfFirst { it.fingerprint() == preferredBinding }.let { if (it < 0) 0 else it }
        if (carriesImages && chain.drop(start).none { it.vision == true }) {
            throw ImageAttachmentsUnsupported()
        }
        var request = request
        var lastFailure: Throwable? = repairFailure
        var skippedForImages = false
        for (index in start until chain.size) {
            val binding = chain[index]
            if (failedRepair?.binding?.fingerprint() == binding.fingerprint()) continue
            // A picture is data, not a hint: sending it to a model the catalogue says is text-only is the silent
            // fallback defect. Skip it and try the next slot; if none can see, the check above already refused.
            if (carriesImages && binding.vision != true) {
                skippedForImages = true
                continue
            }
            val who: AttemptWho
            val client: ChatClient
            if (index == 0) {
                who = mainAttempt
                client = firstClient
            } else {
                // The credential is read at dispatch, under the store lock, and only if the stored pair still has
                // this binding's origin and wire format. A null answer is a configuration change, not an outage.
                val key = runCatching { snapshots.credentialOf(binding) }.getOrNull() ?: continue
                trace?.redactCredential(key.value)
                val settings = snapshots.settingsOf(binding)
                val built = runCatching { createClient(settings, key) }.getOrNull() ?: continue
                request = withModel(request, settings).copy(stream = ProviderClients.supportsStreaming(settings))
                client = built
                who = AttemptWho(binding.accountId, binding.providerId, binding.modelId, "fallback", binding)
            }
            try {
                val turn = startOn(client, request, listener, trace, who, usageBase, remainingMs)
                preferredBinding = binding.fingerprint()
                return AttemptedTurn(turn, who, client, request)
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                if (dev.pocketagent.model.ProviderFailover.decideForFailure(t) !=
                    dev.pocketagent.model.FailoverDecision.NEXT_PROVIDER
                ) {
                    throw t
                }
                lastFailure = t
                val next = chain.getOrNull(index + 1)
                val failure = dev.pocketagent.agent.ModelFailure.of(t)
                if (next != null && failure != null) {
                    // One line per switch, key-free and URL-free by construction: ids and a reason word only.
                    lastSwitch = dev.pocketagent.model.Failover.record(
                        binding.profile(),
                        next.profile(),
                        dev.pocketagent.model.ProviderFailover.kindFor(failure),
                    )
                }
            }
        }
        // If a text-only slot was skipped after the vision-capable ones failed, the owner's outcome is still "no
        // selected model can read images"; do not disguise it as the last provider's rate-limit error.
        if (carriesImages && skippedForImages) throw ImageAttachmentsUnsupported()
        throw lastFailure ?: PlannerUnavailable("no provider in the list has a usable credential")
    }

    /**
     * The hand-written list path, for a host with no account store (a test, an old embedder).
     *
     * Not the production route: it has no account row behind its profiles, so a verified mark cannot carry the
     * configuration identity the round-2 review requires. It still reads its own key store ([providers]) and never
     * an account's key slot.
     */
    private fun planWithProviderList(
        list: dev.pocketagent.model.ProviderList,
        mainAttempt: AttemptWho,
        usageBase: dev.pocketagent.agent.usage.UsageWho?,
        firstClient: ChatClient,
        request: ChatRequest,
        listener: TurnListener,
        trace: ModelTrace?,
        remainingMs: () -> Long,
        failedRepair: AttemptWho?,
        repairFailure: Throwable?,
    ): AttemptedTurn {
        val attempted = mutableSetOf<String>()
        // Start where the task already is, not at the top of the list: a provider that just failed must not be
        // charged a second failing request on the next step.
        var profile: dev.pocketagent.model.ProviderProfile? = list.from(preferred?.id).firstOrNull()
        if (failedRepair != null) {
            attempted += failedRepair.accountId
            if (profile == null || profile.id in attempted) {
                profile = dev.pocketagent.model.Failover.next(list.profiles, attempted)
                    ?: throw (repairFailure ?: PlannerUnavailable("no provider available to finish JSON repair"))
            }
        }
        var request = request
        while (true) {
            val current = profile
            val client: ChatClient
            val who: AttemptWho
            if (current == null) {
                client = firstClient
                who = mainAttempt
            } else {
                attempted += current.id
                // The wire format comes from this entry's own profile. When it cannot be resolved, the entry is
                // skipped exactly like one with no readable key — never replaced by the main settings.
                val settingsForCurrent = activeFor(current)
                if (settingsForCurrent == null) {
                    profile = dev.pocketagent.model.Failover.next(list.profiles, attempted)
                        ?: throw PlannerUnavailable("no provider in the list has a usable credential")
                    continue
                }
                // The streaming flag is a property of *this* provider's adapter, not of the one the plan started
                // with: sending stream=true to an adapter that only speaks non-stream requests is a Malformed
                // before any HTTP, which looked like a provider failure and hid the real one.
                request = withModel(request, settingsForCurrent)
                    .copy(stream = ProviderClients.supportsStreaming(settingsForCurrent))
                // No credential for this entry: **skip it**, never borrow a client that points somewhere else.
                val resolved = clientFor(current, trace)
                if (resolved == null) {
                    // The entry was counted as attempted above, so this cannot spin: the list is finite.
                    profile = dev.pocketagent.model.Failover.next(list.profiles, attempted)
                        ?: throw PlannerUnavailable("no provider in the list has a usable credential")
                    continue
                }
                client = resolved
                // P1-3: the book is charged to **this** entry, at dispatch, from the settings the request is built
                // with — not to a main binding re-read when the answer arrives.
                val chainRole = if (current.id == list.profiles.firstOrNull()?.id) "main" else "fallback"
                who = AttemptWho(
                    accountId = current.id,
                    providerId = settingsForCurrent.provider,
                    model = settingsForCurrent.model,
                    role = chainRole,
                )
            }
            try {
                val turn = startOn(client, request, listener, trace, who, usageBase, remainingMs)
                current?.let { preferred = it }
                return AttemptedTurn(turn, who, client, request)
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                val decision = dev.pocketagent.model.ProviderFailover.decideForFailure(t)
                if (decision != dev.pocketagent.model.FailoverDecision.NEXT_PROVIDER) throw t
                val next = dev.pocketagent.model.Failover.next(list.profiles, attempted)
                val failure = dev.pocketagent.agent.ModelFailure.of(t)
                if (current != null && next != null && failure != null) {
                    // One line per switch, key-free and URL-free by construction: ids and a reason word only.
                    lastSwitch = dev.pocketagent.model.Failover.record(
                        current,
                        next,
                        dev.pocketagent.model.ProviderFailover.kindFor(failure),
                    )
                }
                if (next == null) throw t
                profile = next
            }
        }
    }

    /**
     * One attempt on one client.
     *
     * The branch reads the request's **own** stream flag rather than a value captured outside the loop: the flag
     * belongs to the provider being tried, and carrying the first provider's choice into the second is how a
     * non-stream adapter receives stream=true and answers Malformed before any HTTP.
     */
    private fun startOn(
        client: ChatClient,
        request: ChatRequest,
        listener: TurnListener,
        trace: ModelTrace?,
        /** The account/provider/model/role this exact send is for, frozen before the call. */
        who: AttemptWho,
        /** The run coordinates from plan start, so a settings edit cannot move the entry to another configuration. */
        usageBase: dev.pocketagent.agent.usage.UsageWho?,
        remainingMs: () -> Long,
    ): dev.pocketagent.llm.Turn {
        val remaining = remainingMs()
        if (remaining <= 0L) throw LlmError.Timeout()
        val asked = request.copy(timeoutMs = minOf(remaining, if (request.stream) STREAM_TIMEOUT_MS else WHOLE_TIMEOUT_MS))
        val attempt = trace?.begin("planner", asked)
        val progress = object : TurnListener {
            override fun onReasoning(piece: String) { attempt?.onReasoning(piece); listener.onReasoning(piece) }
            override fun onText(piece: String) { attempt?.onText(piece); listener.onText(piece) }
            override fun onToolDelta() { attempt?.onToolDelta(); listener.onToolDelta() }
        }
        // M9: which logical attempt this send is. `plan()` may ask once more (a reply that never came or came
        // unusable), and each of those is a real request with its own token block — so the id carries the count.
        val attemptNo = plannerAttempts.incrementAndGet()
        return try {
            client.start(asked, progress).await().also { turn ->
                attempt?.finish(turn)
                recordPlannerUsage(turn, attemptNo, who, usageBase)
            }
        } catch (failure: Throwable) {
            attempt?.finish(null, failure)
            // A failed request still happened: recorded with no token block, so the count of real calls is true (a
            // refused key is still a request). A cancelled one is not the provider's bill, and is dropped.
            if (failure !is kotlinx.coroutines.CancellationException) recordPlannerUsage(null, attemptNo, who, usageBase)
            throw failure
        }
    }

    /** One planning call's entry for **the attempt that ran**, or nothing when this host keeps no book. */
    private fun recordPlannerUsage(
        turn: dev.pocketagent.llm.Turn?,
        attempt: Int,
        who: AttemptWho,
        base: dev.pocketagent.agent.usage.UsageWho?,
    ) {
        val sink = usage ?: return
        // The book refuses a repeated attempt id, so the coordinates only have to be stable within one send.
        val start = base ?: dev.pocketagent.agent.usage.UsageWho()
        sink(
            start.copy(
                accountId = who.accountId,
                providerId = who.providerId,
                model = who.model,
                role = who.role,
                // Per **call**, not per planner instance: `PrefsPlanner` builds one of these per plan, so an
                // instance counter made every send after the first look like a duplicate (see `UsageAttempts`).
                attemptId = attempts.next(start.runId, "planner", attempt),
                usageMissing = turn?.usage == null,
            ),
            turn?.usage,
        )
    }

    /** The request aimed at [settings]' model: the messages and tools are the caller's, only the model changes. */
    private fun withModel(request: ChatRequest, settings: ModelSettings): ChatRequest =
        if (request.model == settings.model) request else request.copy(model = settings.model)

    private fun clientFor(profile: dev.pocketagent.model.ProviderProfile, trace: ModelTrace?): ChatClient? {
        // A hand-written profile's key lives in the legacy list store; the account table this planner no longer reads
        // for a chain entry. (The production chain is bindings from the snapshot, and credentials go through
        // `ModelSnapshots.credentialOf` there, never a raw slot.)
        val key = runCatching { providers?.key(profile) }.getOrNull()
            ?.let { dev.pocketagent.secrets.PlannerCredential(it) } ?: return null
        trace?.redactCredential(key.value)
        return runCatching { createClient(activeFor(profile) ?: return null, key) }.getOrNull()
    }

    /**
     * The settings for one profile.
     *
     * The **provider id is the flavour's built-in id**, not the profile's own: `ModelSettings.spec` resolves the
     * adapter from that id, so a custom profile id would silently fall back to the default flavour and send the
     * wrong wire format. The address and model are the profile's; only the id is borrowed, because that is the field
     * this app already uses to mean "which wire format".
     */
    private fun activeFor(profile: dev.pocketagent.model.ProviderProfile): ModelSettings? {
        // A hand-written profile carries a flavour, not an account: the wire format is the flavour's built-in id.
        // The account chain's own levels come from the snapshot's bindings, not from this legacy escape hatch.
        val providerId = Providers.all.firstOrNull { it.flavor == profile.flavor }?.id ?: return null
        return ModelSettings(
            provider = providerId,
            baseUrl = profile.baseUrl,
            model = profile.model,
            thinkingDepth = config.thinkingDepth(),
        )
    }

    /**
     * The provider this task is currently using, once one has succeeded.
     *
     * Not persisted: a task is the unit that must not re-fail, and a stored preference would make a temporary outage
     * permanent by silently reordering the owner's list.
     */
    @Volatile
    private var preferred: dev.pocketagent.model.ProviderProfile? = null

    /** The chain entry that answered last, for the hand-over between retries of one message. */
    @Volatile
    private var preferredBinding: String? = null

    /** The request id the two preferences above belong to; null means "no session", so each call is its own message. */
    @Volatile
    private var preferredRequestId: String? = null

    private fun beginPlan(requestId: String?) {
        if (requestId == null || requestId != preferredRequestId) {
            preferred = null
            preferredBinding = null
        }
        preferredRequestId = requestId
    }

    /**
     * The account:model pair a chain entry is named by, matching [preferredBinding]'s stored form.
     */
    private fun dev.pocketagent.model.RoleBinding.Ready.fingerprint(): String = "$accountId:$modelId"

    /** A descriptor for the switch line: ids, title and wire format, never a key or a full URL in the message. */
    private fun dev.pocketagent.model.RoleBinding.Ready.profile(): dev.pocketagent.model.ProviderProfile =
        dev.pocketagent.model.ProviderProfile(
            id = fingerprint(),
            name = accountId,
            flavor = dev.pocketagent.model.Providers.spec(providerId).flavor,
            baseUrl = baseUrl,
            model = modelId,
        )

    /** M9: the send and attempt counters that make one planning call's attempt id unique within its run. */
    private val plannerAttempts = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * The account, wire format, model and chain role one dispatch is for.
     *
     * A value, not a re-read: the page can show a different main model by the time this call ends, and [startOn]'s
     * success and failure rows must both name the configuration that actually received the request.
     */
    private data class AttemptWho(
        val accountId: String,
        val providerId: String,
        val model: String,
        val role: String,
        /**
         * The frozen binding this request was dispatched through, or null for the hand-written provider list (which
         * has no account row and therefore no configuration identity a verified mark could carry).
         */
        val binding: dev.pocketagent.model.RoleBinding.Ready? = null,
    )

    /** One answered request, with the attempt whose client produced it (for the verified mark). */
    private data class AttemptedTurn(
        val turn: dev.pocketagent.llm.Turn,
        val who: AttemptWho,
        val client: ChatClient,
        val request: ChatRequest,
    )

    /** The last switch, for the run record. Null when this plan never switched. */
    @Volatile
    var lastSwitch: String? = null
        private set
}

/**
 * Deterministic planner for tests / when the model is unavailable.
 *
 * The demo sentence is not copy of its own: it is the same plan the preview shows, written in whatever language
 * [texts] speaks, so an English phone does not answer with Chinese.
 */
class FixedPlanner(
    private val plan: AgentPlan? = null,
    private val texts: Texts,
) : Planner {
    /** Preview/debug without a Context, and unit tests: English copy, never the app's Chinese default. */
    constructor() : this(plan = null, texts = FixedTexts)

    override fun plan(userText: String, context: PlanContext): AgentPlan =
        (plan ?: DemoTexts.planWithApproval(texts)).copy(body = userText)
}


object PlannerJson {
    /**
     * G3c: [text] as a plain chat answer, or null when it must not be shown.
     *
     * Three things disqualify it: it *looks* like a plan attempt (an opening brace, a fence, a JSON key), it is
     * too short to be an answer ("ok"), or it is so long that it is a truncated dump. The caller shows what is
     * left as `reply`, which the session already renders as one assistant line with no task attached.
     */
    private fun plainAnswer(text: String): String? {
        val clean = text.trim()
        if (clean.length < 2) return null
        if (clean.length > MAX_PLAIN_ANSWER) {
            // A cut-off answer still helps if it is prose; mark it so the owner knows why it stops.
            return clean.take(MAX_PLAIN_ANSWER).trimEnd() + "…"
        }
        val head = clean.removePrefix("```json").removePrefix("```").trimStart()
        if (head.startsWith("{") || head.startsWith("[")) return null
        if (head.contains("\"steps\"") || head.contains("\"pkg\"")) return null
        return clean
    }

    /** A non-task answer, in the same shape the prompt's own `reply` key produces. */
    private fun answer(text: String): AgentPlan =
        AgentPlan(title = "", app = "", pkg = "", to = "", body = "", steps = emptyList(), reply = text)

    /** Past this, a non-JSON reply is a dump rather than something a person reads on a phone. */
    private const val MAX_PLAIN_ANSWER = 2000

    private val FENCE_REGEX = Regex("""```(?:[A-Za-z0-9_-]+)?\s*([\s\S]*?)```""")
    private val TRAILING_COMMA_REGEX = Regex(""",(\s*[}\]])""")

    /** Model-output failures that one schema repair can correct. No rejected output is dispatched. */
    internal fun isRetryableParseFailure(error: PlannerUnavailable): Boolean {
        val msg = error.message.orEmpty()
        return msg.startsWith("planner sent invalid JSON") ||
            msg == "empty planner response" ||
            msg == "planner did not finish normally" ||
            msg in setOf(
                "planner missing title", "planner missing app", "planner missing pkg",
                "planner missing steps", "planner has no steps", "planner bad step",
                "planner returned more than one answer shape",
            )
    }

    /**
     * Tolerant JSON-object extractor for planner responses.
     *
     * Handles common LLM wrapping quirks without inventing fields:
     *  - BOM / zero-width chars
     *  - prose before/after a markdown code fence (` ```json ... ``` ` or ` ```JSON ... ``` `)
     *  - prose before/after a balanced `{ ... }` object
     *  - single-element array wrapping a plan object (`[{...}]`)
     *  - trailing commas before `}` / `]` and unescaped literal newlines inside string values
     */
    internal fun extractJsonObject(raw: String): JSONObject? {
        val cleaned = raw
            .replace("\uFEFF", "")
            .replace("\u200B", "")
            .replace("\u200C", "")
            .replace("\u200D", "")
            .trim()
        if (cleaned.isEmpty()) return null

        val candidates = LinkedHashSet<String>()
        candidates += cleaned

        // 1. Any fenced code blocks (supports leading/trailing prose and uppercase ```JSON).
        for (match in FENCE_REGEX.findAll(cleaned)) {
            match.groupValues[1].trim().takeIf { it.isNotEmpty() }?.let { candidates += it }
        }
        // 2. Simple prefix/suffix fence stripping (including case-insensitive ```JSON).
        val fenceStripped = cleaned
            .replaceFirst(Regex("""^```[A-Za-z0-9_-]*\s*"""), "")
            .replaceFirst(Regex("""\s*```$"""), "")
            .trim()
        if (fenceStripped.isNotEmpty()) candidates += fenceStripped

        // 3. First balanced `{ ... }` span inside the text (handles prose before/after raw JSON).
        extractBalancedSpan(cleaned, '{', '}')?.let { candidates += it }
        extractBalancedSpan(fenceStripped, '{', '}')?.let { candidates += it }

        for (candidate in candidates) {
            parseObjectOrSingleArray(candidate)?.let { return it }
            val repaired = repairJsonSyntax(candidate)
            if (repaired != candidate) {
                parseObjectOrSingleArray(repaired)?.let { return it }
            }
        }
        return null
    }

    private fun parseObjectOrSingleArray(candidate: String): JSONObject? {
        val trimmed = candidate.trim()
        if (trimmed.startsWith("{")) {
            return runCatching { JSONObject(trimmed) }.getOrNull()
        }
        if (trimmed.startsWith("[")) {
            val arr = runCatching { org.json.JSONArray(trimmed) }.getOrNull() ?: return null
            if (arr.length() == 1) {
                return arr.optJSONObject(0)
            }
        }
        return null
    }

    private fun repairJsonSyntax(text: String): String {
        val noTrailingCommas = TRAILING_COMMA_REGEX.replace(text, "$1")
        return escapeNewlinesInsideStrings(noTrailingCommas)
    }

    private fun escapeNewlinesInsideStrings(text: String): String {
        val out = StringBuilder(text.length + 16)
        var inString = false
        var escaped = false
        for (ch in text) {
            if (inString) {
                if (escaped) {
                    out.append(ch)
                    escaped = false
                } else {
                    when (ch) {
                        '\\' -> {
                            out.append(ch)
                            escaped = true
                        }
                        '"' -> {
                            out.append(ch)
                            inString = false
                        }
                        '\n' -> out.append("\\n")
                        '\r' -> out.append("\\r")
                        '\t' -> out.append("\\t")
                        else -> out.append(ch)
                    }
                }
            } else {
                if (ch == '"') inString = true
                out.append(ch)
            }
        }
        return out.toString()
    }

    private fun extractBalancedSpan(text: String, open: Char, close: Char): String? {
        val start = text.indexOf(open)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val ch = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    open -> depth++
                    close -> {
                        depth--
                        if (depth == 0) return text.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }

    fun parse(text: String?, stop: StopReason, context: PlanContext): AgentPlan {
        if (text == null) throw PlannerUnavailable("empty planner response")
        // G3c: a reply that ran out of tokens is not a plan, but it can still be an *answer* — a long list of
        // apps, an explanation. When the text cannot be a plan and it reads as prose, the owner gets the prose
        // instead of "the model's reply was unreadable". A truncated JSON *object* is never shown: half a plan is
        // not an answer, and the missing half is the part that would say what to do.
        if (stop == StopReason.MaxTokens) {
            val prose = plainAnswer(text)
            if (prose != null) return answer(prose)
            throw PlannerUnavailable("planner did not finish normally")
        }
        if (stop != StopReason.EndTurn) throw PlannerUnavailable("planner did not finish normally")
        var json = extractJsonObject(text) ?: run {
            // G3c: not an object — a list, a sentence, a markdown table — is the model answering rather than
            // planning (the vivo log: a long app list, `not an object`). Shown as the answer it is, with no
            // action attached, so nothing is dispatched from a shape the parser did not validate.
            val prose = plainAnswer(text)
            if (prose != null) return answer(prose)
            throw PlannerUnavailable("planner sent invalid JSON: ${structureOf(text)}")
        }
        // Some providers answer with the plan one level down (`{"plan": {…}}`) when the schema was described that
        // way. Unwrapping here keeps every field lookup below in one place.
        json.optJSONObject("plan")?.let { json = it }
        // M10a: a reply or a clarify is not a task either. Three keys can carry a non-task answer; more than one
        // of them in one response is a model that could not decide, and the runtime refuses instead of picking.
        val reply = when (val value = json.opt("reply")) {
            null, JSONObject.NULL -> null
            is String -> value.trim().takeIf { it.isNotEmpty() }
                ?: throw PlannerUnavailable("planner reply is empty")
            else -> throw PlannerUnavailable("planner reply is not a string")
        }
        val clarify = when (val value = json.opt("clarify")) {
            null, JSONObject.NULL -> null
            is String -> value.trim().takeIf { it.isNotEmpty() }
                ?: throw PlannerUnavailable("planner clarify is empty")
            else -> throw PlannerUnavailable("planner clarify is not a string")
        }
        val settingsObject = json.optJSONObject("settings")
        if (listOf(reply != null, clarify != null, settingsObject != null).count { it } > 1) {
            throw PlannerUnavailable("planner returned more than one answer shape")
        }
        if (reply != null) {
            return AgentPlan(title = "", app = "", pkg = "", to = "", body = "", steps = emptyList(), reply = reply)
        }
        if (clarify != null) {
            return AgentPlan(title = "", app = "", pkg = "", to = "", body = "", steps = emptyList(), clarify = clarify)
        }
        // M04: a settings proposal is not a task and has no title/app/steps. It is read before the task shape is
        // required, so "your name is Chengshan now" can never be mistaken for opening an app called Chengshan.
        // Validation stays here, in the runtime: an id or value this app does not own becomes a Clarify request
        // (one question), never a default the model invented.
        settingsObject?.let { settings ->
            return AgentPlan(
                title = "",
                app = "",
                pkg = "",
                to = "",
                body = "",
                steps = emptyList(),
                settings = dev.pocketagent.agent.settings.SettingsJson.parse(settings),
            )
        }
        fun required(name: String): String {
            val value = json.opt(name)
            if (value !is String || value.isBlank()) throw PlannerUnavailable("planner missing $name")
            return value
        }

        /** A field only some tasks have: absent, null or blank all mean "this task does not have one". */
        fun optional(name: String): String = (json.opt(name) as? String)?.trim().orEmpty()
        // `to` and `body` belong to a *send* task, and only a send task may name a recipient.
        //
        // Both used to be required, so a model asked to "open Settings and look at Wi-Fi" had to invent a
        // recipient to satisfy the schema — and the session then announced the task as a message being sent
        // to "Wi-Fi settings screen showing the currently connected network". The schema is what decides:
        // a plan without a recipient is an app task, and the announcement follows the plan, not the model's
        // willingness to leave a field blank.
        val to = optional("to")
        val body = optional("body")
        // A send task is one with something to send. That is the only field that distinguishes it: a recipient
        // without a body is a lookup that the model answered with a sentence instead of a person (the device
        // run had `to="Wi-Fi settings screen showing the currently connected network"`, `body=""`). Clearing
        // the recipient here — rather than hoping the model leaves it blank — is what keeps the announcement,
        // and every later line that names a recipient, from describing an app task as a message.
        val sendsMessage = body.isNotEmpty() && to.isNotEmpty()
        val stepsArr = json.optJSONArray("steps") ?: throw PlannerUnavailable("planner missing steps")
        if (stepsArr.length() == 0) throw PlannerUnavailable("planner has no steps")
        val steps = (0 until stepsArr.length()).map {
            val v = stepsArr.opt(it)
            if (v !is String || v.isBlank()) throw PlannerUnavailable("planner bad step")
            // A step is a short phrase on the owner's card, not the model's plan paragraph: see shortStep.
            LoopOutcome.shortStep(v)
        }
        // A reminder has no app: it is a schedule and nothing to open. Requiring `app`/`pkg` for it made the
        // planner call every such plan unreadable, and the owner got "the model's reply was unusable" for a
        // perfectly good reminder (device run, 5560, 2026-11-19).
        val schedule = scheduleOrNull(json)
        val subtasks = subtasksOrEmpty(json)
        // M10a: the relaxation is for a *pure reminder* — it is delivered as text and opens nothing. A scheduled
        // task (goal without a reminder) still names the app it will drive at the time; letting it omit app/pkg
        // would silently turn a missing app into a reminder that never runs the goal.
        val reminderOnly = schedule?.reminder != null
        fun requiredUnlessReminder(name: String): String = if (reminderOnly) optional(name) else required(name)
        return AgentPlan(
            title = required("title"),
            // With stages, the first one is what is announced and launched. A model that writes the last app at the top
            // ("open Clock, then Settings" naming Settings) has still said plainly where it starts.
            app = subtasks.firstOrNull()?.app?.takeIf { it.isNotBlank() } ?: requiredUnlessReminder("app"),
            pkg = subtasks.firstOrNull()?.pkg ?: requiredUnlessReminder("pkg"),
            // 11-22: a staged send leaves body empty on purpose — the prompt says so, the words come from an earlier
            // app's screen — so the rule above would clear the recipient and the run would finish without sending.
            // The exception is narrow: the last stage consumes a slot an earlier one produced. A recipient on any
            // other body-less plan is still the Wi-Fi case above.
            // A last stage that also produces a slot is a lookup, not a fill: it sends nothing (11-22, OCR).
            to = if (sendsMessage || (to.isNotEmpty() && subtasks.lastOrNull()?.let { it.needs.isNotEmpty() && it.produces == null } == true)) to else "",
            body = if (sendsMessage) body else "",
            steps = steps,
            schedule = schedule,
            subtasks = subtasks,
        )
    }

    /**
     * W5a: the subtask list, or empty for a single-app plan, with every check that shape alone can decide.
     *
     * Refused here rather than on a device, because each of these makes the plan's meaning unknowable:
     *
     *  - a **slot produced twice** — the later step silently overwrites the earlier value, and the message gets
     *    the wrong app's contents;
     *  - a **slot needed before it is produced** (including one nothing produces) — "use the name you will find";
     *  - a **slot whose name is not an identifier** — it travels into a prompt and into the gate's refusal text.
     *
     * What is *not* checked here: whether each package is one the owner confirmed. The parser does not know what
     * was confirmed; the session checks that when a subtask is entered.
     */
    private fun subtasksOrEmpty(json: JSONObject): List<Subtask> {
        val array = json.optJSONArray("subtasks") ?: return emptyList()
        if (array.length() == 0) return emptyList()
        val produced = LinkedHashSet<SlotName>()
        val out = ArrayList<Subtask>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: throw PlannerUnavailable("subtask $i is not an object")
            val title = (item.opt("title") as? String)?.trim().orEmpty()
            if (title.isBlank()) throw PlannerUnavailable("subtask $i has no title")
            val app = (item.opt("app") as? String)?.trim().orEmpty()
            val pkg = (item.opt("pkg") as? String)?.trim().orEmpty()
            if (pkg.isBlank()) throw PlannerUnavailable("subtask $i has no package")

            val needs = (0 until (item.optJSONArray("needs")?.length() ?: 0)).map { n ->
                val need = item.optJSONArray("needs")!!.optJSONObject(n)
                    ?: throw PlannerUnavailable("subtask $i need $n is not an object")
                val slot = SlotName.of(need.optString("slot"))
                    ?: throw PlannerUnavailable("subtask $i need $n is not a slot name")
                val shape = SlotShape.of(need.optString("shape"))
                    ?: throw PlannerUnavailable("subtask $i need $n has an unknown shape")
                // Forward and dangling references are the same failure: the value does not exist yet.
                if (slot !in produced) {
                    throw PlannerUnavailable("subtask $i needs \"${slot.raw}\", which no earlier step produces")
                }
                SlotNeed(slot, shape)
            }

            val produces = item.optString("produces").takeIf { it.isNotBlank() }?.let { raw ->
                val slot = SlotName.of(raw)
                    ?: throw PlannerUnavailable("subtask $i produces \"$raw\", which is not a slot name")
                if (!produced.add(slot)) {
                    throw PlannerUnavailable("two steps produce \"${slot.raw}\"; the later would overwrite the earlier")
                }
                slot
            }

            out += Subtask(title = LoopOutcome.shortStep(title), app = app, pkg = pkg, needs = needs, produces = produces)
        }
        return out
    }

    /**
     * The shape of a reply we could not read: key names and value kinds, never the values.
     *
     * A model that answers with the wrong shape is a prompt problem, and the only way to see it is to know which
     * keys arrived and what kind each was. The values are the owner's words and the model's output — neither
     * belongs in a log line, and a key could be echoed into one too, so only the *set* of top-level names and
     * their JSON types are reported.
     */
    private fun structureOf(text: String): String {
        val body = text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        return runCatching {
            val obj = JSONObject(body)
            val keys = obj.keys().asSequence().sorted().joinToString(",") { key ->
                val kind = when (val value = obj.opt(key)) {
                    null, JSONObject.NULL -> "null"
                    is String -> "string"
                    is Number -> "number"
                    is Boolean -> "boolean"
                    is JSONObject -> "object"
                    is org.json.JSONArray -> "array"
                    else -> "other"
                }
                "$key:$kind"
            }
            "keys=[$keys]"
        }.getOrElse { "not an object" }
    }

    /**
     * W1f: the `schedule` object, or null when the plan is to run now.
     *
     * Absent, null and `{}` are all "run it now" — a model that leaves an empty object should not create a plan
     * with nothing in it. Anything *present but unusable* (no goal, a weekday nobody understands) is a planner
     * failure, not something to paper over: silently dropping the schedule would run the task immediately, which
     * is the opposite of what the owner asked for.
     */
    private fun scheduleOrNull(json: JSONObject): dev.pocketagent.agent.scheduling.ScheduleRequest? {
        val raw = json.opt("schedule")
        // Not a JSON object: the value is there but wrong. A string like "every day at 8" cannot be interpreted
        // here without guessing, so the run is refused and the owner is asked again.
        if (raw == null || raw == JSONObject.NULL) return null
        if (raw !is JSONObject) throw PlannerUnavailable("schedule is not an object")
        val goal = (raw.opt("goal") as? String)?.trim().orEmpty()
        val reminder = (raw.opt("reminder") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        // A reminder carries its own text, so a goal is optional for one; a plain task needs something to do.
        if (goal.isEmpty() && reminder == null) return null
        fun text(name: String): String? = (raw.opt(name) as? String)?.trim()?.takeIf { it.isNotEmpty() }
        // A clock is passed on only if it *is* one; "25:99" is left out, so the editor reports a missing time
        // rather than "could not read 25:99" for a value the model invented.
        fun clock(name: String): String? = (raw.opt(name) as? String)?.trim()?.takeIf {
            Regex("""(\d{1,2})[:：](\d{2})""").matchEntire(it)?.let { m ->
                val hour = m.groupValues[1].toIntOrNull() ?: return@let false
                val minute = m.groupValues[2].toIntOrNull() ?: return@let false
                hour in 0..23 && minute in 0..59
            } ?: false
        }
        val times = raw.optJSONArray("repeatTimes")?.let { array ->
            (0 until array.length()).mapNotNull { i -> (array.opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() } }
        }.orEmpty()
        val weekdays = raw.optJSONArray("weekdays")?.let { array ->
            (0 until array.length()).mapNotNull { i -> (array.opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() } }
        }.orEmpty()
        return dev.pocketagent.agent.scheduling.ScheduleRequest(
            goal = goal.ifEmpty { checkNotNull(reminder) },
            timing = dev.pocketagent.agent.scheduling.ScheduleTiming(
                at = text("at"),
                repeatAt = clock("repeatAt"),
                repeatTimes = times,
                zone = text("zone"),
                weekdays = weekdays,
                intervalMinutes = (raw.opt("intervalMinutes") as? Number)?.toLong()?.takeIf { it > 0 },
            ),
            condition = text("condition"),
            notifyWhen = dev.pocketagent.trigger.ConditionNotify.ofWire(text("notifyWhen") ?: "")
                ?: dev.pocketagent.trigger.ConditionNotify.BecomesMet,
            cooldownMinutes = (raw.opt("cooldownMinutes") as? Number)?.toLong()?.takeIf { it > 0 },
            whenIdle = raw.opt("whenIdle") as? Boolean ?: false,
            reminder = reminder,
        )
    }
}
