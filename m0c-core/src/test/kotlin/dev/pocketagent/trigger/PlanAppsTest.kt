package dev.pocketagent.trigger

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/*
 * TOOLS-1124 §3: the plan editor's app picker.
 *
 * Mika's editor has no app field at all, and its model path relies on the sentence naming the app. A page that
 * creates a plan by hand needs a list to choose from, and it needs it searchable in both directions the owner
 * actually thinks in — by the name they see ("微信") and by the package an advanced user pasted ("com.tencent.mm").
 *
 * The list is pure data here on purpose: the device layer supplies what is installed, and this module decides how
 * a query matches. That is what lets the rule be tested without a Context, which is the same reason
 * `installedAppLines` is pure.
 */
class PlanAppsTest {

    private val apps = listOf(
        PlanApps.App("com.tencent.mm", "微信"),
        PlanApps.App("com.taobao.taobao", "淘宝"),
        PlanApps.App("notion.id", "Notion"),
        PlanApps.App("com.eg.android.AlipayGphone", "支付宝"),
        PlanApps.App("com.android.settings", "设置"),
    )

    @Test
    fun anEmptyQueryOffersEverythingSortedByLabel() {
        val all = PlanApps.search("", apps)

        // Sorted by label, not by package: the owner reads names. ASCII before CJK is the platform's own order and
        // is stable between two openings of the same list, which is what stops the picker from shuffling.
        // CJK order is code-point order: 微 U+5FAE < 支 U+652F < 淘 U+6DD8 < 设 U+8BBE.
        assertEquals(listOf("Notion", "微信", "支付宝", "淘宝", "设置"), all.map { it.label })
        assertEquals(5, all.size)
    }

    @Test
    fun aNameMatchesOnWhatTheOwnerSees() {
        assertEquals(listOf("微信"), PlanApps.search("微信", apps).map { it.label })
    }

    @Test
    fun aPartialNameMatchesBecauseNobodyTypesTheWholeLabel() {
        // "支" is inside 支付宝; a picker that only matched whole labels would make a one-character search useless.
        assertEquals(listOf("支付宝"), PlanApps.search("支", apps).map { it.label })
    }

    @Test
    fun aPackagePrefixMatchesForSomeoneWhoPastedAnId() {
        assertEquals(listOf("com.tencent.mm"), PlanApps.search("com.tencent", apps).map { it.pkg })
        // Case does not decide whether a package matches: ids are case-sensitive to the platform but nobody types
        // AlipayGphone exactly.
        assertEquals(listOf("com.eg.android.AlipayGphone"), PlanApps.search("alipay", apps).map { it.pkg })
    }

    @Test
    fun anEnglishNameMatchesWhateverTheOwnersLanguageIs() {
        // "notion" is the app's own name, not a translation, so it must match beside the Chinese labels.
        assertEquals(listOf("notion.id"), PlanApps.search("notion", apps).map { it.pkg })
    }

    @Test
    fun aQueryThatMatchesNothingIsAnEmptyListRatherThanEverything() {
        // The failure this pins: a filter that falls back to "show all" on no match reads as "the app is installed"
        // and the owner saves a plan for the wrong thing.
        assertTrue(PlanApps.search("zzz-not-installed", apps).isEmpty())
    }

    @Test
    fun packageIdsAreNotGuessedFromLabels() {
        // A label is display copy; the package is the contract. Nothing here invents an id for a name it does not
        // know, so a hand-typed plan cannot end up pointing at an app that does not exist.
        assertTrue(PlanApps.search("com.made.up.app", apps).isEmpty())
    }
}
