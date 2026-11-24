package dev.pocketagent.agent.vision

import dev.pocketagent.agent.display.DisplayPlanningView
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.WindowType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class PreparedVisionImage(val png: ByteArray, val width: Int, val height: Int)

/**
 * M06a: the one place a screenshot may leave the phone for visual locating.
 *
 * The order of the questions is the safety property:
 *
 *  1. **is the feature on** — the owner's switch, read live;
 *  2. **is there a proven picture** — a capture that failed is a typed refusal, never an older `lastFrame`;
 *  3. **may it leave** — a sensitive/blocked/secure picture or one with no application window is refused before
 *     any provider is even resolved;
 *  4. **is it this moment** — lease, window, observation stamp, geometry and age are re-checked on every call,
 *     including the confirmation look, because a stopped run or a crossed screen must not spend a request;
 *  5. **is the cheap channel enough** — a complete tree or OCR already containing the wanted text spends nothing;
 *  6. **is there a provider that can see, through the planner credential**;
 *  7. **budget** — two model calls per step, two locates per run;
 *  8. **cancellation** — checked between the look and the confirmation, so a stop skips the second request.
 *
 * The uploaded image is the whole screen for the locating look (that is the region being searched) and only the
 * boxed crop for the confirmation look; the outcome carries a point and its evidence, never the picture.
 */
