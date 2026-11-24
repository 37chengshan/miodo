package dev.pocketagent.agent

import dev.pocketagent.agent.knowledge.AppNameResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G3b: the model is given the phone's whole launcher list.
 *
 * C4/C6 on vivo (2026-11-23): asked "看看淘宝", the model answered "已安装的应用里没有找到淘宝" — while Taobao was
 * installed and on the home screen. The prompt's candidate list was cut at 40 entries sorted by lowercase label,
 * so Chinese labels (which sort after Latin ones) fell off the end. A list that is missing an app is worse than no
 * list: the model treats the absence as a fact about the phone.
 */
class InstalledCandidatesTest {

    /** The production function the prompt is actually built from — not a copy of its rules. */
    private fun lines(apps: List<AppNameResolver.InstalledApp>): List<String> = installedAppLines(apps)

    @Test
    fun chineseLabelledAppsAreNotCutOff() {
        // 60 Latin-labelled apps sort before 淘宝 under UTF-16 ordering; the old take(40) dropped it entirely.
        val apps = (1..60).map { AppNameResolver.InstalledApp("com.latin.$it", "App $it") } +
            listOf(
                AppNameResolver.InstalledApp("com.taobao.taobao", "淘宝"),
                AppNameResolver.InstalledApp("com.tencent.mm", "微信"),
            )
        val lines = lines(apps)

        assertEquals("every installed app is one line", 62, lines.size)
        assertTrue("淘宝 is present with its package", lines.contains("淘宝 = com.taobao.taobao"))
        assertTrue("微信 is present with its package", lines.contains("微信 = com.tencent.mm"))
        assertTrue("no line is blank", lines.none { it.isBlank() })
    }

    @Test
    fun twoLauncherActivitiesOfOnePackageAreOneLine() {
        // A package can declare several launcher activities; a list that names it twice spends prompt on a
        // duplicate and makes the model think there are two apps.
        val lines = lines(
            listOf(
                AppNameResolver.InstalledApp("com.example.one", "One"),
                AppNameResolver.InstalledApp("com.example.one", "One"),
                AppNameResolver.InstalledApp("com.example.two", "Two"),
            ),
        )
        assertEquals(listOf("One = com.example.one", "Two = com.example.two"), lines)
    }

    @Test
    fun theOrderIsStableBetweenTurns() {
        // The list travels in the context message every turn; if its order shuffled, a provider's prefix cache
        // would miss on every plan for no gain.
        val apps = listOf(
            AppNameResolver.InstalledApp("com.zeta", "微信"),
            AppNameResolver.InstalledApp("com.alpha", "淘宝"),
            AppNameResolver.InstalledApp("com.beta", "App 10"),
            AppNameResolver.InstalledApp("com.gamma", "App 2"),
        )
        assertEquals(lines(apps), lines(apps.shuffled()))
    }
}
