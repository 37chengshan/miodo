package dev.pocketagent.appui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.settings.SettingChange
import dev.pocketagent.agent.settings.SettingId
import dev.pocketagent.agent.settings.SettingWriteResult
import dev.pocketagent.agent.settings.SettingsPage
import dev.pocketagent.appui.R
import dev.pocketagent.appui.ui.AppearancePrefs
import dev.pocketagent.appui.ui.LiveFpsPref
import dev.pocketagent.appui.ui.MAX_NAME
import dev.pocketagent.appui.ui.Names
import dev.pocketagent.appui.ui.ThemeMode
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.CachedModel
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ModelSettingsState
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.RoleChoices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * M04: the app-side adapter writes the stores the pages already use, and the state holders follow it.
 *
 * What this pins: the same keys (a name set by talking and a name set on the card are one value), the read-back
 * that turns a missed write into a failure, the holder refresh that lets the screen update without a relaunch,
 * and the default a query reports before the owner ever changed anything.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppSettingsPortTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun aNameSetByTalkingReachesTheCardImmediatelyAndSurvivesARestart() {
        val names = Names(context)
        assertEquals("nothing stored yet", "", names.agent)

        val port = AppSettingsPort(context)
        val written = port.write(SettingChange(SettingId.AgentName, "澄闪"))
        assertTrue("the write was read back: $written", written is SettingWriteResult.Written)

        // The card's holder listens to the same file: no relaunch, no manual refresh.
        assertEquals("the card shows the new name at once", "澄闪", names.agent)
        assertEquals("and a fresh process reads it back", "澄闪", Names(context).agent)
    }

    @Test
    fun aNameSetOnTheCardIsWhatAQueryReads() {
        // The other direction: the page wrote it (with its own trim and limit), the port must see that value.
        Names(context).save("澄闪", "小橘")
        val values = AppSettingsPort(context).read(setOf(SettingId.AgentName, SettingId.OwnerName))
        assertEquals("澄闪", values[SettingId.AgentName])
        assertEquals("小橘", values[SettingId.OwnerName])
    }

    @Test
    fun theThemeReachesItsHolder() {
        val look = AppearancePrefs(context)
        assertEquals(ThemeMode.System, look.mode)

        val written = AppSettingsPort(context).write(SettingChange(SettingId.Theme, "dark"))
        assertTrue("the write was read back: $written", written is SettingWriteResult.Written)
        assertEquals("the holder followed the store", ThemeMode.Dark, look.mode)
        assertEquals("and a fresh holder reads the same", ThemeMode.Dark, AppearancePrefs(context).mode)
    }

    @Test
    fun thePreviewRateReachesItsHolder() {
        LiveFpsPref.load(context)
        assertEquals(60, LiveFpsPref.current.value)

        val written = AppSettingsPort(context).write(SettingChange(SettingId.LiveFps, "90"))
        assertTrue("the write was read back: $written", written is SettingWriteResult.Written)
        assertEquals("the open live window follows the store", 90, LiveFpsPref.current.value)
    }

    @Test
    fun aReadReportsTheEffectiveDefaults() {
        val values = AppSettingsPort(context).read(SettingId.entries.toSet())
        assertEquals(context.getString(R.string.agent_name), values[SettingId.AgentName])
        assertEquals("", values[SettingId.OwnerName])
        assertEquals("system", values[SettingId.Theme])
        assertEquals("60", values[SettingId.LiveFps])
    }

    @Test
    fun aClearedNameReadsAsTheDefaultAgain() {
        val port = AppSettingsPort(context)
        port.write(SettingChange(SettingId.AgentName, "澄闪"))
        assertEquals("澄闪", port.read(setOf(SettingId.AgentName))[SettingId.AgentName])

        val cleared = port.write(SettingChange(SettingId.AgentName, ""))
        assertTrue("clearing is a completed write too: $cleared", cleared is SettingWriteResult.Written)
        assertEquals(context.getString(R.string.agent_name), port.read(setOf(SettingId.AgentName))[SettingId.AgentName])
        assertEquals("the card shows the default again", "", Names(context).agent)
    }

    @Test
    fun theModelMainWriteReportsWhatTheStoreActuallyDid() {
        // P2-4: setMain returns null on success. Treating that as failure made every successful tool write report
        // InvalidValue, while a refused write would have been reported as applied.
        val store = ProviderSettingsStore.forApp(context)
        val account = ProviderAccount(
            id = "settings-main", providerId = "deepseek", name = "main",
            flavor = ApiFlavor.OpenAi, baseUrl = "https://api.deepseek.com",
            models = listOf(CachedModel("deepseek-chat")), typedModels = setOf("deepseek-chat"),
        )
        assertTrue(store.write(ModelSettingsState(accounts = listOf(account), roles = RoleChoices())))
        val port = AppSettingsPort(context)
        val ref = ModelRef(account.id, "deepseek-chat")

        val written = port.write(SettingChange(SettingId.ModelMain, ref.wire()))
        assertTrue("a successful setMain is a completed write: $written", written is SettingWriteResult.Written)
        assertEquals(ref.wire(), port.read(setOf(SettingId.ModelMain))[SettingId.ModelMain])

        val refused = port.write(SettingChange(SettingId.ModelMain, "not-a-ref"))
        assertTrue("a malformed target is refused: $refused", refused is SettingWriteResult.Failed)
    }

    @Test
    fun openGoesToTheWiredHandlerAndFailsWithoutOne() {
        val port = AppSettingsPort(context)
        assertTrue("no navigation is wired yet", runCatching { port.open(SettingsPage.Model) }.isFailure)

        var opened: SettingsPage? = null
        port.openPage = { opened = it }
        port.open(SettingsPage.Schedules)
        assertEquals(SettingsPage.Schedules, opened)
    }

    @Test
    fun theNameLimitIsTheOneTheParserEnforces() {
        // One constant, read by the card and by the settings parser; a divergence would make a name acceptable in
        // one entry point and refused in the other.
        assertEquals(dev.pocketagent.agent.settings.SettingId.NAME_MAX, MAX_NAME)
    }

    @Test
    fun theDelightSwitchIsTheSameStoreThePolicyReads() {
        // M13a: `delight.enabled` is a setting the owner can say, and the mascot policy reads the same file. Writing
        // it here must be what the policy sees on its next decision — a second copy of the switch would let the
        // sentence say "off" while the cat kept waving.
        val port = AppSettingsPort(context)
        val prefs = dev.pocketagent.appui.mascot.DelightPrefs(
            dev.pocketagent.secrets.PrefsKeyValueStore(
                context.getSharedPreferences(dev.pocketagent.appui.mascot.DelightPrefs.PREFS, Context.MODE_PRIVATE),
            ),
        )
        assertTrue("on by default", prefs.enabled)

        val off = port.write(SettingChange(SettingId.DelightEnabled, "off"))
        assertTrue("the write was read back: $off", off is SettingWriteResult.Written)
        assertFalse("the policy's switch is off too", prefs.enabled)
        assertEquals("and a query answers off", "off", port.read(setOf(SettingId.DelightEnabled))[SettingId.DelightEnabled])

        assertTrue(port.write(SettingChange(SettingId.DelightEnabled, "on")) is SettingWriteResult.Written)
        assertTrue("and back on", prefs.enabled)
        assertEquals("on", port.read(setOf(SettingId.DelightEnabled))[SettingId.DelightEnabled])
    }
}
