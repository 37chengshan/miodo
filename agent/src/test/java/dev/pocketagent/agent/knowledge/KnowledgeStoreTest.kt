package dev.pocketagent.agent.knowledge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The knowledge port: parsing, matching, and what a prompt actually receives.
 *
 * Every fixture is a small in-memory triple rather than the real asset tree, so the test says what it depends on.
 * The real catalogue is checked separately, because 36 files that fail to parse would otherwise look like a
 * clean run.
 */
class KnowledgeStoreTest {

    private class FakeSource(
        private val apps: Map<String, String>,
        private val refs: Map<String, List<String>> = emptyMap(),
    ) : ReferenceSource {
        override fun appIds() = apps.keys.toList()
        override fun readAppMd(id: String) = apps[id]
        override fun referenceNames(id: String) = refs[id].orEmpty()
        override fun readReference(id: String, name: String) = "reference $id/$name"
    }

    private val wechat = """
        ---
        name: wechat
        display: 微信
        packages: ["com.tencent.mm"]
        aliases: ["WeChat", "微信"]
        description: 聊天、朋友圈、支付
        ---
        ## 是什么
        微信是一款聊天软件。
    """.trimIndent()

    private val xhs = """
        ---
        name: xiaohongshu
        display: 小红书
        packages: ["com.xingin.xhs"]
        aliases: ["小红书", "XHS"]
        ---
        ## 是什么
        小红书是社区。
    """.trimIndent()

    private fun store() = KnowledgeStore.load(
        FakeSource(
            mapOf("wechat" to wechat, "xiaohongshu" to xhs),
            mapOf("wechat" to listOf("send-moments")),
        ),
    )

    @Test
    fun aHeaderParsesIntoFieldsAndTheBody() {
        val (meta, body) = FrontMatter.parse(wechat)
        assertEquals("wechat", meta["name"])
        assertEquals(listOf("com.tencent.mm"), meta["packages"])
        assertEquals(listOf("WeChat", "微信"), meta["aliases"])
        assertTrue("the body must not include the header: $body", body.startsWith("## 是什么"))
        assertFalse(body.contains("packages"))
    }

    @Test
    fun aDocumentWithoutAHeaderIsAllBody() {
        val (meta, body) = FrontMatter.parse("just text")
        assertTrue(meta.isEmpty())
        assertEquals("just text", body)
    }

    @Test
    fun aCommaInsideQuotesDoesNotSplitAList() {
        val (meta, _) = FrontMatter.parse("---\naliases: [\"a, b\", c]\n---\nbody")
        assertEquals(listOf("a, b", "c"), meta["aliases"])
    }

    @Test
    fun packagesMatchExactlyAndAliasesResolveToPackages() {
        val s = store()
        assertEquals("com.tencent.mm", s.byPackage("com.tencent.mm")?.packages?.first())
        assertEquals("com.xingin.xhs", s.packageFor("小红书"))
        assertEquals("com.tencent.mm", s.packageFor("WeChat"))
        // Case-insensitive, and trimmed: an owner typing a name should not be a lookup failure.
        assertEquals("com.tencent.mm", s.packageFor("  wechat "))
    }

    @Test
    fun anUnknownAppMatchesNothing() {
        val s = store()
        assertNull("a package we have no guide for", s.byPackage("com.example.nothing"))
        assertNull("a name we have no guide for", s.packageFor("不存在的应用"))
        assertNull(KnowledgePrompt.forTask(s, pkg = "com.example.nothing", nameOrAlias = null, language = "zh"))
    }

    @Test
    fun anEntryWithoutPackagesIsNotAnEntry() {
        // Nothing can ever select it, so keeping it would only make `all()` misleading.
        val s = KnowledgeStore.load(FakeSource(mapOf("broken" to "---\nname: broken\n---\nbody")))
        assertTrue(s.all().isEmpty())
    }

