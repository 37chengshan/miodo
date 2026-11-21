package dev.pocketagent.agent

import dev.pocketagent.agent.vision.VisionAnswer
import dev.pocketagent.agent.vision.VisionLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1e: looking at a picture to find something, and not trusting the first answer.
 *
 * Every rule here is about a box being *not* trustworthy on the first look: a model that marks the wrong element
 * usually marks a plausible one, so the checks are what turn "it answered" into "it found it".
 */
class VisionLocatorTest {

    private val screen = 1080 to 2400

    /** A fake that answers in order, recording what it was asked. */
    private class FakeVision(private vararg val answers: String) {
        val prompts = mutableListOf<String>()
        val images = mutableListOf<Int>()
        private var at = 0
        fun ask(prompt: String, image: ByteArray): String {
            prompts += prompt
            images += image.size
            return answers[at.coerceAtMost(answers.size - 1)].also { at++ }
        }
    }

    private fun locator(
        answers: List<String> = listOf("""{"bbox":[100,200,300,400],"seen":"发送"}""", "Yes"),
        size: Pair<Int, Int> = screen,
    ): Pair<VisionLocator, FakeVision> {
        val fake = FakeVision(*answers.toTypedArray())
        val v = VisionLocator(
            ask = fake::ask,
            zoom = { image, box -> image },
            frame = { image, box -> image },
            size = { size },
        )
        return v to fake
    }

    @Test
    fun aConfirmedBoxYieldsItsCentreInPixels() {
        val (v, _) = locator()
        val found = v.locate(ByteArray(10), "发送", expectedLabel = "发送") as VisionLocator.Result.Found
        // The **original** box's centre: the zoom pass is for looking, never for measuring.
        assertEquals(200, found.x)
        assertEquals(300, found.y)
        assertTrue(found.confirmed)
        assertTrue("a label was checked, so this is corroborated", !found.unverified)
    }

    @Test
    fun theConfirmationPassLooksAtTheZoomedFramedCrop() {
        // Two questions, in this order: find it, then look again with a frame on it.
        val (v, fake) = locator()
        v.locate(ByteArray(10), "发送", expectedLabel = "发送")
        assertEquals(2, fake.prompts.size)
        assertTrue(fake.prompts[0].contains("find"))
        assertTrue(fake.prompts[1].contains("red frame"))
    }

    @Test
    fun theFrameIsDrawnOnTheOriginalAndTheZoomCropsThat() {
        // The frame's coordinates are the picture's own; a crop is the one image they no longer describe. So the
        // frame must be applied first, and the zoom must receive its output — not the other way round.
        val fake = FakeVision("""{"bbox":[100,200,300,400]}""", "Yes")
        var framedInput = 0
        var zoomInput = 0
        val v = VisionLocator(
            ask = fake::ask,
            frame = { image, _ ->
                framedInput = image.size
                // A byte the original does not have: proof that the zoom was given the framed image, not the raw one.
                image + byteArrayOf(0x7F)
            },
            zoom = { image, _ ->
                zoomInput = image.size
                image
            },
            size = { screen },
        )
        v.locate(ByteArray(3) { 1 }, "发送")
        assertEquals("the frame was drawn on the original", 3, framedInput)
        assertEquals("the zoom cropped the framed picture", 4, zoomInput)
    }

    @Test
    fun aSecondLookThatSaysNoIsNotAFound() {
        val (v, _) = locator(listOf("""{"bbox":[100,200,300,400]}""", "No"))
        assertEquals(VisionLocator.Result.NotFound(VisionLocator.Reason.NOT_CONFIRMED), v.locate(ByteArray(1), "发送"))
    }

    @Test
    fun aNameThatDisagreesIsRefusedRatherThanTapped() {
        // The model marked something plausible and read it out. Tapping the element it *meant* when the owner asked
        // for a different one is exactly the mistake the name check exists to catch.
        val (v, _) = locator(listOf("""{"bbox":[100,200,300,400],"seen":"删除"}""", "Yes"))
        assertEquals(
            VisionLocator.Result.NotFound(VisionLocator.Reason.NAME_MISMATCH),
            v.locate(ByteArray(1), "发送", expectedLabel = "发送"),
        )
    }

