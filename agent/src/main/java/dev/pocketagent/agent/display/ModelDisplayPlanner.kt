package dev.pocketagent.agent.display

import dev.pocketagent.agent.ModelPrompts
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ToolSpec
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
    private val timeoutMs: Long = 60_000,
    /**
     * The bundled guide for the app this task drives, or null when there is none.
     *
     * Resolved once when the loop is built, not per turn: the segment must be byte-identical across turns for the
     * provider's prefix cache to hold, and re-resolving per turn would also mean re-reading an asset on every
     * step. Null (the default) keeps every existing caller and test working unchanged.
     */
    private val knowledge: String? = null,
    // Reads a screen the tree could not describe (see `TextScreenPlanner`). Both capabilities on one planner:
    // the loop picks the vocabulary by what the view has, not by which implementation it holds.
) : DisplayPlanner, TextScreenPlanner {

    override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
        val request = ChatRequest(
            model = model,
            messages = listOf(
                Message.System(ModelPrompts.displayLoopSystem(language, knowledge)),
                Message.User(listOf(Part.Text(userText + "\n\n" + ModelPrompts.displayLoopScreen(nodes, done)))),
            ),
            tools = TOOLS,
            stream = false,
            timeoutMs = timeoutMs,
        )
        val turn = client.start(request).await()
        val call = turn.toolCalls.firstOrNull()
            ?: return DisplayTool.Wait
        return parse(call)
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
                Message.System(ModelPrompts.displayLoopSystem(language, knowledge)),
                Message.User(
                    listOf(
                        Part.Text(
                            userText + "\n\n" + ModelPrompts.displayLoopTextScreen(language, lines, quality, done),
                        ),
                    ),
                ),
            ),
            tools = TOOLS,
            stream = false,
            timeoutMs = timeoutMs,
        )
        val turn = client.start(request).await()
        val call = turn.toolCalls.firstOrNull() ?: return DisplayTool.Wait
        return parse(call)
    }

    /**
     * A tool call as the loop's vocabulary, or [DisplayTool.Wait] for anything unrecognised.
     *
     * Waiting is the safe answer: the loop re-observes and asks again, so a malformed call costs one turn rather
     * than acting on a guess. An unknown *ref* is not handled here — it is refused later, which is where it can
     * be told apart from a ref that simply went stale.
     */
    private fun parse(call: dev.pocketagent.llm.ToolCall): DisplayTool {
        val args = runCatching { JSONObject(call.argumentsJson) }.getOrNull() ?: return DisplayTool.Wait
        return when (call.name) {
            "tap" -> args.optString("ref").takeIf { it.isNotBlank() }?.let { DisplayTool.Tap(it) } ?: DisplayTool.Wait
            "tap_text" -> {
                val index = args.optInt("index", -1)
                if (index < 0) DisplayTool.Wait else DisplayTool.TapText(index, 0, 0)
            }
            "type" -> {
                val ref = args.optString("ref")
                val text = args.optString("text")
                if (ref.isBlank() || text.isEmpty()) DisplayTool.Wait else DisplayTool.Type(ref, text)
            }
            "scroll" -> {
                val ref = args.optString("ref")
                val direction = when (args.optString("direction").lowercase()) {
                    "backward", "back", "up" -> ScrollDirection.BACKWARD
                    else -> ScrollDirection.FORWARD
                }
                if (ref.isBlank()) DisplayTool.Wait else DisplayTool.Scroll(ref, direction)
            }
            "back" -> DisplayTool.Back
            "wait" -> DisplayTool.Wait
            // Blank text falls back to Wait rather than scrolling to "": an empty search would swipe the whole
            // budget looking for nothing.
            "scroll_to" -> args.optString("text").takeIf { it.isNotBlank() }?.let {
                DisplayTool.ScrollTo(it, maxSwipes = args.optInt("max_swipes", 12).coerceIn(1, 40))
            } ?: DisplayTool.Wait
            "wait_until" -> args.optString("text").takeIf { it.isNotBlank() }?.let {
                DisplayTool.WaitUntil(
                    text = it,
                    gone = args.optBoolean("gone", false),
                    timeoutMs = args.optLong("timeout_ms", 10_000L).coerceIn(500L, 60_000L),
                )
            } ?: DisplayTool.Wait
            "done" -> DisplayTool.Done(args.optString("answer"))
            "ask_user" -> DisplayTool.AskUser(args.optString("question"))
            else -> DisplayTool.Wait
        }
    }

    internal companion object {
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
        ): ModelDisplayPlanner {
            val config = dev.pocketagent.model.ModelStorage.config(context)
            val secrets = dev.pocketagent.model.ModelStorage.secrets(context)
            val pair = when (val state = dev.pocketagent.model.ModelPair.state(config, secrets)) {
                is dev.pocketagent.model.ModelPairState.Ready -> state.pair
                else -> throw IllegalStateException("model settings are not usable")
            }
            return ModelDisplayPlanner(
                client = dev.pocketagent.llm.ProviderClients.create(pair.settings, pair.key),
                model = pair.settings.model,
                language = dev.pocketagent.agent.ModelPrompts.reasoningLanguage(
                    context.resources.configuration.locales[0].language,
                ),
                knowledge = knowledgeFor(context, pkg),
            )
        }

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
        val TOOLS = listOf(
            ToolSpec(
                "tap_text",
                "Tap the recognised line with this index (a coordinate tap on its centre). Only on a page that gives no accessibility tree.",
                """{"type":"object","properties":{"index":{"type":"integer"}},"required":["index"]}""",
            ),
            ToolSpec("tap", "Tap the element with this ref.", """{"type":"object","properties":{"ref":{"type":"string"}},"required":["ref"]}"""),
            ToolSpec("type", "Replace the text of the field with this ref.", """{"type":"object","properties":{"ref":{"type":"string"},"text":{"type":"string"}},"required":["ref","text"]}"""),
            ToolSpec("scroll", "Scroll the element with this ref.", """{"type":"object","properties":{"ref":{"type":"string"},"direction":{"type":"string","enum":["forward","backward"]}},"required":["ref","direction"]}"""),
            ToolSpec("back", "Press the system back key.", """{"type":"object","properties":{}}"""),
            ToolSpec("wait", "Wait for the screen to change.", """{"type":"object","properties":{}}"""),
            ToolSpec(
                "scroll_to",
                "Scroll until this text is visible. Do not guess where it is: this reads after every swipe.",
                """{"type":"object","properties":{"text":{"type":"string"},"max_swipes":{"type":"integer"}},"required":["text"]}""",
            ),
            ToolSpec(
                "wait_until",
                "Wait until this text appears, or until it is gone. Read again before deciding anything.",
                """{"type":"object","properties":{"text":{"type":"string"},"gone":{"type":"boolean"},"timeout_ms":{"type":"integer"}},"required":["text"]}""",
            ),
            ToolSpec("done", "Answer the owner's question from what is on screen.", """{"type":"object","properties":{"answer":{"type":"string"}},"required":["answer"]}"""),
            ToolSpec("ask_user", "Ask the owner something only they know.", """{"type":"object","properties":{"question":{"type":"string"}},"required":["question"]}"""),
        )
    }
}
