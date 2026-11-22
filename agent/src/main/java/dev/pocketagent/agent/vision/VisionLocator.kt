/*
 * Ported from Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Project: wangzan101/Mika — https://github.com/wangzan101/Mika
 *   Sources: core/src/main/kotlin/com/wangzan101/mika/core/vision/Locator.kt (visionOnce, secondLook), and
 *            core/src/main/resources/prompts/roles/locate.md (the two prompts)
 *   Apache-2.0, Copyright Mika authors. See third_party/mika/LICENSE and NOTICE.
 *
 * Changes from upstream:
 *  - package moved to dev.pocketagent.agent.vision
 *  - 0–999 normalised coordinates are replaced by **pixels**: this app's tap path takes pixels with the
 *    observation's own stamp, and converting through a normalised space would be one more place to lose the
 *    original point
 *  - the corroboration rules are reduced to the two this app can check (name agreement, and a second look), because
 *    Mika's third one needs a grounding-verified model it can ask for that flag
 */
package dev.pocketagent.agent.vision

/**
 * Finds a described thing on a screen by showing a vision model the picture.
 *
 * The shape is Mika's, and every part of it exists because a vision model's box is **not** trustworthy on the first
 * answer:
 *
 *  1. **look** — ask for a box around the described element;
 *  2. **check the name** — if the model also read out what the element says, it must agree with what was asked for.
 *     A box around the wrong thing is the failure mode, and a name is the cheapest way to notice;
 *  3. **confirm by looking again** — draw a red frame on the box, show that crop back to the model, and ask a yes/no.
 *     A model that marked the wrong element often disagrees with itself on the second look;
 *  4. **keep the original pixels**. The zoom pass exists to *confirm*, never to redefine the point: cropping and
 *     rescaling and then mapping back is a silent way to be a few millimetres off, and a tap that lands slightly
 *     wrong is worse than one that does not happen.
 *
 * Everything above [ask] is pure, so the rules are tested with a fake client and no picture ever leaves a test.
 */
