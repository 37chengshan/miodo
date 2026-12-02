package dev.pocketagent.appui.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallNoiseTest {
    @Test fun punctuationFillerAndSingleSoundsAreNotTasks() {
        listOf("", "。", " ， ", "嗯", "嗯。", "啊啊", "嗯嗯嗯。", "呃，哦", "Hmm.", "uh", "a").forEach {
            assertTrue("'$it' is noise", isCallNoise(it, emptyList()))
        }
    }

    @Test fun aRealRequestIsSentEvenWhenShort() {
        listOf("打开微信", "查快递", "OK", "打开拼多多看订单", "Open WeChat").forEach {
            assertFalse("'$it' is a request", isCallNoise(it, emptyList()))
        }
    }

    @Test fun theCatsOwnSentenceHeardBackIsEcho() {
        val replies = listOf("好的，我先打开拼多多，看看你最近的订单。")
        assertTrue(isCallNoise("我先打开拼多多看看", replies))
        assertTrue(isCallNoise("看看你最近的订单。", replies))
    }

    @Test fun aShortRepeatOfTheCatIsStillTheOwnersRequest() {
        assertFalse(isCallNoise("打开拼多多", listOf("要我打开拼多多吗？")))
        assertFalse(isCallNoise("帮我查一下京东的订单", listOf("好的，我先打开拼多多。")))
    }
}
