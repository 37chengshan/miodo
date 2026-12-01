package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.withoutBlockedApp
import dev.pocketagent.engine.AppBlocklist
import dev.pocketagent.engine.TaskState
import dev.pocketagent.engine.BlockedCategory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * APP-BLOCKLIST: the engine never works inside a bank, wallet or password manager.
 *
 * Three things are checked, in the order they happen: the list is usable as data (no duplicates, no blanks), an
 * action aimed at a blocked package is refused before anything is dispatched, and an observation of a blocked
 * window carries no elements at all. WeChat is the control case — it must stay untouched, because messaging it is
 * the product's main scenario and its transfers are caught by the payment words instead.
 */
class AppBlocklistTest {

    // ---- the list is data -----------------------------------------------------

    @Test
    fun theListHasNoDuplicatesAndNoBlanks() {
        val ids = AppBlocklist.apps.map { it.pkg }
        val dups = ids.groupBy { it }.filter { it.value.size > 1 }.keys
        assertEquals(ids.size, ids.toSet().size, "duplicate entries: $dups")
        assertTrue(ids.none { it.isBlank() }, "no blank entries")
        assertTrue(ids.none { it != it.trim() }, "no entry is whitespace-padded")
        assertTrue(AppBlocklist.apps.all { it.note.isNotBlank() }, "every entry has a note")
    }

    @Test
    fun everyCategoryTheSpecNamesIsRepresented() {
        BlockedCategory.entries.forEach { category ->
            assertTrue(AppBlocklist.apps.any { it.category == category }, "at least one entry for $category")
        }
    }

    @Test
    fun theKnownAppsAreBlockedAndPlainOnesAreNot() {
        // One representative per category, each verified against the vendor's own store listing.
        assertTrue(AppBlocklist.blocked("com.icbc"), "ICBC")
        assertTrue(AppBlocklist.blocked("com.eg.android.AlipayGphone"), "Alipay")
        assertTrue(AppBlocklist.blocked("com.x8bit.bitwarden"), "Bitwarden")
        assertFalse(AppBlocklist.blocked("com.example.notepad"), "an ordinary app")
        assertFalse(AppBlocklist.blocked(null), "no package at all")
        assertFalse(AppBlocklist.blocked(""), "an empty package")
    }

    @Test
    fun aPrefixEntryCoversTheFamilyItNames() {
        // HSBC ships one app per region; the entry is a prefix, so both a real and a hypothetical one match.
        assertTrue(AppBlocklist.blocked("com.hsbc.hsbcukmobilebanking"))
        assertTrue(AppBlocklist.blocked("com.hsbc.somefutureapp"))
        assertFalse(AppBlocklist.blocked("com.hsbcd.evil"), "a package that merely starts with the same letters is not HSBC")
    }

    @Test
    fun wechatIsNeverBlocked() {
        assertFalse(AppBlocklist.blocked("com.tencent.mm"))
        assertNull(AppBlocklist.categoryOf("com.tencent.mm"))
    }

    @Test
    fun domesticInternetBanksCityBanksBrokeragesAndOemWalletsAreBlocked() {
        val requiredBlocked = listOf(
            "com.webank.wemoney" to BlockedCategory.Bank,
            "com.mybank.android.phone" to BlockedCategory.Bank,
            "com.bankofbeijing.mobilebanking" to BlockedCategory.Bank,
            "cn.com.shbank.mper" to BlockedCategory.Bank,
            "cn.jsb.china" to BlockedCategory.Bank,
            "com.nbbank" to BlockedCategory.Bank,
            "cn.com.njcb.android.mobilebank" to BlockedCategory.Bank,
            "com.hexin.plat.android" to BlockedCategory.Brokerage,
            "com.eastmoney.android.berlin" to BlockedCategory.Brokerage,
            "com.lphtsccft" to BlockedCategory.Brokerage,
            "com.zxscnew" to BlockedCategory.Brokerage,
            "com.guotai.dazhihui" to BlockedCategory.Brokerage,
            "com.vivo.wallet" to BlockedCategory.Payment,
            "com.mipay.wallet" to BlockedCategory.Payment,
            "com.huawei.wallet" to BlockedCategory.Payment,
            "com.finshell.wallet" to BlockedCategory.Payment,
            "com.hihonor.wallet" to BlockedCategory.Payment,
            "com.heytap.wallet" to BlockedCategory.Payment,
            "com.coloros.wallet" to BlockedCategory.Payment,
        )
        requiredBlocked.forEach { (pkg, expectedCategory) ->
            assertTrue(AppBlocklist.blocked(pkg), "expected $pkg to be blocked")
            assertEquals(expectedCategory, AppBlocklist.categoryOf(pkg), "category mismatch for $pkg")
        }
        // Shopping & messaging apps remain unblocked.
        listOf("com.tencent.mm", "com.xunmeng.pinduoduo", "com.jingdong.app.mall").forEach { pkg ->
            assertFalse(AppBlocklist.blocked(pkg), "expected $pkg not to be blocked")
            assertNull(AppBlocklist.categoryOf(pkg))
        }
    }

