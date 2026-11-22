package dev.pocketagent.appui.mascot

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.secrets.PrefsKeyValueStore
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * M13a: what the cat remembers, on the real preferences file.
 *
 * "The process died" is the case that matters: cooldowns and one-shot markers that lived only in memory would let
 * a delighted cat repeat itself every time Android killed the app. A new [DelightPrefs] over the same file is the
 * restart, and it must see every deadline the previous one wrote.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DelightPrefsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val zone = ZoneId.of("Asia/Shanghai")
    private val evening = ZonedDateTime.of(2026, 11, 20, 22, 30, 0, 0, zone).toInstant().toEpochMilli()

    private fun prefs() = DelightPrefs(
        PrefsKeyValueStore(context.getSharedPreferences(DelightPrefs.PREFS, Context.MODE_PRIVATE)),
    )

    private fun gates(sessionId: String = "session-1") = DelightGates(sessionId = sessionId)

    @Test
    fun survivesRestart() {
        val first = prefs()
        // The switch is a real preference, not a default: off stays off across a restart.
        first.enabled = false
        assertFalse("the switch persisted", prefs().enabled)
        first.enabled = true

        // A delight writes the global cooldown and its own interval; the next process must honour both.
        assertNotNull("the first meow plays", first.decide(DelightEvent(DelightTrigger.Meow), gates(), evening, zone))
        val restarted = prefs()
        assertNull(
            "the global cooldown survives the restart",
            restarted.decide(DelightEvent(DelightTrigger.Meow), gates(), evening + 1_000, zone),
        )
        assertNull(
            "and so does the trigger's own interval",
            restarted.decide(DelightEvent(DelightTrigger.CatQuestion), gates(), evening + 1_000, zone),
        )
        assertNotNull(
            "after the cooldown the same trigger is allowed again",
            restarted.decide(DelightEvent(DelightTrigger.Meow), gates(), evening + 31_000, zone),
        )
        // The meow's own interval and the second meow's global cooldown were both just written, so a third one
        // one second later is still refused — the last write wins, which is what "the next allowed moment" means.
        assertNull(
            "the cooldown from the last delight is in force",
            prefs().decide(DelightEvent(DelightTrigger.Meow), gates(), evening + 32_000, zone),
        )
    }

    @Test
    fun oneShotWindowsSurviveRestartToo() {
        val first = prefs()
        assertNotNull(
            "the first goodnight of the night plays",
            first.decide(DelightEvent(DelightTrigger.Goodnight), gates(), evening, zone),
        )
        // A new process, the same night (after midnight, which is the same night): no second goodnight.
        val afterMidnight = ZonedDateTime.of(2026, 11, 21, 1, 30, 0, 0, zone).toInstant().toEpochMilli()
        assertNull(
            "the night's marker survived the restart",
            prefs().decide(DelightEvent(DelightTrigger.Goodnight), gates(), afterMidnight, zone),
        )
        // And the next evening is a new night.
        val nextEvening = ZonedDateTime.of(2026, 11, 21, 20, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertNotNull(
            "the next night starts over after a restart",
            prefs().decide(DelightEvent(DelightTrigger.Goodnight), gates(), nextEvening, zone),
        )
    }

    @Test
    fun theDailyCountSurvivesRestartAndResetsWithTheDate() {
        val first = prefs()
        // Two indirect delights fill the day.
        assertNotNull(first.decide(DelightEvent(DelightTrigger.MemoryUndo), gates("s1"), evening, zone))
        val day = MascotDelightPolicy.dayKey(evening, zone)
        first.record(DelightTrigger.OwnerFinished, evening, zone)
        val second = prefs()
        assertEquals("two indirect delights are counted", 2, second.options(gates(), evening, zone).shownToday)
        assertEquals("with the date they belong to", day, second.options(gates(), evening, zone).shownDay)
        assertNull(
            "the cap survives the restart",
            second.decide(DelightEvent(DelightTrigger.SetupDone), gates("s2"), evening + 1_000, zone),
        )
        assertNotNull(
            "and lifts on the next day",
            second.decide(
                DelightEvent(DelightTrigger.SetupDone),
                gates("s2"),
                evening + 24 * 3_600_000L,
                zone,
            ),
        )
    }

    @Test
    fun theInstallIdentityIsMadeOnceAndKept() {
        val first = prefs().installId
        assertTrue(first.isNotBlank())
        assertEquals("a restart keeps the same install identity", first, prefs().installId)
    }
}
