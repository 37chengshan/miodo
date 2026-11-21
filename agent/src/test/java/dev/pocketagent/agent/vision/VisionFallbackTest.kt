package dev.pocketagent.agent.vision

import dev.pocketagent.agent.display.DisplayPlanningView
import dev.pocketagent.agent.display.OcrLineView
import dev.pocketagent.contracts.FrameSample
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.llm.LlmError
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1e: the whole picture decision, with a fake provider — no screen ever leaves this test.
 *
 * The questions, in the order the feature asks them:
 *
 *  - **may this picture leave the phone at all?** A sensitive page, a blocked app or a flat (FLAG_SECURE)
 *    capture is never sent, even when it is the only channel that could answer;
 *  - **is it worth sending?** Words the OCR already found are not worth a screenshot, and a tree page is not
 *    sent at all;
 *  - **did the answer survive validation?** A box whose label disagrees, a second look that says no, or a box
 *    off the screen never becomes a tap.
 */
class VisionFallbackTest {

    private val screen = 1080 to 2400
    private val display = 7

    /** Records every question the vision provider was asked, and answers them in script order. */
    private class FakeProvider(private vararg val answers: String) {
        val prompts = mutableListOf<String>()
        val imageSizes = mutableListOf<Int>()
        private var at = 0

        val ask: (String, ByteArray) -> String = { prompt, image ->
            prompts += prompt
            imageSizes += image.size
            answers[at.coerceAtMost(answers.lastIndex)].also { at++ }
        }
    }

    private fun view(lines: List<OcrLineView> = listOf(OcrLineView("设置", 300, 500))): DisplayPlanningView =
        DisplayPlanningView.fromText(
            stamp = ObservationStamp(
                taskId = "task",
                epoch = 1,
                displayId = display,
                incarnation = "lease",
                generation = 11,
                contentVersion = 11,
            ),
            packageName = "com.android.settings",
            windowId = 77,
            windowType = WindowType.APPLICATION,
            displayId = display,
            lines = lines,
        )

    private fun frame(shareable: Boolean = true, reason: String? = null) = FrameSample(
        png = ByteArray(4) { it.toByte() },
        width = screen.first,
        height = screen.second,
        shareable = shareable,
        reason = reason?.let { FrameSample.FrameRefusal(it) },
    )

    private fun fallback(
        provider: FakeProvider,
        shot: FrameSample? = frame(),
        enabled: Boolean = true,
        resolve: () -> VisionRuntime.Resolution = {
            VisionRuntime.Resolution.Ready("fake/vision-model", provider.ask)
        },
        frameOp: (ByteArray, VisionLocator.Box) -> ByteArray = { image, _ -> image },
        zoomOp: (ByteArray, VisionLocator.Box) -> ByteArray = { image, _ -> image },
    ) = VisionFallback(
        sample = { shot },
        enabled = { enabled },
        resolve = resolve,
        frame = frameOp,
        zoom = zoomOp,
        size = { screen },
        log = { },
    )

    // ---------------------------------------------------------------- when a picture may be sent

    @Test
    fun `words the ocr already found are not worth a picture`() {
        runBlocking {
            val fake = FakeProvider("""{"bbox":[100,200,300,400]}""", "Yes")
            val outcome = fallback(fake).locate(
                view(listOf(OcrLineView("Internet", 200, 300), OcrLineView("Wi-Fi", 200, 400))),
                wanted = "Internet",
            )
            assertEquals(
                VisionFallback.Outcome.Skipped(VisionGate.Reason.OCR_SUFFICIENT),
                outcome,
            )
            assertTrue("nothing may be asked when the words answered", fake.prompts.isEmpty())
        }
    }

    @Test
    fun `a target the text missed is looked for and its point is the original box centre`() {
        runBlocking {
            val fake = FakeProvider("""{"bbox":[100,200,300,400]}""", "Yes")
            val found = fallback(fake).locate(view(), wanted = "蓝色开关") as VisionFallback.Outcome.Found
            assertEquals("the original box's centre, not the crop's", 200, found.x)
            assertEquals(300, found.y)
            assertTrue(found.confirmed)
            assertTrue("no expected label could corroborate it", found.unverified)
            assertEquals("two looks: find, then confirm", 2, fake.prompts.size)
        }
    }

