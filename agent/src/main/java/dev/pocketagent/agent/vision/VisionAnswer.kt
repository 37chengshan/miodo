package dev.pocketagent.agent.vision

/**
 * Reads a vision model's answer into a box, defensively.
 *
 * Model output is text, and a text box is a thing to be parsed rather than trusted. Three rules, each because the
 * alternative is a tap somewhere unexpected:
 *
 *  - **a box outside the screen is refused, not clamped into it.** Clamping turns "the model looked at a different
 *    picture" into "a plausible point on this one", which is the worst possible outcome — it looks like a successful
 *    locate;
 *  - **an explicitly empty answer is "not found", not a parse failure**, because "it is not on this screen" is a
 *    legitimate and common answer that the caller should report as such;
 *  - **two coordinate conventions are accepted** (pixels, and the 0–999 normalised form some models emit) and told
 *    apart by range, because a 0–999 answer read as pixels would put the tap in the top-left corner.
 */
object VisionAnswer {

    /**
     * A parsed answer.
     *
     * [seen] is what the model read off the element, when it said — used to check the box is the right thing.
     */
    data class Parsed(val box: VisionLocator.Box, val seen: String?)

    private val BOX = Regex(
        """"?bbox(?:_2d)?"?\s*:\s*\[\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*]""",
    )
    private val SEEN = Regex(""""seen"?\s*:\s*"((?:[^"\\]|\\.)*)"""")
    private val NOT_FOUND = Regex(""""notFound"?\s*:\s*true""", RegexOption.IGNORE_CASE)
    private val YES = Regex("""^\s*(yes|true|是|对)\b""", RegexOption.IGNORE_CASE) // i18n-allow: matched model vocabulary, not UI copy

    /**
     * The box in [answer], clamped to nothing and refused when out of range, or null when there is no box.
     *
     * [screen] is the display's pixel size.
     */
    fun parse(
        answer: String,
        screen: Pair<Int, Int>,
        /** Which convention the model answers in. Defaults to pixels: see [PixelConvention]. */
        convention: PixelConvention = PixelConvention.Pixels,
    ): Parsed? {
        val (w, h) = screen
        if (w <= 0 || h <= 0) return null
        if (NOT_FOUND.containsMatchIn(answer)) return null
        val m = BOX.find(answer) ?: return null
        val raw = (1..4).map { m.groupValues[it].toDoubleOrNull() ?: return null }
        // The caller's convention decides; the numbers cannot. A model asked in pixels is read as pixels.
        val normalised = convention == PixelConvention.Normalised && raw.all { it >= 0 && it <= 999 }
        val box = if (normalised) {
            VisionLocator.Box(
                left = (raw[0] / 999.0 * (w - 1)).toInt(),
                top = (raw[1] / 999.0 * (h - 1)).toInt(),
                right = (raw[2] / 999.0 * (w - 1)).toInt(),
                bottom = (raw[3] / 999.0 * (h - 1)).toInt(),
            )
        } else {
            VisionLocator.Box(raw[0].toInt(), raw[1].toInt(), raw[2].toInt(), raw[3].toInt())
        }
        // Out of the screen at all: refuse rather than clamp (see the header).
        if (box.left < 0 || box.top < 0 || box.right >= w || box.bottom >= h) return null
        if (box.width <= 0 || box.height <= 0) return null
        return Parsed(box, SEEN.find(answer)?.groupValues?.get(1)?.replace("\\\"", "\""))
    }

    /**
     * Whether a box that fits 0–999 is normalised rather than pixel.
     *
     * **This cannot be decided from the numbers alone**, and pretending otherwise is how a tap ends up a screen
     * away: `[100,200,300,400]` is a perfectly ordinary pixel box on a 1080×2400 screen *and* a perfectly ordinary
     * normalised one. Guessing by size was my first attempt and it shifted a real tap.
     *
     * So the caller states the convention. [PixelConvention] is the default because every model this app is
     * configured for is asked in pixels by [VisionLocator]'s own prompt, and a model that answers in the form it was
     * asked in is the common case; a provider known to answer normalised passes the other one.
     */
    enum class PixelConvention { Pixels, Normalised }

    /** Whether a confirmation answer is affirmative. */
    fun isYes(answer: String): Boolean = YES.containsMatchIn(answer.trim())
}
