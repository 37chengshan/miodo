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
 * The rule this guards is the fail-closed one: any input that is absent, misspelled or unreadable gives
 * [EngineChoice.Old]. A typo that silently selected the experimental loop would be discovered on a phone where the
 * evidence said "old" — the worst possible place to find out.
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
    fun withNothingSetTheShippedLoopIsUsed() {
        clear()
        assertEquals(EngineChoice.Old, EnginePref.stored(context))
        assertEquals(EngineChoice.Old, EnginePref.forLaunch(context, extra = null))
    }

    @Test
    fun anIntentExtraPicksTheLoopForThisLaunchOnly() {
        clear()
        assertEquals(EngineChoice.Mika, EnginePref.forLaunch(context, extra = "mika"))
        // Not persisted: the next launch with no extra must be back on the stored value, which is still Old.
        assertEquals("an extra without enginePersist must not stick", EngineChoice.Old, EnginePref.stored(context))
        assertEquals(EngineChoice.Old, EnginePref.forLaunch(context, extra = null))
    }

    @Test
    fun persistingTheExtraIsHowAdbLeavesItSet() {
        clear()
        assertEquals(EngineChoice.Mika, EnginePref.forLaunch(context, extra = "mika", persist = true))
        assertEquals("the stored value survives the launch", EngineChoice.Mika, EnginePref.stored(context))
        assertEquals("and a later launch with no extra uses it", EngineChoice.Mika, EnginePref.forLaunch(context, extra = null))
    }

    @Test
    fun aMisspellingIsTheShippedLoopNotTheExperimentalOne() {
        clear()
        // Both routes: an Intent far from any real value, and a stored value corrupted the same way. Capitalisation
        // is *not* a misspelling — the wire form is case-insensitive — so "MIKA" has its own test.
        assertEquals(EngineChoice.Old, EnginePref.forLaunch(context, extra = "Mikaa"))
        assertEquals(EngineChoice.Old, EnginePref.forLaunch(context, extra = "1"))
        assertEquals("case does not matter", EngineChoice.Mika, EnginePref.forLaunch(context, extra = "MIKA"))
        EnginePref.store(context, EngineChoice.Mika)
        context.getSharedPreferences("debug", Context.MODE_PRIVATE).edit().putString("engine", "nonsense").commit()
        assertEquals(EngineChoice.Old, EnginePref.stored(context))
        assertEquals(EngineChoice.Old, EnginePref.forLaunch(context, extra = null))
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
