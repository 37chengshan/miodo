package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * b19 item 2: after a reconnect, exactly the displays we made and nobody owns are cleaned up.
 *
 * A display whose release timed out survives the dropped connection with its app still inside; when the shell comes
 * back it is an orphan. The two mistakes that must not happen are as bad as the orphan: cleaning up somebody else's
 * display, and cleaning up one a run is using.
 */
class OrphanReaperReconnectTest {

    private fun display(id: Int, name: String) = id to name

    @Test
    fun ourOwnDisplayWithNoOwnerIsAnOrphan() {
        assertEquals(
            listOf(9),
            OrphanReaper.orphansAfterReconnect(
                present = listOf(display(0, "Built-in Screen"), display(9, "pa-lease-a1b2c3")),
                live = emptySet(),
                kept = emptySet(),
            ),
        )
    }

    @Test
    fun aDisplaySomebodyElseMadeIsNeverTouched() {
        // Another app's or the platform's virtual display: no `pa-lease-` name, so it is not ours to end.
        assertEquals(
            emptyList<Int>(),
            OrphanReaper.orphansAfterReconnect(
                present = listOf(
                    display(0, "Built-in Screen"),
                    display(5, "Your Phone"),
                    display(7, "scrcpy"),
                    display(9, "external-1"),
                ),
                live = emptySet(),
                kept = emptySet(),
            ),
        )
    }

    @Test
    fun aLiveLeaseIsNeverReaped() {
        assertEquals(
            emptyList<Int>(),
            OrphanReaper.orphansAfterReconnect(
                present = listOf(display(9, "pa-lease-live")),
                live = setOf(9),
                kept = emptySet(),
            ),
        )
    }

    @Test
    fun aScreenKeptForTheNextSentenceIsNeverReaped() {
        // G6: a display a finished task left open for the next sentence is nobody's lease and still ours.
        assertEquals(
            emptyList<Int>(),
            OrphanReaper.orphansAfterReconnect(
                present = listOf(display(9, "pa-lease-kept")),
                live = emptySet(),
                kept = setOf(9),
            ),
        )
    }

    @Test
    fun theOwnersScreenIsNeverReaped() {
        // Display 0 cannot even be named ours; the guard is explicit as well, because "remove the display the person
        // is looking at" must be unrepresentable.
        assertEquals(
            emptyList<Int>(),
            OrphanReaper.orphansAfterReconnect(
                present = listOf(display(0, "pa-lease-looks-ours")),
                live = emptySet(),
                kept = emptySet(),
            ),
        )
    }

    @Test
    fun onlyTheUnownedOnesComeBackWhenThereAreSeveral() {
        assertEquals(
            listOf(9, 11),
            OrphanReaper.orphansAfterReconnect(
                present = listOf(
                    display(0, "Built-in Screen"),
                    display(9, "pa-lease-old"),
                    display(10, "pa-lease-live"),
                    display(11, "pa-lease-alsoold"),
                    display(12, "someone-else"),
                ),
                live = setOf(10),
                kept = emptySet(),
            ),
        )
    }
}
