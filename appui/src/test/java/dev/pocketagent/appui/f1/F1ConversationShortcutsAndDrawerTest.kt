package dev.pocketagent.appui.f1

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.history.MemoryChatStorage
import dev.pocketagent.appui.MainActivity
import dev.pocketagent.appui.ui.Chats
import dev.pocketagent.appui.ui.ConversationList
import dev.pocketagent.appui.ui.SavedChat
import dev.pocketagent.appui.ui.ShortcutPrefs
import dev.pocketagent.appui.ui.ShortcutStore
import dev.pocketagent.appui.ui.ShortcutTemplate
import dev.pocketagent.appui.ui.drawerSectionedChats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class F1ConversationShortcutsAndDrawerTest {

    @Test
    fun conversationListFiltersAndJumpsUsingShownIndices() {
        val rows = listOf(
            Row.Thought(1L, "   ", 10L, 20L),
            Row.Thought(2L, "先规划一下", 30L, 40L),
            Row.Task(3L, "打开微信", "微信", "com.tencent.mm", listOf(Step("打开", StepState.Done)), emptyList(), TaskState.Done, 40L, 50L),
            Row.User(4L, "发给张三"),
            Row.Assistant(5L, "好"),
        )
        val shown = ConversationList.filterShownRows(rows)
        assertEquals(listOf(3L, 4L, 5L), shown.map { it.id })
        assertEquals(1, ConversationList.jumpToQuoteIndex(shown, 4L))
        assertEquals(-1, ConversationList.jumpToQuoteIndex(shown, 999L))
        assertFalse(ConversationList.shouldAutoScrollOnStreamDelta(userScrolledUp = true, previousLen = 10, newLen = 20))
        assertTrue(ConversationList.shouldAutoScrollOnStreamDelta(userScrolledUp = false, previousLen = 10, newLen = 20))
    }

    @Test
    fun shortcutTemplateParsesSlotsAndStoreSupportsUndoAndReset() {
        val tpl = "用微信给{联系人}发{内容}，再提醒{联系人}"
        assertTrue(ShortcutTemplate.hasSlots(tpl))
        assertEquals(listOf("联系人", "内容"), ShortcutTemplate.slots(tpl))
        assertEquals(
            "用微信给妈妈发今晚吃饭，再提醒妈妈",
            ShortcutTemplate.fill(tpl, mapOf("联系人" to "妈妈", "内容" to "今晚吃饭")),
        )

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = ShortcutStore(ctx)
        val demo = dev.pocketagent.appui.ui.Shortcut("pkg.a", "AppA", "Act", "Open AppA", 0xFF000000L, key = "k-demo")
        store.forget("k-demo")
        assertTrue(store.pills(listOf(demo), listOf(demo)).none { it.key == "k-demo" })
        assertTrue(store.unforget("k-demo").let { store.pills(listOf(demo), listOf(demo)).any { it.key == "k-demo" } })

        store.forget("k-demo")
        ShortcutPrefs(ctx).reset()
        val reloaded = ShortcutStore(ctx)
        assertTrue(reloaded.pills(listOf(demo), listOf(demo)).any { it.key == "k-demo" })
    }

    @Test
    fun drawerSectionsSearchPinArchiveAndUndoDelete() {
        val c1 = SavedChat(1L, "拼多多查物流", 10_000L, listOf(Row.User(11L, "查单号")))
        val c2 = SavedChat(2L, "系统设置检查", 9_000L, listOf(Row.User(12L, "检查蓝牙")))
        val sections = drawerSectionedChats(
            chats = listOf(c1, c2),
            query = "蓝牙",
            pinnedIds = setOf(1L),
            archivedIds = emptySet(),
            activeRunningChatId = 1L,
            activeLabel = "进行中",
            pinnedLabel = "已置顶",
            todayLabel = "今天",
            yesterdayLabel = "昨天",
            earlierLabel = "更早",
            dayOf = { "今天" },
        )
        assertEquals(1, sections.size)
        assertEquals(listOf(c2), sections.single().items)

        val chats = Chats(MemoryChatStorage())
        chats.list.addAll(listOf(c1, c2))
        chats.togglePin(c1)
        assertTrue(chats.isPinned(1L))
        chats.rename(c1, "拼多多订单追踪")
        assertEquals("拼多多订单追踪", chats.list.first { it.id == 1L }.title)
        chats.archive(c2)
        assertTrue(2L in chats.archivedIds)
        assertTrue(chats.undoArchive(2L))
        assertFalse(2L in chats.archivedIds)
    }

    @Test
    fun mainActivityShortcutGuardChecksKeyguardWhenRequired() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val km = ctx.getSystemService(KeyguardManager::class.java)!!
        val shadowKm = Shadows.shadowOf(km)
        shadowKm.setKeyguardLocked(true)

        val normal = Intent()
        val sensitive = Intent().putExtra("requires_unlock", true)
        assertTrue(MainActivity.allowShortcutExecution(ctx, normal))
        assertFalse(MainActivity.allowShortcutExecution(ctx, sensitive))

        shadowKm.setKeyguardLocked(false)
        assertTrue(MainActivity.allowShortcutExecution(ctx, sensitive))
    }
}
