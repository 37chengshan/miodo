package dev.pocketagent.appui

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SharedInTest {
    private fun send(text: String? = null, subject: String? = null) = Intent(Intent.ACTION_SEND).setType("text/plain").apply {
        text?.let { putExtra(Intent.EXTRA_TEXT, it) }; subject?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
    }

    @Test fun sharedTextIsTaken() = assertEquals("https://example.com/a", SharedIn.textOf(send(" https://example.com/a ")))
    @Test fun aSubjectTheTextLacksGoesFirst() = assertEquals("Dinner\nhttps://x.y", SharedIn.textOf(send("https://x.y", "Dinner")))
    @Test fun aSubjectAlreadyInTheTextIsNotRepeated() = assertEquals("Dinner at 7", SharedIn.textOf(send("Dinner at 7", "Dinner")))
    @Test fun otherActionsAndEmptySharesAreIgnored() {
        assertNull(SharedIn.textOf(Intent(Intent.ACTION_MAIN)))
        assertNull(SharedIn.textOf(send("   ")))
        assertNull(SharedIn.textOf(null))
    }
    @Test fun aHugeShareIsCut() = assertEquals(SharedIn.MAX, SharedIn.textOf(send("a".repeat(10_000)))!!.length)
    @Test fun sharedTextReplacesStaleDraft() {
        assertEquals("link", SharedIn.merge("  ", "link"))
        assertEquals("link", SharedIn.merge("send this to Mom ", "link"))
        assertEquals("send this to Mom ", SharedIn.merge("send this to Mom ", "   "))
    }
}
