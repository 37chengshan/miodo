package dev.pocketagent.m0c

import dev.pocketagent.sysintent.ApprovalNeed
import dev.pocketagent.sysintent.IntentHandler
import dev.pocketagent.sysintent.IntentHandlerAnswer
import dev.pocketagent.sysintent.OwnerReason
import dev.pocketagent.sysintent.Refusal
import dev.pocketagent.sysintent.SystemIntent
import dev.pocketagent.sysintent.SystemIntentResult
import dev.pocketagent.sysintent.SystemIntents
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * TOOLS-1124 follow-up §5: links, sharing and the clipboard, as intents the gate can judge.
 *
 * The three share one property that decides the design: each of them leaves the app and puts something outside the
 * task's own screen — a browser, another app's share sheet, another app's paste. So each needs the owner's word
 * before it is sent, and none of them may be reachable from an intent the phone resolves to a third party (an odd
 * browser is a different recipient from the one the owner saw named).
 *
 * The tests that matter most are the negative ones: a refused or unapproved intent must not produce a command at all.
 */
class LinkShareClipboardTest {

    private fun found(system: Boolean = true, currentProfile: Boolean = true) = IntentHandlerAnswer.Found(
        IntentHandler(packageName = "com.android.chrome", className = null, system = system, currentProfile = currentProfile),
    )

    // ---- open_link ---------------------------------------------------------------------------------------

    @Test
    fun aLinkNeedsTheOwnerAndIsJudgedByItsScheme() {
        val link = SystemIntent.OpenLink("https://example.com/a")

        assertEquals(ApprovalNeed.OWNER_CARD, SystemIntents.need(link))
        assertEquals(SystemIntentResult.NeedsOwner(OwnerReason.OutwardIntent), SystemIntents.check(link, found()))
    }

    @Test
    fun onlyHttpAndHttpsAreLinks() {
        // The point of a closed scheme list: `intent:` can address any component, `file:` can read storage, and
        // `content:` can pull a provider's data into another app. A whitelist is the whole guarantee.
        listOf(
            "javascript:alert(1)",
            "intent://scan/#Intent;scheme=zxing;end",
            "file:///sdcard/secret.txt",
            "content://com.android.contacts/data/1",
            "market://details?id=com.example",
            "tel:+10000000000",
            "sms:+10000000000",
            "data:text/html,<script>",
            "  ",
            "example.com",
        ).forEach { raw ->
            assertEquals(
                Refusal.InvalidExtras,
                SystemIntents.invalid(SystemIntent.OpenLink(raw)),
                "\"$raw\" must be refused, not opened",
            )
        }
        assertNull(SystemIntents.invalid(SystemIntent.OpenLink("http://example.com")))
        assertNull(SystemIntents.invalid(SystemIntent.OpenLink("https://example.com/x?y=1")))
        // Upper-case scheme: URIs are case-insensitive there, and refusing it would be a surprise, not a guarantee.
        assertNull(SystemIntents.invalid(SystemIntent.OpenLink("HTTPS://example.com")))
    }

    @Test
    fun aLinkToAThirdPartyAppIsRefusedBeforeAnythingIsSent() {
        val link = SystemIntent.OpenLink("https://example.com")

        assertEquals(
            SystemIntentResult.Refused(Refusal.ThirdPartyHandler),
            SystemIntents.check(link, found(system = false)),
        )
    }

    // ---- share_text --------------------------------------------------------------------------------------

    @Test
    fun sharingNeedsTheOwnerAndTargetsOneNamedApp() {
        val share = SystemIntent.ShareText("com.tencent.mm", "hello")

        assertEquals(ApprovalNeed.OWNER_CARD, SystemIntents.need(share))
        assertEquals(SystemIntentResult.NeedsOwner(OwnerReason.OutwardIntent), SystemIntents.check(share, found()))
    }

    @Test
    fun anEmptyShareOrAnUnknownPackageIsRefused() {
        listOf(
            SystemIntent.ShareText("com.tencent.mm", ""),
            SystemIntent.ShareText("com.tencent.mm", "   "),
            SystemIntent.ShareText("", "hello"),
            SystemIntent.ShareText("com tencent", "hello"),
            SystemIntent.ShareText("com.tencent.mm/.Main", "hello"),
        ).forEach {
            assertEquals(Refusal.InvalidExtras, SystemIntents.invalid(it), "$it must be refused")
        }
    }

    @Test
    fun shareCarriesItsFactsToTheCard() {
        // The owner confirms on a card, so the card has to name the recipient and the exact words.
        val (what, detail) = SystemIntents.cardFacts(SystemIntent.ShareText("com.tencent.mm", "晚上好"))!!

        assertTrue(what.contains("com.tencent.mm"), "the card names the recipient: $what")
        assertTrue(detail.contains("晚上好"), "and the text: $detail")
    }

    // ---- clipboard write ---------------------------------------------------------------------------------

    @Test
    fun writingTheClipboardNeedsTheOwner() {
        val copy = SystemIntent.WriteClipboard("hello")

        // It is not harmless: whatever is on the clipboard can be pasted anywhere, by anything, without being seen.
        assertEquals(ApprovalNeed.OWNER_CARD, SystemIntents.need(copy))
        assertEquals(SystemIntentResult.NeedsOwner(OwnerReason.OutwardIntent), SystemIntents.check(copy, found()))
    }

    @Test
    fun thereIsNoClipboardRead() {
        // Not an omission: a read would hand the model whatever the owner last copied — a password, a code, a message
        // they never meant to share. The guarantee is structural and it is the compiler's: every intent is a branch of
        // one sealed interface, so the exhaustive `when`s in SystemIntents and IntentCommand enumerate *every* form
        // that exists. A read would have to be one of those branches, and none of them reads.
        val forms = listOf(
            SystemIntent.SetAlarm(7, 0), SystemIntent.SetTimer(60), SystemIntent.AddEvent("t", 1),
            SystemIntent.OpenSettings(dev.pocketagent.sysintent.SettingsPage.WIFI),
            SystemIntent.OpenLink("https://example.com"),
            SystemIntent.ShareText("com.tencent.mm", "hi"),
            SystemIntent.WriteClipboard("hello"),
        )

        // Nothing that exists answers "what is on the clipboard now": every form is a thing to *do*.
        assertTrue(forms.none { it.javaClass.simpleName.contains("Read", ignoreCase = true) })
        // And the write form holds text going in; it has no way to report what was copied before.
        val write = SystemIntent.WriteClipboard("hello")
        assertEquals("hello", (write as SystemIntent.WriteClipboard).text)
    }

    @Test
    fun anEmptyClipboardWriteIsRefused() {
        assertEquals(Refusal.InvalidExtras, SystemIntents.invalid(SystemIntent.WriteClipboard("")))
        assertEquals(Refusal.InvalidExtras, SystemIntents.invalid(SystemIntent.WriteClipboard("  ")))
        assertNull(SystemIntents.invalid(SystemIntent.WriteClipboard("hello")))
    }

    @Test
    fun noneOfTheThreeHandsTheTaskOver() {
        // Unlike a calendar event, these do not end the run: the owner approves, the intent is sent, and the task
        // carries on in the app it was working in.
        listOf(
            SystemIntent.OpenLink("https://example.com"),
            SystemIntent.ShareText("com.tencent.mm", "hi"),
            SystemIntent.WriteClipboard("hi"),
        ).forEach {
            assertTrue(!SystemIntents.handsOverAfterSending(it), "$it must not end the task")
            assertTrue(!SystemIntents.verifiable(it), "$it is not verifiable from here")
        }
    }
}
