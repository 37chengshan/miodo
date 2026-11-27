package dev.pocketagent.appui.ui

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlusMenuAttachmentTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun outgoingTextIsBoundedAndDimensionsNeverUpscale() = runBlocking {
        val input = files.newFile("large.txt").apply { writeText("x".repeat(70 * 1024)) }
        val selected = Attachment(Uri.fromFile(input), Attachment.Kind.Text, input.name, null)
        val outgoing = requireNotNull(prepareOutgoingAttachments(ApplicationProvider.getApplicationContext(), listOf(selected)))
        assertEquals(input.name, outgoing.single().name)
        assertEquals(64 * 1024, outgoing.single().bytes.size)
        assertTrue(outgoing.single().bytes.all { it == 'x'.code.toByte() })
        assertEquals(1600 to 800, attachmentDimensions(3200, 1600))
        assertEquals(800 to 1600, attachmentDimensions(1600, 3200))
        assertEquals(240 to 400, attachmentDimensions(240, 400))
    }
}
