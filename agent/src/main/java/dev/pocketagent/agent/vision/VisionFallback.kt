package dev.pocketagent.agent.vision

import dev.pocketagent.agent.display.DisplayPlanningView
import dev.pocketagent.contracts.FrameSample

/**
 * W1e: the one place a screenshot may leave the phone, and the whole of the decision around it.
 *
 * It sits beside the OCR fallback because it shares that fallback's picture: the frame was captured for local
 * reading, and [sample] hands over the same bytes with the verdict that was already made about them. No second
 * capture, and no second opinion about whether a screen is sensitive — [FrameSample.shareable] is the answer the
 * capture path gave, and this class must not re-derive it (two places deciding that is how a payment page gets
 * photographed).
 *
 * The order of questions is the feature:
 *
 *  1. the owner's switch ([VisionPref]) — off means nothing is sent;
 *  2. the frame's verdict — a blocked app, a sensitive field, a payment/password page or a FLAT_SECURE capture is
 *     never sent, even when the tree was empty and the picture would obviously help ([VisionGate] checks this
 *     before "would it help" for that reason);
 *  3. whether the cheap channels already answered — a screen read from text gives the model the words and a
 *     description of what is missing; the picture is spent only when that description is not in the words;
 *  4. who can be asked ([VisionRuntime]) — a text-only model is never sent a picture to find out it cannot see.
 *
 * Everything above the two injected picture operations is plain Kotlin, so a fake provider is enough to test the
 * decision without any screen ever leaving a test.
 */
class VisionFallback(
    /**
     * The frame captured for this screen, judged — normally the OCR fallback's own `lastFrame`.
     *
     * Null means the capture path failed; a refused frame is returned with `shareable = false` rather than as
     * null, because "we may not upload this" is different from "there is no picture".
     */
    private val sample: () -> FrameSample?,
    /** The owner's switch, read live: turning it off applies to the very next screen. */
    private val enabled: () -> Boolean,
    /** Who the picture may go to, or why nobody. Resolved per request, so a settings change applies immediately. */
    private val resolve: () -> VisionRuntime.Resolution,
    /** Draws a box on the original picture (see [VisionLocator]); injected because BitmapFactory is not in unit tests. */
    private val frame: (ByteArray, VisionLocator.Box) -> ByteArray,
    /** Crops and enlarges the framed box for the confirmation pass. */
    private val zoom: (ByteArray, VisionLocator.Box) -> ByteArray,
    /** The display's pixel size, so an answer outside it is refused rather than clamped. */
    private val size: () -> Pair<Int, Int>,
    private val log: (String) -> Unit = {},
) {

    /** What happened, in the caller's vocabulary — never a sentence for the owner. */
    sealed interface Outcome {
        /**
         * A point to tap, in **original screen pixels**.
         *
         * [unverified] means nothing on this screen could check the model's box beyond its own confirmation, which
         * is the case whenever the caller had no expected label. The caller should tap and then judge the effect.
         */
        data class Found(
            val x: Int,
            val y: Int,
            val confirmed: Boolean,
            val unverified: Boolean,
            val box: VisionLocator.Box,
        ) : Outcome

        /** The gate refused: nothing was sent. [reason] says which rule. */
        data class Skipped(val reason: VisionGate.Reason) : Outcome

        /** There was no picture to send (the capture path failed). */
        data class NoPicture(val reason: String) : Outcome

        /** The phone has no provider that may be shown a picture; [reason] is the owner's next step. */
        data class NotConfigured(val reason: VisionProviders.Unavailable) : Outcome

        /** A picture was sent and nothing came back to tap. */
        data class NotFound(val reason: VisionLocator.Reason) : Outcome

        /** The provider could not be asked (cannot see after all, unreachable, cancelled). */
        data class Unavailable(val reason: String) : Outcome
    }

    /**
     * Looks for [wanted] on [view]'s screen by sending its picture — unless one of the rules above says no.
     *
     * [expectedLabel] is the words the caller expects on the element, when it knows them; a disagreement is a
     * refusal, not a warning. Null means "nothing to check it against", which flags the result `unverified`.
     *
     * **Never throws for a provider problem**: a failed call is [Outcome.Unavailable], because a loop that
     * crashes on a slow model is worse than one that reports it could not look.
     */
    suspend fun locate(
        view: DisplayPlanningView,
        wanted: String,
        expectedLabel: String? = null,
    ): Outcome {
        val picture = sample()
        val verdict = VisionGate.decide(
            VisionGate.Facts(
                // The capture path's own verdict, not a second check: false here means "safe to share".
                protectedScreen = picture != null && !picture.shareable,
                // A view built from text exists *because* the tree could not describe the page, so the tree has
                // not answered this screen. A tree view is the opposite case, and the gate must not spend a
                // picture on it.
                treeAdequate = view.textLines.isEmpty(),
                wanted = wanted,
                ocrLines = view.textLines.map { it.text },
                enabled = enabled(),
            ),
        )
        if (verdict is VisionGate.Verdict.Skip) {
            log("vision-fallback outcome=skip reason=${verdict.reason.name.lowercase()}")
            return Outcome.Skipped(verdict.reason)
        }
        if (picture == null) {
            log("vision-fallback outcome=no_picture")
            return Outcome.NoPicture("no_capture")
        }
        return when (val who = resolve()) {
            is VisionRuntime.Resolution.None -> {
                log("vision-fallback outcome=not_configured reason=${who.reason.name.lowercase()}")
                Outcome.NotConfigured(who.reason)
            }
            is VisionRuntime.Resolution.Ready -> send(who, picture, wanted, expectedLabel)
        }
    }

    private suspend fun send(
        who: VisionRuntime.Resolution.Ready,
        picture: FrameSample,
        wanted: String,
        expectedLabel: String?,
    ): Outcome {
        val locator = VisionLocator(ask = who.ask, frame = frame, zoom = zoom, size = size)
        return when (val found = locator.locate(picture.png, wanted, expectedLabel)) {
            is VisionLocator.Result.Found -> {
                log(
                    "vision-fallback outcome=found provider=${who.label} " +
                        "box=${found.box.left},${found.box.top},${found.box.right},${found.box.bottom} " +
                        "confirmed=${found.confirmed} unverified=${found.unverified}",
                )
                Outcome.Found(found.x, found.y, found.confirmed, found.unverified, found.box)
            }
            is VisionLocator.Result.NotFound -> {
                log("vision-fallback outcome=not_found provider=${who.label} reason=${found.reason.name.lowercase()}")
                Outcome.NotFound(found.reason)
            }
            is VisionLocator.Result.Unavailable -> {
                log("vision-fallback outcome=unavailable provider=${who.label} reason=${found.reason.name.lowercase()}")
                Outcome.Unavailable(found.reason.name.lowercase())
            }
        }
    }
}
