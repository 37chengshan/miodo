package dev.pocketagent.agent.display

import dev.pocketagent.agent.knowledge.AppNameResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 §2 (C6): "which apps can you see" must have a real answer, in the loop as well as in the prompt.
 *
 * The cap that caused C4 was 40 lines sorted by lowercase label, which dropped every CJK name; the fix there was to
 * send everything. This is the tool's version of the same rule: no query means the whole list, and a query means a
 * capped search *that says it was capped*.
 */
class InstalledAppListTest {

    private val apps = listOf(
        AppNameResolver.InstalledApp("com.tencent.mm", "微信"),
        AppNameResolver.InstalledApp("com.taobao.taobao", "淘宝"),
        AppNameResolver.InstalledApp("notion.id", "Notion"),
        AppNameResolver.InstalledApp("com.android.settings", "设置"),
        // Two launcher activities of one app: one row.
        AppNameResolver.InstalledApp("com.tencent.mm", "微信"),
    )

    @Test
    fun noQueryIsTheWholeListUncut() {
        // The failure C4 taught: a cap on the full list is a fact the model then denies.
        val result = InstalledAppList.render("", apps)

        assertEquals(4, result.total)
        assertFalse(result.truncated)
        assertEquals(listOf("Notion = notion.id", "微信 = com.tencent.mm", "淘宝 = com.taobao.taobao", "设置 = com.android.settings"), result.lines)
    }

    @Test
    fun theLineFormatIsTheOneThePromptUses() {
        // One shape to read: `label = package`, as `installedAppLines` renders it for the entry planner.
        val result = InstalledAppList.render("tencent", apps)

        assertEquals("微信 = com.tencent.mm", result.lines.single())
    }

    @Test
    fun aQueryMatchesLabelOrPackage() {
        assertEquals(listOf("淘宝 = com.taobao.taobao"), InstalledAppList.render("淘宝", apps).lines)
        assertEquals(listOf("微信 = com.tencent.mm"), InstalledAppList.render("TENCENT", apps).lines)
        assertEquals(listOf("Notion = notion.id"), InstalledAppList.render("not", apps).lines)
    }

    @Test
    fun aQueryThatMatchesNothingSaysZeroRatherThanFallingBackToEverything() {
        val result = InstalledAppList.render("zzz-installed", apps)

        assertEquals(0, result.total)
        assertTrue(result.lines.isEmpty())
        assertFalse(result.truncated)
    }

    @Test
    fun aLongResultIsCappedAndSaysSo() {
        val many = (1..60).map { AppNameResolver.InstalledApp("com.example.app$it", "App $it") }

        val result = InstalledAppList.render("app", many)

        assertEquals(InstalledAppList.QUERY_LIMIT, result.lines.size)
        // The count is the real one, so "showing 20 of 60" is answerable instead of the model believing there are 20.
        assertEquals(60, result.total)
        assertTrue(result.truncated)
    }

    @Test
    fun twoLauncherActivitiesOfOneAppAreOneRow() {
        // 微信 is listed twice in [apps] (two launcher activities); the owner has one WeChat, and a duplicate row in
        // a search result reads as two installs.
        val result = InstalledAppList.render("微信", apps)

        assertEquals(1, result.total)
        assertEquals("微信 = com.tencent.mm", result.lines.single())
    }
}
