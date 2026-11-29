package dev.pocketagent.appui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.EngineChoice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F5-B: how a debug build picks its loop, and how adb sets it.
 *
 * tt 11-28: Mika is the default loop (the vivo gate runs it). Any input that is absent, misspelled or unreadable
 * gives the default, [EngineChoice.Mika]; only an explicit "old" picks the old loop, and only in a debug build.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EnginePrefTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun clear() {
        context.getSharedPreferences("debug", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() = clear()

    @Test
    fun withNothingSetTheDefaultLoopIsUsed() {
        clear()
        assertEquals(EngineChoice.Mika, EnginePref.stored(context))
        assertEquals(EngineChoice.Mika, EnginePref.forLaunch(context, extra = null))
    }

    @Test
    fun anIntentExtraPicksTheLoopForThisLaunchOnly() {
        clear()
        assertEquals(EngineChoice.Old, EnginePref.forLaunch(context, extra = "old"))
        // Not persisted: the next launch with no extra must be back on the stored value, which is still the default.
        assertEquals("an extra without enginePersist must not stick", EngineChoice.Mika, EnginePref.stored(context))
        assertEquals(EngineChoice.Mika, EnginePref.forLaunch(context, extra = null))
    }

    @Test
    fun persistingTheExtraIsHowAdbLeavesItSet() {
        clear()
        assertEquals(EngineChoice.Old, EnginePref.forLaunch(context, extra = "old", persist = true))
        assertEquals("the stored value survives the launch", EngineChoice.Old, EnginePref.stored(context))
        assertEquals("and a later launch with no extra uses it", EngineChoice.Old, EnginePref.forLaunch(context, extra = null))
    }

    @Test
    fun aMisspellingIsTheDefaultLoop() {
        clear()
        // Both routes: an Intent far from any real value, and a stored value corrupted the same way. Capitalisation
        // is *not* a misspelling — the wire form is case-insensitive — so "MIKA" has its own test.
        assertEquals(EngineChoice.Mika, EnginePref.forLaunch(context, extra = "Oldd"))
        assertEquals(EngineChoice.Mika, EnginePref.forLaunch(context, extra = "1"))
        assertEquals("case does not matter", EngineChoice.Old, EnginePref.forLaunch(context, extra = "OLD"))
        EnginePref.store(context, EngineChoice.Old)
        context.getSharedPreferences("debug", Context.MODE_PRIVATE).edit().putString("engine", "nonsense").commit()
        assertEquals(EngineChoice.Mika, EnginePref.stored(context))
        assertEquals(EngineChoice.Mika, EnginePref.forLaunch(context, extra = null))
    }

    @Test
    fun theExtraWinsOverTheStoredValueBecauseItIsTheMoreSpecificStatement() {
        EnginePref.store(context, EngineChoice.Mika)
        assertEquals(
            "a case can run the old loop on a phone left in mika",
            EngineChoice.Old,
            EnginePref.forLaunch(context, extra = "old"),
        )
        assertEquals("without persisting, the stored value is back next launch", EngineChoice.Mika, EnginePref.stored(context))
    }

    @Test
    fun whitespaceAroundTheExtraIsForgiven() {
        // `am start --es engine " mika"` is a shell quoting accident, not a request for the shipped loop.
        assertEquals(EngineChoice.Mika, EnginePref.forLaunch(context, extra = " mika "))
    }
}