    @Test
    fun `the confirmation pass sees the framed crop, never the whole screen`() {
        runBlocking {
            var framedInput: ByteArray? = null
            var framedBox: VisionLocator.Box? = null
            val fake = FakeProvider("""{"bbox":[100,200,300,400]}""", "Yes")
            val crop = ByteArray(9) { 7 }
            val outcome = fallback(
                fake,
                frameOp = { image, box ->
                    framedInput = image
                    framedBox = box
                    image
                },
                // A marker so the second request's pixels prove which image was sent.
                zoomOp = { _, _ -> crop },
            ).locate(view(), wanted = "发送", expectedLabel = "发送") as VisionFallback.Outcome.Found
            assertEquals("the frame is drawn on the original", 4, framedInput?.size)
            assertEquals(100, framedBox?.left)
            assertEquals(
                "the confirm pass asked about the crop the zoom produced",
                listOf(4, 9),
                fake.imageSizes,
            )
            assertEquals(200, outcome.x)
        }
    }

    @Test
    fun `a text-only provider is never asked`() {
        runBlocking {
            val fake = FakeProvider("""{"bbox":[100,200,300,400]}""", "Yes")
            val outcome = fallback(
                fake,
                resolve = { VisionRuntime.Resolution.None(VisionProviders.Unavailable.NO_VISION_PROVIDER) },
            ).locate(view(), wanted = "蓝色开关")
            assertEquals(
                VisionFallback.Outcome.NotConfigured(VisionProviders.Unavailable.NO_VISION_PROVIDER),
                outcome,
            )
            assertTrue(fake.prompts.isEmpty())
        }
    }

    @Test
    fun `the owners switch off sends nothing, even on a protected page`() {
        runBlocking {
            val fake = FakeProvider("""{"bbox":[100,200,300,400]}""", "Yes")
            val outcome = fallback(fake, shot = frame(shareable = false, reason = "sensitive_field"), enabled = false)
                .locate(view(), wanted = "密码")
            assertEquals(VisionFallback.Outcome.Skipped(VisionGate.Reason.DISABLED), outcome)
            assertTrue(fake.prompts.isEmpty())
        }
    }

    @Test
    fun `a tree page is not photographed`() {
        runBlocking {
            val fake = FakeProvider("""{"bbox":[100,200,300,400]}""", "Yes")
            val outcome = fallback(fake).locate(view(lines = emptyList()), wanted = "按钮")
            assertEquals(VisionFallback.Outcome.Skipped(VisionGate.Reason.TREE_SUFFICIENT), outcome)
            assertTrue(fake.prompts.isEmpty())
        }
    }

    @Test
    fun `no captured frame means nobody is asked`() {
        runBlocking {
            val fake = FakeProvider("""{"bbox":[100,200,300,400]}""", "Yes")
            val outcome = fallback(fake, shot = null).locate(view(), wanted = "蓝色开关")
            assertEquals(VisionFallback.Outcome.NoPicture("no_capture"), outcome)
            assertTrue(fake.prompts.isEmpty())
        }
    }

    // ---------------------------------------------------------------- sensitive pages

    @Test
    fun `a password pages frame is never sent`() {
        runBlocking {
            val fake = FakeProvider("""{"bbox":[100,200,300,400]}""", "Yes")
            var resolveCalls = 0
            val outcome = fallback(
                fake,
                shot = frame(shareable = false, reason = "sensitive_field"),
                resolve = {
                    resolveCalls++
                    VisionRuntime.Resolution.None(VisionProviders.Unavailable.NO_KEY)
                },
            ).locate(view(), wanted = "登录")
            assertEquals(VisionFallback.Outcome.Skipped(VisionGate.Reason.PROTECTED), outcome)
            assertEquals("the provider was not even selected", 0, resolveCalls)
            assertTrue(fake.prompts.isEmpty())
        }
    }

