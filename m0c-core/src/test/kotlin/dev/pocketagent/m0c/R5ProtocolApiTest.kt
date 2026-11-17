package dev.pocketagent.m0c

import dev.pocketagent.engine.ContentVersionTracker
import dev.pocketagent.engine.ServiceFlight
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Round-5 protocol API discriminators (candidate-only scaffolding). */
class R5ProtocolApiTest {
    @Test
    fun k04_all_received_event_families_invalidate_including_unknown() {
        val tracker = ContentVersionTracker()
        val families = listOf(
            "WINDOW_CONTENT_CHANGED",
            "WINDOW_STATE_CHANGED",
            "WINDOWS_CHANGED",
            "VIEW_TEXT_CHANGED",
            "VIEW_FOCUSED",
            "VIEW_SELECTED",
            "TYPE_VIEW_TEXT_SELECTION_CHANGED",
            "VIEW_SCROLLED",
            "IME_CHANGED",
            "FOREGROUND_CHANGED",
            "ROTATION",
            "CONNECTION",
        )
        var previous = tracker.current()
        for (family in families) {
            val next = tracker.onReceivedEvent(family, null, windowKnown = false)
            assertTrue(next > previous, "K04: $family must invalidate")
            previous = next
        }
    }

    @Test
    fun k08_service_flight_single_primitive_and_owner_bound() {
        val flight = ServiceFlight()
        assertTrue(flight.tryAcquire("permit-a"))
        assertFalse(flight.tryAcquire("permit-b"), "K08: second admission must not start")
        assertFalse(flight.release("permit-b"), "K08: wrong permit cannot release")
        assertTrue(flight.release("permit-a"))
        assertTrue(flight.tryAcquire("permit-b"), "K08: slot reusable after correct release")
    }
}