class VisionFallback(
    private val enabled: () -> Boolean,
    private val now: () -> Long,
    /** The display's current pixel size; a picture whose geometry differs is not the same screen. */
    private val size: () -> Pair<Int, Int>,
    /** Who may be asked, resolved per call so a settings change applies to the very next screen. */
    private val resolve: () -> VisionAccess.Resolution,
    /** Compresses the whole screenshot for the locating call; null means it could not be encoded. */
    private val prepareWhole: (dev.pocketagent.contracts.FrameSample) -> PreparedVisionImage? = {
        PreparedVisionImage(it.png, it.width, it.height)
    },
    /** Crops/frames/scales the box for the confirmation call; null means the close-up could not be produced. */
    private val crop: (ByteArray, VisionLocator.Box) -> ByteArray?,
    /** How old a capture may be. A screen read for OCR is fresh; a reused or delayed one is not. */
    private val maxAgeMs: Long = MAX_AGE_MS,
    private val log: (String) -> Unit = {},
) {

    /** Two calls per step (look + confirmation) and two locates per run, as the plan sets. */
    class Budget(
        val maxStepCalls: Int = MAX_CALLS_PER_STEP,
        val maxRunLocates: Int = MAX_LOCATES_PER_RUN,
    ) {
        var stepCalls: Int = 0
            private set
        var runLocates: Int = 0
            private set

        /** Called once per turn: a new step may spend its own two calls. */
        fun beginStep() {
            stepCalls = 0
        }

        internal fun spend(calls: Int) {
            stepCalls += calls
        }

        internal fun locate() {
            runLocates++
        }
    }

    /** A point on the screen in original display pixels. */
    data class Point(val x: Int, val y: Int)

    sealed interface Outcome {
        /** A candidate and its evidence. Deliberately no pixels: a caller that gets a point cannot resend a picture. */
        data class Found(
            val point: Point,
            val box: VisionLocator.Box,
            val confirmed: Boolean,
            val unverified: Boolean,
            /**
             * The picture the point was found in: its pixel size, the display's, and the crop's origin.
             *
             * [point] is in the picture's coordinates (the locator works on the encoded image, and a window
             * screenshot is both cropped and possibly scaled). Turning it into a tap needs this — VD-1124 H2.
             */
            val geometry: FrameGeometry? = null,
        ) : Outcome

        /** Nothing was sent, and [kind] says which rule stopped it. */
        data class Refused(val kind: FrameRefusalKind) : Outcome

        /** A picture was sent and nothing came back to tap. */
        data class NotFound(val reason: VisionLocator.Reason) : Outcome

        /** The provider could not be asked. */
        data class Unavailable(val reason: VisionLocator.Reason) : Outcome
    }

    /** True when a provider that may be shown a picture is configured right now. */
    fun available(): Boolean = enabled() && resolve() !is VisionAccess.Resolution.None

    /**
     * Looks for [wanted] on the screen [view] describes.
     *
     * [bound] is the capture outcome for that same observation. [evidence] states explicitly what the tree and
     * OCR described; the gate never infers it from "the view has no text lines" again.
     */
    suspend fun locate(
        view: DisplayPlanningView,
        bound: FrameOutcome?,
        wanted: String,
        evidence: ScreenEvidence,
        observation: Observation,
        expectedLease: String?,
        budget: Budget,
        expectedLabel: String? = null,
        cancelled: () -> Boolean = { false },
    ): Outcome {
        if (!enabled()) return refuse(FrameRefusalKind.DISABLED, "disabled")
        val frame = when (bound) {
            null -> return refuse(FrameRefusalKind.NO_CAPTURE, "no_capture")
            is FrameOutcome.Refused -> return refuse(bound.kind, bound.kind.name.lowercase())
            is FrameOutcome.Proven -> bound.frame
        }
        if (!frame.shareable) {
            return refuse(frame.refusal ?: FrameRefusalKind.SENSITIVE_FIELD, "not_shareable")
        }
        if (expectedLease.isNullOrBlank() || frame.leaseId != expectedLease) {
            return refuse(FrameRefusalKind.LEASE_MISMATCH, "lease_mismatch")
        }
        val window = observation.windows.lastOrNull { it.type == WindowType.APPLICATION }
        if (window == null || frame.windowId == null || frame.windowId != window.windowId.toString()) {
            return refuse(FrameRefusalKind.UNKNOWN_WINDOW, "window_mismatch")
        }
        // The picture, the view and the observation must be one moment. The stamp is the identity the engine
        // already uses for a stale proposal; this is the same comparison, on the picture.
        val observed = observation.stampForVision()
        if (frame.stamp != view.stamp || frame.stamp != observed) {
            return refuse(FrameRefusalKind.STAMP_MISMATCH, "stamp_mismatch")
        }
        val currentSize = size()
        if (frame.geometry.width != currentSize.first || frame.geometry.height != currentSize.second) {
            return refuse(FrameRefusalKind.GEOMETRY_MISMATCH, "geometry_mismatch")
        }
        val age = now() - frame.capturedAtMs
        if (age < -CLOCK_SKEW_MS || age > maxAgeMs) {
            return refuse(FrameRefusalKind.STALE, "stale age=$age")
        }
        // Explicit tree quality: a page the tree described is not a page to spend a picture on. A view with any
        // actionable node is planable through those nodes; the vision route exists for the no-tree screen.
        if (evidence.treeComplete || evidence.treeNodes > 0) {
            return refuse(FrameRefusalKind.TREE_SUFFICIENT, "tree ${evidence.treeNodes}")
        }
        if (evidence.wantedFoundByOcr) {
            return refuse(FrameRefusalKind.OCR_SUFFICIENT, "ocr")
        }
        if (budget.stepCalls + MAX_CALLS_PER_STEP > budget.maxStepCalls) {
            return refuse(FrameRefusalKind.BUDGET_EXHAUSTED, "step budget")
        }
        if (budget.runLocates >= budget.maxRunLocates) {
            return refuse(FrameRefusalKind.BUDGET_EXHAUSTED, "run budget")
        }
        val who = resolve()
        if (who is VisionAccess.Resolution.None) {
            return refuse(FrameRefusalKind.NO_PROVIDER, who.reason.name.lowercase())
        }
        who as VisionAccess.Resolution.Ready
        if (cancelled()) return refuse(FrameRefusalKind.CANCELLED, "cancelled")

        budget.locate()
        var calls = 0
        val ask = { prompt: String, image: ByteArray ->
            if (!enabled() || cancelled()) throw dev.pocketagent.llm.LlmError.Empty()
            calls++
            // The gate reserved two calls; the locator makes at most two. A third would be a programming error,
            // and the exception is mapped to Unavailable rather than silently spent.
            if (budget.stepCalls + calls > budget.maxStepCalls) throw dev.pocketagent.llm.LlmError.Empty()
            who.ask(prompt, image)
        }
        val whole = withContext(Dispatchers.IO) { prepareWhole(frame.sample) }
            ?: return Outcome.Unavailable(VisionLocator.Reason.UNAVAILABLE).also {
                budget.spend(calls)
                log("vision outcome=unavailable reason=encode provider=${who.label}")
            }
        fun originalBox(box: VisionLocator.Box) = VisionLocator.Box(
            left = box.left * frame.geometry.width / whole.width,
            top = box.top * frame.geometry.height / whole.height,
            right = box.right * frame.geometry.width / whole.width,
            bottom = box.bottom * frame.geometry.height / whole.height,
        )
        val result = withContext(Dispatchers.IO) {
            VisionLocator(
                ask = ask,
                confirm = { _, box -> crop(frame.sample.png, originalBox(box)) },
                size = { whole.width to whole.height },
                cancel = { cancelled() || !enabled() },
            ).locate(whole.png, wanted, expectedLabel = expectedLabel)
        }
        budget.spend(calls)
        if (!enabled()) return refuse(FrameRefusalKind.DISABLED, "disabled")
        if (cancelled()) return refuse(FrameRefusalKind.CANCELLED, "cancelled")
        return when (result) {
            is VisionLocator.Result.Found -> {
                val box = originalBox(result.box)
                log(
                    "vision outcome=found provider=${who.label} box=${box.left},${box.top}," +
                        "${box.right},${box.bottom} confirmed=${result.confirmed}",
                )
                Outcome.Found(
                    point = Point(box.centerX, box.centerY),
                    box = box,
                    confirmed = result.confirmed,
                    unverified = result.unverified,
                    geometry = frame.geometry,
                )
            }
            is VisionLocator.Result.NotFound -> {
                log("vision outcome=not_found provider=${who.label} reason=${result.reason.name.lowercase()}")
                Outcome.NotFound(result.reason)
            }
            is VisionLocator.Result.Unavailable -> {
                log("vision outcome=unavailable provider=${who.label} reason=${result.reason.name.lowercase()}")
                if (result.reason == VisionLocator.Reason.CANCELLED) {
                    Outcome.Refused(FrameRefusalKind.CANCELLED)
                } else {
                    Outcome.Unavailable(result.reason)
                }
            }
        }
    }

    private fun refuse(kind: FrameRefusalKind, why: String): Outcome {
        log("vision outcome=refused reason=${kind.name.lowercase()} detail=$why")
        return Outcome.Refused(kind)
    }

    companion object {
        const val MAX_CALLS_PER_STEP = 2
        const val MAX_LOCATES_PER_RUN = 2

        /** A capture older than this is not this screen; the OCR path reads within the same turn. */
        const val MAX_AGE_MS = 2_000L

        /** A clock a few milliseconds behind is not a stale frame. */
        private const val CLOCK_SKEW_MS = 500L
    }
}

/** M06a: the stamp the vision gate compares against, from the observation itself. */
internal fun Observation.stampForVision(): dev.pocketagent.contracts.ObservationStamp =
    dev.pocketagent.contracts.ObservationStamp(
        taskId = taskId,
        epoch = epoch,
        displayId = displayId,
        incarnation = incarnation,
        generation = generation,
        contentVersion = contentVersion,
    )