    @Test
    fun `a blocked apps frame is never sent`() {
        runBlocking {
            val fake = FakeProvider("""{"bbox":[100,200,300,400]}""", "Yes")
            val outcome = fallback(fake, shot = frame(shareable = false, reason = "blocked_app"))
                .locate(view(), wanted = "余额")
            assertEquals(VisionFallback.Outcome.Skipped(VisionGate.Reason.PROTECTED), outcome)
            assertTrue(fake.prompts.isEmpty())
        }
    }

    @Test
    fun `a flat flag_secure capture is never sent`() {
        runBlocking {
            val fake = FakeProvider("""{"bbox":[100,200,300,400]}""", "Yes")
            val outcome = fallback(fake, shot = frame(shareable = false, reason = "secure_capture"))
                .locate(view(), wanted = "验证码")
            assertEquals(VisionFallback.Outcome.Skipped(VisionGate.Reason.PROTECTED), outcome)
            assertTrue(fake.prompts.isEmpty())
        }
    }

    // ---------------------------------------------------------------- the box is not trusted

    @Test
    fun `a label that disagrees with the request refuses the box`() {
        runBlocking {
            val fake = FakeProvider("""{"bbox":[100,200,300,400],"seen":"删除"}""", "Yes")
            val outcome = fallback(fake).locate(view(), wanted = "发送", expectedLabel = "发送")
            assertEquals(VisionFallback.Outcome.NotFound(VisionLocator.Reason.NAME_MISMATCH), outcome)
            assertEquals("the mismatch stops before the second look", 1, fake.prompts.size)
        }
    }

    @Test
    fun `a second look that says no never becomes a tap point`() {
        runBlocking {
            val fake = FakeProvider("""{"bbox":[100,200,300,400]}""", "No")
            val outcome = fallback(fake).locate(view(), wanted = "发送")
            assertEquals(VisionFallback.Outcome.NotFound(VisionLocator.Reason.NOT_CONFIRMED), outcome)
        }
    }

    @Test
    fun `a box off the screen is refused rather than clamped`() {
        runBlocking {
            val fake = FakeProvider("""{"bbox":[100,200,3000,400]}""", "Yes")
            val outcome = fallback(fake).locate(view(), wanted = "发送")
            assertEquals(VisionFallback.Outcome.NotFound(VisionLocator.Reason.NO_BOX), outcome)
        }
    }

    @Test
    fun `a provider failure is an unavailable answer, not an exception`() {
        runBlocking {
            val broken = VisionFallback(
                sample = { frame() },
                enabled = { true },
                resolve = {
                    VisionRuntime.Resolution.Ready("fake/vision-model") { _, _ ->
                        throw LlmError.Timeout()
                    }
                },
                frame = { image, _ -> image },
                zoom = { image, _ -> image },
                size = { screen },
                log = { },
            )
            val outcome = broken.locate(view(), wanted = "发送")
            assertEquals(VisionFallback.Outcome.Unavailable("unavailable"), outcome)
        }
    }

    @Test
    fun `a confirmed box with nothing to check it against is flagged unverified`() {
        runBlocking {
            val fake = FakeProvider("""{"bbox":[100,200,300,400],"seen":"发送"}""", "Yes")
            val found = fallback(fake).locate(view(), wanted = "发送给妈妈", expectedLabel = null)
                as VisionFallback.Outcome.Found
            assertTrue(found.confirmed)
            assertTrue("no label was given, so nothing corroborated it", found.unverified)
        }
    }

    @Test
    fun `a confirmed box whose label agrees is not flagged unverified`() {
        runBlocking {
            val fake = FakeProvider("""{"bbox":[100,200,300,400],"seen":"发送给妈妈"}""", "Yes")
            val found = fallback(fake).locate(view(), wanted = "发送", expectedLabel = "发送给妈妈")
                as VisionFallback.Outcome.Found
            assertTrue(found.confirmed)
            assertTrue("the label agreed, so this is corroborated", !found.unverified)
        }
    }
}