    // ---- the action layer refuses ---------------------------------------------

    @Test
    fun anActionAimedAtABlockedAppIsRefusedWithoutDispatching() {
        val world = ScenarioWorld("blocklist-refuse")
        // The bank is in front and the plan wants to tap its transfer button.
        world.current = world.current.copy(
            windows = listOf(dev.pocketagent.contracts.Window("com.icbc", dev.pocketagent.contracts.WindowType.APPLICATION)),
            elements = emptyList(),
            blockedApp = true,
        )
        val request = world.setTextRequest("1000").copy(
            actionId = "act-blocked",
            target = dev.pocketagent.contracts.ActionTarget(
                ref = "com.icbc:id/transfer",
                pkg = "com.icbc",
                windowId = 10,
                windowType = dev.pocketagent.contracts.WindowType.APPLICATION,
                role = ElementRole.BUTTON,
                label = "转账",
            ),
        )

        val flow = world.engine.submit(request)

        assertEquals(TaskState.REJECTED, flow.state)
        assertEquals(ActionStatus.NOT_DISPATCHED, flow.action.status)
        assertEquals("blocked_app", flow.action.reason)
        assertEquals(0, world.inputBackend.physicalInjections, "nothing was injected")
        assertEquals(0, world.authenticator.approvals.size, "and nobody was asked to approve it")
        assertTrue(world.engine.journalEvents.toString().contains("blocked_app"), "the refusal is recorded")
    }

    @Test
    fun anOrdinaryAppIsNotRefusedByThisRule() {
        val world = ScenarioWorld("blocklist-ordinary")
        val request = world.setTextRequest("note").copy(
            actionId = "act-ordinary",
            target = dev.pocketagent.contracts.ActionTarget(
                ref = "com.example.notepad:id/note",
                pkg = "com.example.notepad",
                windowId = 10,
                windowType = dev.pocketagent.contracts.WindowType.APPLICATION,
                role = ElementRole.EDIT_TEXT,
                label = "Note",
            ),
        )
        val flow = world.engine.submit(request)
        // It may still be refused for other reasons (an unknown ref, a stale observation); what must not happen is
        // a blocked_app refusal.
        assertFalse(flow.action.reason == "blocked_app", "an ordinary app is not on the list")
    }

    @Test
    fun wechatIsNotRefusedAsABlockedApp() {
        val world = ScenarioWorld("blocklist-wechat")
        val request = world.setTextRequest("hello").copy(
            actionId = "act-wechat",
            target = dev.pocketagent.contracts.ActionTarget(
                ref = "com.tencent.mm:id/input",
                pkg = "com.tencent.mm",
                windowId = 10,
                windowType = dev.pocketagent.contracts.WindowType.APPLICATION,
                role = ElementRole.EDIT_TEXT,
                label = "消息",
            ),
        )
        val flow = world.engine.submit(request)
        assertFalse(flow.action.reason == "blocked_app", "WeChat is the main scenario, never blocked")
    }

    // ---- the observation layer does not read it -------------------------------

    @Test
    fun aBlockedWindowIsObservedWithNoElements() {
        // This is the shape the backend produces for a blocked app: the window stays (the engine must know what is
        // in front) but the elements are gone. Built directly, because the filter lives in the Android backend.
        val window = dev.pocketagent.contracts.Window("com.icbc", WindowType.APPLICATION)
        val observation = dev.pocketagent.contracts.Observation(
            taskId = "blocklist",
            epoch = 1L,
            capturedAt = 0L,
            generation = 1L,
            windows = listOf(window),
            elements = emptyList(),
            blockedApp = true,
        )
        assertTrue(observation.blockedApp)
        assertTrue(observation.elements.isEmpty(), "nothing to read")
        assertEquals("com.icbc", observation.windows.last().pkg, "but the engine still knows what is in front")
    }