    @Test
    fun theSegmentCarriesTheBodyAndTheReferenceNames() {
        val segment = KnowledgePrompt.forTask(store(), pkg = "com.tencent.mm", nameOrAlias = null, language = "zh")
        assertNotNull(segment)
        segment!!
        assertTrue("the header marks the segment: $segment", segment.startsWith(KnowledgePrompt.HEADER))
        assertTrue("the guide text must be there", segment.contains("微信是一款聊天软件"))
        assertTrue("reference names are listed, not sent", segment.contains("send-moments"))
        assertFalse("a reference body must not be inlined", segment.contains("reference wechat/"))
        assertTrue("the screen must be said to win", segment.contains("屏幕为准"))
    }

    @Test
    fun theEnglishPromptSpeaksEnglish() {
        val segment = KnowledgePrompt.forTask(store(), pkg = "com.tencent.mm", nameOrAlias = null, language = "en")!!
        assertTrue(segment.contains("The screen takes precedence"))
        assertTrue("the English sentence about references", segment.contains("More detailed guides"))
    }

    @Test
    fun theSameEntryRendersTheSameBytesEveryTime() {
        // Providers cache on an unchanged prefix; a per-turn difference here would invalidate the whole prompt.
        val s = store()
        val a = KnowledgePrompt.forTask(s, "com.tencent.mm", null, "zh")
        val b = KnowledgePrompt.forTask(s, "com.tencent.mm", null, "zh")
        assertEquals("the segment must be byte-identical across calls", a, b)
    }

    @Test
    fun aLongBodyIsCutOnAParagraphBoundary() {
        val long = "---\npackages: [\"p\"]\n---\n" + (1..40).joinToString("\n") { "line $it of the guide" }
        val s = KnowledgeStore.load(FakeSource(mapOf("long" to long)))
        val segment = KnowledgePrompt.forEntry(s.byPackage("p"), "en", maxBodyChars = 200)!!
        assertTrue("the cut must be bounded: ${segment.length}", segment.length < 600)
        assertTrue("no half line should end the body", !segment.contains("line 1 of the guide\nline 12 of the gu"))
    }

    @Test
    fun anEntryWithNoBodyProducesNoSegment() {
        // A header with nothing under it is not knowledge; sending an empty section teaches the model it is noise.
        val s = KnowledgeStore.load(FakeSource(mapOf("empty" to "---\npackages: [\"p\"]\n---\n")))
        assertNull(KnowledgePrompt.forEntry(s.byPackage("p"), "zh"))
    }

    @Test
    fun theOwnerSentenceResolvesToTheMostSpecificApp() {
        val s = store()
        assertEquals("com.xingin.xhs", KnowledgePrompt.matchPackage(s, "帮我打开小红书看看"))
        assertEquals("com.tencent.mm", KnowledgePrompt.matchPackage(s, "在微信里发个消息"))
        assertNull(KnowledgePrompt.matchPackage(s, "打开计算器算一下"))
    }

    @Test
    fun thePromptBlockAppearsOnlyWhenThereIsKnowledge() {
        val withKnowledge = ModelPromptsForTest.displayLoop("en", "## What this app is\nsomething")
        assertTrue(withKnowledge.contains("## What this app is"))
        // And it is the tail: the fixed instructions come first, so the cached prefix is unchanged.
        assertTrue(withKnowledge.indexOf("one Android screen") < withKnowledge.indexOf("## What this app is"))

        val without = ModelPromptsForTest.displayLoop("en", null)
        assertFalse("an empty segment must add no bytes at all", without.endsWith("\n"))
        assertEquals(without, ModelPromptsForTest.displayLoop("en", ""))
    }
}

/** Reaches the two prompt builders without exposing them to production code. */
private object ModelPromptsForTest {
    fun displayLoop(language: String, knowledge: String?) =
        dev.pocketagent.agent.ModelPrompts.displayLoopSystem(language, knowledge)
}
