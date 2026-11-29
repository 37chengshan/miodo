package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * D6/C3: the browser open's pure half — the URL the lease shell may receive, the one quoted argument it travels in,
 * and what `am` says when nobody will show the page. The device half (launch on the task display and the front
 * proof) is the session's and needs a phone; this is the part that could inject a command, so it is pinned here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TaskDisplayBrowserTest {

    @Test
    fun onlyPlainHttpOrHttpsUrlsAreAccepted() {
        assertEquals("https://example.test/a?b=c", TaskDisplayBrowser.url(" https://example.test/a?b=c "))
        assertEquals("http://example.test", TaskDisplayBrowser.url("http://example.test"))
        assertNull("a scheme that is not a web page", TaskDisplayBrowser.url("javascript:alert(1)"))
        assertNull("an intent", TaskDisplayBrowser.url("intent://example.test#Intent;end"))
        assertNull("a data page", TaskDisplayBrowser.url("data:text/html,hi"))
        assertNull("no host", TaskDisplayBrowser.url("https:///path"))
    }

    @Test
    fun aUrlThatCouldSplitTheShellArgumentIsRefused() {
        assertNull("a single quote would end the quoting", TaskDisplayBrowser.url("https://example.test/a'b"))
        assertNull("a backslash is never part of a URL here", TaskDisplayBrowser.url("https://example.test/a\\b"))
        assertNull("a space would become another argument", TaskDisplayBrowser.url("https://example.test/a b"))
        assertNull("a newline", TaskDisplayBrowser.url("https://example.test/a\nb"))
        assertNull("a NUL", TaskDisplayBrowser.url("https://example.test/a\u0000b"))
        assertNull("too long", TaskDisplayBrowser.url("https://example.test/" + "a".repeat(3000)))
    }

    @Test
    fun theCommandIsOneQuotedDataArgumentWithAPinnedPackage() {
        assertEquals(
            "am start --display 3 -a android.intent.action.VIEW -d 'https://example.test/a?b=c' -p com.android.chrome",
            TaskDisplayBrowser.command(3, "https://example.test/a?b=c", "com.android.chrome"),
        )
        assertEquals("path characters are dropped", "com.examplebrowser", TaskDisplayBrowser.safePackage("com.example/browser"))
    }

    @Test
    fun refusalsAreReadFromWhatAmPrinted() {
        assertTrue("no shell is no launch", TaskDisplayBrowser.refused(null))
        assertTrue(TaskDisplayBrowser.refused("Error: Activity not started, unable to resolve Intent"))
        assertTrue(TaskDisplayBrowser.refused("Exception occurred while executing"))
        assertTrue(TaskDisplayBrowser.refused("Permission Denial: starting Intent"))
        assertFalse(TaskDisplayBrowser.refused("Starting: Intent { act=android.intent.action.VIEW dat=https://example.test }"))
    }
}