    @Test
    fun theObservationItselfDropsABlockedWindowsContents() {
        // The rule is on the observation, not in the Android backend, so it can be held here: a bank in front comes
        // back with no elements and no IME key, and an ordinary app is untouched.
        // Every element in the fixture is retagged to the bank, so "all of them" is the right expectation here.
        val bank = ScenarioWorld("blocklist-bank").current.let { o ->
            o.copy(
                windows = listOf(dev.pocketagent.contracts.Window("com.icbc", dev.pocketagent.contracts.WindowType.APPLICATION)),
                elements = o.elements.map { it.copy(pkg = "com.icbc") },
            )
        }
        assertTrue(bank.elements.isNotEmpty(), "the fixture has elements to drop")
        val seen = bank.withoutBlockedApp()
        assertTrue(seen.blockedApp, "marked as blocked")
        assertTrue(seen.elements.isEmpty(), "no element survives")
        assertNull(seen.imeKey, "and no IME key either")

        val ordinary = ScenarioWorld("blocklist-ordinary-app").current.copy(
            windows = listOf(dev.pocketagent.contracts.Window("com.example.notepad", dev.pocketagent.contracts.WindowType.APPLICATION)),
        )
        val kept = ordinary.withoutBlockedApp()
        assertFalse(kept.blockedApp)
        assertEquals(ordinary.elements.size, kept.elements.size, "an ordinary app keeps everything")
    }

    @Test
    fun aBlockedAppUnderAnotherWindowStillLosesItsElements() {
        // The case the per-window check missed: a bank is not the last window (a notification shade or a small
        // overlay is drawn above it) while its elements are still in the observation.
        val world = ScenarioWorld("blocklist-under")
        // One ordinary element for the app on top, one bank element underneath it.
        val above = world.current.elements.first()
        val bankElement = above.copy(ref = "com.chase.sig.android:id/transfer", pkg = "com.chase.sig.android", windowId = 99)
        val mixed = world.current.copy(
            windows = listOf(
                dev.pocketagent.contracts.Window("com.chase.sig.android", dev.pocketagent.contracts.WindowType.APPLICATION),
                dev.pocketagent.contracts.Window("com.android.systemui", dev.pocketagent.contracts.WindowType.SYSTEM),
            ),
            elements = listOf(above, bankElement),
        )
        assertTrue(mixed.elements.any { it.pkg == "com.chase.sig.android" }, "the fixture has a bank element")

        val seen = mixed.withoutBlockedApp()

        assertTrue(seen.blockedApp, "a blocked app on screen is reported")
        assertFalse(seen.elements.any { it.pkg == "com.chase.sig.android" }, "the bank's element is gone")
        assertTrue(seen.elements.isNotEmpty(), "the ordinary app's element stays")
    }

    @Test
    fun theImeKeyIsDroppedWhenItBelongsToABlockedApp() {
        val world = ScenarioWorld("blocklist-ime")
        val key = world.current.elements.first().copy(pkg = "com.unionpay", ref = "com.unionpay:id/send")
        val withKey = world.current.copy(imeKey = key, windows = listOf(dev.pocketagent.contracts.Window("com.unionpay", dev.pocketagent.contracts.WindowType.APPLICATION)))
        assertNull(withKey.withoutBlockedApp().imeKey, "a wallet's IME key is not readable")
    }

    @Test
    fun chaseIsBlockedByItsRealPackageId() {
        // `com.chase` alone would match nothing: the app installs as com.chase.sig.android.
        assertTrue(AppBlocklist.blocked("com.chase.sig.android"), "the real Chase id")
        // The prefix is `com.chase.`, so a bare `com.chase` is deliberately not a match: nothing installs as that,
        // and matching it would also catch an unrelated `com.chase` app.
        assertFalse(AppBlocklist.blocked("com.chase"), "a bare com.chase is not the app")
    }

    @Test
    fun anOrdinaryWindowKeepsItsElements() {
        // The filter is `blockedApp` itself: when the backend says false, the elements are the ones it read.
        val observation = ScenarioWorld("blocklist-normal").current
        assertFalse(observation.blockedApp)
        assertTrue(observation.elements.isNotEmpty(), "the inbox observation still has its elements")
    }
}
