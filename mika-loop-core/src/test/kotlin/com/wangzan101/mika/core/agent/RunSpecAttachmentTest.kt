package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.run.RunInbox
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.run.RunSpec
import com.wangzan101.mika.core.testing.answerReply
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C4: the host's attachment parts are part of the first user message, after the owner's words.
 *
 * This is the seam the session wires ([RunSpec.attachmentParts]); the adapter's own rules (text decode, OCR for a
 * non-vision model, PDF bounds and typed failures) are pinned in `MikaAttachmentsTest`/`MikaPdfTextExtractorTest`.
 * What matters here is that a part built off the screen never becomes a separate system/notice message, and that it
 * keeps the user author, so the compressor cannot treat it as a Mika note and drop it.
 */
class RunSpecAttachmentTest {

    @Test
    fun theFirstUserMessageCarriesTheAttachmentTextAfterTheTask() = runTest {
        val model = FakeModel(answerReply("好的"))
        AgentLoop(model, toolDispatcher(FakeScreen()), "BASE").run(
            RunSpec(
                id = RunId("r1"),
                goal = "读一下这个附件",
                threadId = "t1",
                attachmentParts = listOf(Part.Text("Attachment notes.txt (text):\n你好")),
            ),
            RunInbox(),
        )
        val first = model.requests.first().first { it.role == Role.User && it.author == Author.User }
        assertTrue("the owner's sentence comes first", first.parts.first() is Part.Text)
        assertTrue(
            "the attachment text follows it in the same message",
            first.parts.drop(1).any { it is Part.Text && it.text.contains("notes.txt") },
        )
    }

    @Test
    fun anImageForAVisionModelStaysAnImagePart() = runTest {
        val model = FakeModel(answerReply("看到了"))
        AgentLoop(model, toolDispatcher(FakeScreen()), "BASE").run(
            RunSpec(
                id = RunId("r2"),
                goal = "这张图是什么",
                threadId = "t2",
                attachmentParts = listOf(Part.Image(pngBase64 = "iVBORw0KGgo=", mime = "image/png")),
            ),
            RunInbox(),
        )
        val first = model.requests.first().first { it.role == Role.User && it.author == Author.User }
        assertTrue("the picture is the user's own part", first.parts.any { it is Part.Image })
    }
}
