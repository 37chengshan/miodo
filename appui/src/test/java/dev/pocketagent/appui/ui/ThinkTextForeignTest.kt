package dev.pocketagent.appui.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** S5 (12-01): live, reasoning not in the app's language gives way to the step under way. */
class ThinkTextForeignTest {
    @Test fun englishReasoningIsForeignToAChineseApp() {
        assertTrue(ThinkText.foreign("The seekbar has no value info. Let's check the screenshot: font size s", "zh"))
    }

    @Test fun chineseWithEnglishNamesIsNotForeign() {
        assertFalse(ThinkText.foreign("点击 Display & touch。", "zh"))
        assertFalse(ThinkText.foreign("点击 \"Display size and text\" 查看字体大小。", "zh"))
        assertFalse(ThinkText.foreign("当前在显示大小和文字页面，字体大小滑块（Font size）在第二档。", "zh"))
    }

    @Test fun chineseReasoningIsForeignToAnEnglishApp() {
        assertTrue(ThinkText.foreign("滑块没有给出数值，元素里也没有百分比文字。", "en"))
        assertFalse(ThinkText.foreign("Open Settings first.", "en"))
    }

    @Test fun tooLittleTextIsNotForeign() {
        assertFalse(ThinkText.foreign("ok", "zh"))
        assertFalse(ThinkText.foreign("", "zh"))
    }
}
