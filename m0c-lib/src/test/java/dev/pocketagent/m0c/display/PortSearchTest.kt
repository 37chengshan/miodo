package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * F6 (VIVO-FINDINGS-1123PM): no wireless-debugging port must not cost the full arming budget.
 *
 * The device run spent eight seconds to learn something the phone already knew (`no_adb_port`). The opposite mistake
 * is as bad: mDNS is how a port appears after pairing, and a phone that is paired but not advertising *yet* deserves a
 * short window.
 */
class PortSearchTest {

    private fun facts(
        cached: Boolean = false,
        identity: Boolean = false,
        systemPort: Boolean = false,
    ) = PortSearch.Facts(cachedPort = cached, hasIdentity = identity, systemPortKnown = systemPort)

    @Test
    fun nothingToGoOnIsAnsweredAlmostAtOnce() {
        // No cached port, never paired, no system port: there is no channel to wait for.
        assertEquals(PortSearch.QUICK_MS, PortSearch.budgetMs(facts(), remainingMs = 8_000))
    }

    @Test
    fun aPairedPhoneGetsAWindowForMdnsToAdvertise() {
        // Paired, but nothing advertised in the first look: Android does publish a record a moment later.
        assertEquals(PortSearch.PAIRED_WINDOW_MS, PortSearch.budgetMs(facts(identity = true), remainingMs = 8_000))
        assertEquals(
            "and it is a window, not the whole budget",
            true,
            PortSearch.PAIRED_WINDOW_MS < 8_000,
        )
    }

    @Test
    fun aKnownPortIsWorthTheWholeBudget() {
        // Something points at a live port: proving it is worth the time.
        assertEquals(8_000, PortSearch.budgetMs(facts(cached = true), remainingMs = 8_000))
        assertEquals(8_000, PortSearch.budgetMs(facts(systemPort = true), remainingMs = 8_000))
    }

    @Test
    fun aShortRemainingBudgetIsNeverExceeded() {
        assertEquals(500, PortSearch.budgetMs(facts(cached = true), remainingMs = 500))
        assertEquals(500, PortSearch.budgetMs(facts(identity = true), remainingMs = 500))
        assertEquals(500, PortSearch.budgetMs(facts(), remainingMs = 500))
    }

    @Test
    fun noTimeLeftIsNoSearch() {
        assertEquals(0, PortSearch.budgetMs(facts(cached = true), remainingMs = 0))
        assertEquals(0, PortSearch.budgetMs(facts(), remainingMs = -5))
    }

    @Test
    fun theQuickAnswerStillCoversAnAdvertisedPort() {
        // The quick window must be >= one mDNS lookup, or "no port" would also mean "a port that is there is missed".
        assertTrue(PortSearch.QUICK_MS >= 1_000)
        assertTrue(PortSearch.PAIRED_WINDOW_MS > PortSearch.QUICK_MS)
    }

    private fun assertTrue(condition: Boolean, message: String = "condition") =
        org.junit.Assert.assertTrue(message, condition)
}