class VisionLocator(
    /**
     * Asks the vision model: [prompt] plus [image] (PNG bytes, already cropped when confirming), returns its text.
     *
     * Throwing is expected: a provider that cannot see, a timeout, a cancelled run. The caller sees a
     * [Result.Unavailable] with the reason, never an exception escaping into the loop.
     */
    private val ask: (prompt: String, image: ByteArray) -> String,
    /**
     * Crops the picture to [box], with a little margin, draws the red frame on the crop and scales it up.
     *
     * M06a: the second look uploads only this region, never the whole screen again. Null means the crop could not
     * be produced, which is [Reason.UNAVAILABLE] rather than a confirmation.
     */
    private val confirm: (image: ByteArray, box: Box) -> ByteArray?,
    /** The screen's pixel size, to keep boxes inside it. */
    private val size: () -> Pair<Int, Int>,
    /** Checked before each call: a stop between the look and the confirmation must spend no second request. */
    private val cancel: () -> Boolean = { false },
) {

    /** A box in the screen's own pixels. */
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
    }

    sealed interface Result {
        /**
         * A point to tap, in **original screen pixels**.
         *
         * [unverified] means only the look agreed and nothing could corroborate it — the tree was unusable, so there
         * was nothing to check the name against. The caller should tap and then judge the effect; a mark made this
         * way is the one case where "did it work" is the only check there is.
         */
        data class Found(val x: Int, val y: Int, val box: Box, val confirmed: Boolean, val unverified: Boolean) : Result

        /** Nothing to tap, and why — in the caller's own words rather than a sentence for the owner. */
        data class NotFound(val reason: Reason) : Result

        /** The picture could not be asked about. */
        data class Unavailable(val reason: Reason) : Result
    }

    /** Why there is nothing to tap. Reported through the loop's existing handback vocabulary. */
    enum class Reason {
        /** The model's answer had no box in it. */
        NO_BOX,

        /** A box came back, but it is not on the screen. */
        BOX_OUTSIDE,

        /** What the model read out disagrees with what was asked for. */
        NAME_MISMATCH,

        /** The second look did not confirm it. */
        NOT_CONFIRMED,

        /** The run was stopped between the look and the confirmation. */
        CANCELLED,

        /** The provider could not be asked (cannot see, unreachable, cancelled). */
        UNAVAILABLE,
    }

    /**
     * Looks for [target] on [image].
     *
     * [expectedLabel] is what the element should read, when the caller knows. A mismatch is a refusal, not a warning:
     * tapping the element the model *meant* when the owner asked for a different one is the mistake this check exists
     * to catch.
     */
    fun locate(image: ByteArray, target: String, expectedLabel: String? = null): Result {
        if (cancel()) return Result.Unavailable(Reason.CANCELLED)
        val first = try {
            ask(locatePrompt(target, expectedLabel), image)
        } catch (t: kotlinx.coroutines.CancellationException) {
            throw t
        } catch (t: Throwable) {
            return Result.Unavailable(Reason.UNAVAILABLE)
        }
        val parsed = VisionAnswer.parse(first, size())
            ?: return Result.NotFound(Reason.NO_BOX)
        val box = parsed.box
        if (box.width <= 0 || box.height <= 0) return Result.NotFound(Reason.BOX_OUTSIDE)

        // The name check, when the model read one out and the caller knows what it should be.
        val seen = parsed.seen
        if (expectedLabel != null && seen != null && !agrees(seen, expectedLabel)) {
            return Result.NotFound(Reason.NAME_MISMATCH)
        }

        // The confirmation pass: framed, cropped, zoomed, asked a yes/no. The crop carries the frame drawn on the
        // original into the close-up; the uploaded bytes are that region only, not the whole screen again.
        if (cancel()) return Result.Unavailable(Reason.CANCELLED)
        val confirmed = try {
            val framed = confirm(image, box) ?: return Result.Unavailable(Reason.UNAVAILABLE)
            val answer = ask(confirmPrompt(target), framed)
            VisionAnswer.isYes(answer)
        } catch (t: kotlinx.coroutines.CancellationException) {
            throw t
        } catch (t: Throwable) {
            // A failed confirmation is not a failed location, but it is also not a confirmation. Mika treats this as
            // unavailable; here it is the same word, because the caller's next step is the same either way.
            return Result.Unavailable(Reason.UNAVAILABLE)
        }
        if (!confirmed) return Result.NotFound(Reason.NOT_CONFIRMED)

        // The point is the **original** box's centre: the zoom was for looking, not for measuring.
        return Result.Found(
            x = box.centerX,
            y = box.centerY,
            box = box,
            confirmed = true,
            // Nothing on this screen could corroborate the mark when the caller had no expected label — that is the
            // "tree unusable" case, and it is exactly when the effect of the tap is the only check available.
            unverified = expectedLabel == null,
        )
    }

    /** Whether what the model read agrees with what was asked for, ignoring case and spacing. */
    private fun agrees(seen: String, expected: String): Boolean {
        fun key(s: String) = s.filterNot { it.isWhitespace() }.lowercase()
        val a = key(seen)
        val b = key(expected)
        if (a.isEmpty() || b.isEmpty()) return true
        return a.contains(b) || b.contains(a)
    }

    private fun locatePrompt(target: String, expectedLabel: String?): String = buildString {
        append("Look at this screenshot and find: ").append(target).append('.')
        if (expectedLabel != null) append(" Its label reads \"").append(expectedLabel).append("\".")
        append(" Reply with one JSON object: {\"bbox\":[left,top,right,bottom],\"seen\":\"the element's text\"} ")
        append("using the screenshot's own pixel coordinates. If it is not there, reply {\"notFound\":true}.")
    }

    private fun confirmPrompt(target: String): String =
        "The red frame marks something on this screenshot. Is it $target? Reply Yes or No."
}
