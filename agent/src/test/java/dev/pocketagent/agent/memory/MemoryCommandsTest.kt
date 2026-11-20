package dev.pocketagent.agent.memory

import dev.pocketagent.memory.MemoryKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W4a: which sentences are memory requests, and — more importantly — which are not.
 *
 * The second half is the whole risk. A false positive turns an ordinary task into a stored string, so every
 * ambiguous case here has to answer "not a memory", and the task runs exactly as it did before this file existed.
 */
class MemoryCommandsTest {

    private fun remember(text: String): MemoryCommand.Remember? =
        MemoryCommands.parse(text) as? MemoryCommand.Remember

    private fun forget(text: String): MemoryCommand.Forget? =
        MemoryCommands.parse(text) as? MemoryCommand.Forget

    // --- storing ----------------------------------------------------------------------------------------

    @Test
    fun aRememberSentenceStoresWhatFollowsTheVerb() {
        val command = remember("记住我妈电话是 13812345678")
        assertEquals("我妈电话是 13812345678", command?.content)
        assertEquals("the whole sentence is kept as the quote", "记住我妈电话是 13812345678", command?.quote)
    }

    @Test
    fun politenessBeforeTheVerbStillCounts() {
        // 请/帮我/麻烦 are how people actually talk. The stored content must not keep the prefix.
        for (text in listOf(
            "请记住我妈电话是 13812345678",
            "帮我记住我妈电话是 13812345678",
            "麻烦记住我妈电话是 13812345678",
            "请帮我记住我妈电话是 13812345678",
        )) {
            assertEquals(text, "我妈电话是 13812345678", remember(text)?.content)
        }
    }

    @Test
    fun theLongestVerbMatchesFirst() {
        // 请帮我记住 must not leave 帮我 at the start of the stored content.
        assertEquals("我爱喝拿铁", remember("请帮我记住：我爱喝拿铁")?.content)
    }

    @Test
    fun aStandingPreferenceIsRecognisedAsOne() {
        // The words that mark it, not a model's judgement: 以后/默认/每次 are how a person states a rule.
        assertEquals(MemoryKind.Preference, remember("记住以后点外卖默认不要辣")?.kind)
        assertEquals(MemoryKind.Preference, remember("记住每次到家先把空调开到 26 度")?.kind)
        assertEquals(MemoryKind.Fact, remember("记住我妈电话是 13812345678")?.kind)
    }

    @Test
    fun trailingPunctuationAndParticlesAreNotContent() {
        assertEquals("我爱喝拿铁", remember("记住我爱喝拿铁。")?.content)
        assertEquals("我妈电话是 13812345678", remember("记住我妈电话是 13812345678啊")?.content)
        assertEquals("我爱喝拿铁", remember("记住：我爱喝拿铁")?.content)
    }

    @Test
    fun englishWorksToo() {
        assertEquals("my mum's number is 13812345678", remember("remember my mum's number is 13812345678")?.content)
        assertEquals(MemoryKind.Preference, remember("from now on, remember always order without chilli")?.kind)
    }

    // --- not a memory: the cases that matter --------------------------------------------------------------

    @Test
    fun aQuestionIsNotARequestToStore() {
        // 你记住了吗？ and 记住密码？ are asking; storing either would answer a different question.
        assertNull(MemoryCommands.parse("你记住我说的了吗？"))
        assertNull(MemoryCommands.parse("记住了吗"))
        assertNull(MemoryCommands.parse("记住密码？"))
    }

    @Test
    fun theVerbMustOpenTheSentence() {
        // An instruction that mentions remembering is still a task: 打开设置以后记得关掉 Wi-Fi is about Settings.
        assertNull(MemoryCommands.parse("打开设置以后记得关掉 Wi-Fi"))
        assertNull(MemoryCommands.parse("我记住了"))
        assertNull(MemoryCommands.parse("帮我打开设置，记住别点错"))
    }

    @Test
    fun anOrdinaryTaskIsLeftAlone() {
        // Every one of these becomes a task exactly as it did before W4a.
        for (text in listOf(
            "每天早上八点帮我看看天气",
            "打开设置看看 Wi-Fi",
            "给妈妈发消息说我晚点到",
            "点一份外卖",
            "忘了吗？我昨天说过",
        )) {
            assertNull("must stay a task: $text", MemoryCommands.parse(text))
        }
    }

    @Test
    fun aVerbWithNothingAfterItIsNotAMemory() {
        assertNull(MemoryCommands.parse("记住"))
        assertNull(MemoryCommands.parse("记住。"))
        assertNull(MemoryCommands.parse("记住啊"))
        assertNull(MemoryCommands.parse("记住吧"))
    }

    // --- forgetting -------------------------------------------------------------------------------------

    @Test
    fun aForgetSentenceNamesWhatToDrop() {
        assertEquals("我妈电话", forget("忘掉我妈电话")?.query)
        assertEquals("以后点外卖默认不要辣", forget("忘记以后点外卖默认不要辣")?.query)
        assertEquals("我妈电话", forget("请帮我忘记我妈电话")?.query)
        assertEquals("my mum's number", forget("forget my mum's number")?.query)
    }

    @Test
    fun aForgetWithNothingNamedAsksWhichOne() {
        // Deleting something at random would be worse than asking.
        val unnamed = MemoryCommands.parse("忘掉吧")
        assertTrue(unnamed is MemoryCommand.ForgetUnnamed)
        assertTrue(MemoryCommands.parse("忘掉啊") is MemoryCommand.ForgetUnnamed)
    }

    @Test
    fun theForgetQuoteIsTheWholeSentence() {
        assertEquals("忘掉我妈电话", forget("忘掉我妈电话")?.quote)
    }
}