    @Test
    fun aMarkWithNothingToCheckItAgainstIsFlaggedUnverified() {
        // The tree was unusable, so there was no expected label. The tap still goes — and its *effect* is the only
        // check available, which is what the flag tells the caller.
        val (v, _) = locator(listOf("""{"bbox":[100,200,300,400]}""", "Yes"))
        val found = v.locate(ByteArray(1), "那个按钮", expectedLabel = null) as VisionLocator.Result.Found
        assertTrue("nothing could corroborate this", found.unverified)
    }

    @Test
    fun anAnswerWithNoBoxIsNotFound() {
        val (v, _) = locator(listOf("""{"notFound":true}""", "Yes"))
        assertEquals(VisionLocator.Result.NotFound(VisionLocator.Reason.NO_BOX), v.locate(ByteArray(1), "发送"))
    }

    @Test
    fun aProviderThatCannotBeAskedIsUnavailableNotACrash() {
        val v = VisionLocator(
            ask = { _, _ -> throw dev.pocketagent.llm.LlmError.Http(400, "no image support", 1) },
            zoom = { i, _ -> i },
            frame = { i, _ -> i },
            size = { screen },
        )
        assertEquals(
            VisionLocator.Result.Unavailable(VisionLocator.Reason.UNAVAILABLE),
            v.locate(ByteArray(1), "发送"),
        )
    }

    @Test
    fun aFailedConfirmationIsUnavailableRatherThanAFailedLocate() {
        // The caller's next step is the same either way, and "the provider broke" is not "it is not there".
        var calls = 0
        val v = VisionLocator(
            ask = { _, _ ->
                calls++
                if (calls == 1) """{"bbox":[10,20,300,400]}""" else throw IllegalStateException("timeout")
            },
            zoom = { i, _ -> i },
            frame = { i, _ -> i },
            size = { screen },
        )
        assertEquals(
            VisionLocator.Result.Unavailable(VisionLocator.Reason.UNAVAILABLE),
            v.locate(ByteArray(1), "发送"),
        )
    }

    // ---------------------------------------------------------------- the parser

    @Test
    fun pixelsAreReadAsPixelsByDefault() {
        val parsed = VisionAnswer.parse("""{"bbox":[500,900,700,1100]}""", screen)!!
        assertEquals(500, parsed.box.left)
        assertEquals(1100, parsed.box.bottom)
    }

    @Test
    fun aNormalisedBoxIsScaledToTheScreenWhenTheProviderSaysSo() {
        // Some models answer in 0–999. The convention is the caller's to state: the numbers alone cannot tell
        // [100,200,300,400] apart from a pixel box, and guessing shifted a real tap.
        val parsed = VisionAnswer.parse(
            """{"bbox":[0,0,999,999]}""",
            screen,
            VisionAnswer.PixelConvention.Normalised,
        )!!
        assertEquals(0, parsed.box.left)
        assertEquals(1079, parsed.box.right)
        assertEquals(2399, parsed.box.bottom)
    }

    @Test
    fun aBoxOutsideTheScreenIsRefusedRatherThanClamped() {
        // Clamping turns "the model looked at another picture" into "a plausible point on this one", which looks
        // exactly like a successful locate.
        assertNull(VisionAnswer.parse("""{"bbox":[100,200,3000,400]}""", screen))
        assertNull(VisionAnswer.parse("""{"bbox":[-10,200,300,400]}""", screen))
    }

    @Test
    fun anDegenerateBoxIsRefused() {
        assertNull(VisionAnswer.parse("""{"bbox":[100,200,100,400]}""", screen))
    }

    @Test
    fun anExplicitNotFoundIsAParseResultOfNothing() {
        assertNull(VisionAnswer.parse("""{"notFound":true}""", screen))
    }

    @Test
    fun theSeenTextIsReadOut() {
        val parsed = VisionAnswer.parse("""{"bbox":[10,20,300,400],"seen":"发送给妈妈"}""", screen)!!
        assertEquals("发送给妈妈", parsed.seen)
        assertNotNull(parsed)
    }

    @Test
    fun affordabilityIsRecognisedInBothLanguages() {
        assertTrue(VisionAnswer.isYes("Yes"))
        assertTrue(VisionAnswer.isYes("yes, that is it"))
        assertTrue(VisionAnswer.isYes("是"))
        assertTrue(!VisionAnswer.isYes("No"))
        assertTrue(!VisionAnswer.isYes("不是"))
        assertTrue(!VisionAnswer.isYes(""))
    }
}
