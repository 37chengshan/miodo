package dev.pocketagent.appui.ui

import dev.pocketagent.model.ApiFlavor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Closeout R6 P0-2 / P1-2: a key draft belongs to the target it was typed for; equivalent addresses are one target. */
class KeyDraftBindingTest {
    private fun t(raw: String, flavor: ApiFlavor = ApiFlavor.OpenAi) = targetOf("custom", flavor, raw)

    @Test
    fun aKeyTypedForOneAddressIsNotOfferedForAnother() {
        val a = t("https://a.example.com/v1")
        val b = t("https://b.example.com/v1")
        val draft = KeyDraft("sk-fake-marker", a)
        assertEquals("sk-fake-marker", draft.valueFor(a))
        assertEquals("", draft.valueFor(b))
        assertTrue(draft.dropped(b))
        // Another tenant path on the same host is another target too.
        assertEquals("", draft.valueFor(t("https://a.example.com/team-b/v1")))
        // An address still being typed is no target at all.
        assertEquals("", draft.valueFor(t("https://")))
    }

    @Test
    fun theSameProtocolAndAddressIsOneTargetHoweverItIsWritten() {
        val stored = t("https://api.example.com/v1")
        assertTrue(sameTarget(stored, t("https://api.example.com/v1/")))
        assertTrue(sameTarget(stored, t("  https://api.example.com/v1  ")))
        assertFalse("another protocol is another target", sameTarget(stored, t("https://api.example.com/v1", ApiFlavor.Anthropic)))
        assertFalse(KeyDraft("x", stored).dropped(t("https://api.example.com/v1/")))
    }

    @Test
    fun anEmptyDraftIsNeverReportedAsDropped() {
        assertFalse(KeyDraft().dropped(t("https://b.example.com")))
    }
}
