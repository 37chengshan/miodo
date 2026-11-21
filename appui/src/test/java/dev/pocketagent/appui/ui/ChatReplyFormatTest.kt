package dev.pocketagent.appui.ui

import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Test

/** M05: paired ** is bold and disappears; anything else stays exactly as the model wrote it. */
class ChatReplyFormatTest {
    private fun bold(s: String) = formatAssistantText(s).let { a ->
        a.spanStyles.filter { it.item.fontWeight == FontWeight.SemiBold }.map { a.text.substring(it.start, it.end) }
    }

    @Test fun boldIsVisibleAndMarksAreGone() {
        val a = formatAssistantText("当前 Wi-Fi 是 **HBNU**，已连接")
        assertEquals("当前 Wi-Fi 是 HBNU，已连接", a.text)
        assertEquals(listOf("HBNU"), bold("当前 Wi-Fi 是 **HBNU**，已连接"))
    }

    @Test fun severalPairs() = assertEquals(listOf("A", "B"), bold("**A** and **B**"))

    @Test fun unpairedEmptyAndMultilineStayLiteral() {
        assertEquals("a ** b", formatAssistantText("a ** b").text)
        assertEquals("**** x", formatAssistantText("**** x").text)
        assertEquals("**a\nb**", formatAssistantText("**a\nb**").text)
        assertEquals(emptyList<String>(), bold("**a\nb**"))
    }

    @Test fun plainTextIsUntouched() = assertEquals("no marks here", formatAssistantText("no marks here").text)
}
