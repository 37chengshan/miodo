package dev.pocketagent.agent

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * M1-i18n item 5: no user-facing sentence may be hard-coded in the agent module.
 *
 * The rule is cheap to check mechanically and expensive to notice by hand (a single Chinese sentence in an
 * English build is invisible until someone runs that path). This walks the module's own sources and fails on a
 * CJK *string literal* — not comments, not log tags, not test sources.
 */
class NoHardCodedCopyTest {

    private val sourceRoot = java.io.File("src/main/java")

    /**
     * Files that may hold CJK literals, each for a stated reason.
     *
     * [ModelPrompts] is the only one: its sentences are *arguments to the model*, not copy. Translating them
     * would change what the model does rather than which language the app speaks — the Chinese line there is the
     * measured instruction that makes a reasoning model answer in Chinese, and it is chosen by the phone's
     * locale on purpose. Keeping them out of `res/values` is the point of this exemption, not a shortcut around
     * it: everything else in the module is still scanned.
     */
    private val exemptFiles = setOf(
        "ModelPrompts.kt",
        // The knowledge segment is *arguments to the model*, exactly like ModelPrompts: it tells the model what
        // an app is, and translating it would change what the model does rather than which language the app
        // speaks. The guide text it wraps is English markdown from the upstream catalogue, which no translation
        // layer could meaningfully touch either.
        "KnowledgePrompt.kt",
        // App *names*, not copy: "饿了么" is the string a person says and the string the phone's launcher shows.
        // Translating the table would make it stop matching what the owner typed, which is the entire function.
        "KnownApps.kt",
        // Provider *names* as the services themselves spell them: 智谱 GLM, 百炼 DashScope, 硅基流动. These are what
        // the owner will search for and what the provider calls itself; translating them would make the list harder
        // to read, not easier. The sentences around them live in res/values.
        "ProviderCatalog.kt",
        // The words a *memory request* is recognised by: 记住 / remember and their politeness prefixes. They are
        // matched against what the owner typed, so translating them changes which sentences the feature sees, not
        // which language the app speaks — the same rule as KnownApps. The parsing *logic* is in MemoryCommands.kt,
        // which is still scanned.
        "MemoryWords.kt",
        // AUTO-STALL: the words that answer "may I run this on your screen?". Matched against what the owner
        // typed, so translating them would stop the recogniser working in the language it was written for —
        // the same rule as MemoryWords. The logic that uses them (EngineSession) is still scanned.
        "ConfirmWords.kt",
        // The structured-summary template and its cue words are *arguments to the model* and matching vocabulary,
        // exactly like ModelPrompts/MemoryWords: the sentences tell the model how to format a comparison and never
        // appear on screen; the cue tables decide which tasks are summaries by comparing them to the owner's words.
        "StructuredSummaryPrompt.kt",
    )

    /** A single line may be waived inline, with the reason written next to it. */
    private val allow = listOf(
        "// i18n-allow:",
    )

    @Test
    fun everyUserFacingSentenceComesFromResources() {
        assertTrue("source root ${sourceRoot.absolutePath} missing", sourceRoot.isDirectory)
        val offenders = ArrayList<String>()
        sourceRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            if (file.name in exemptFiles) return@forEach
            file.readLines().forEachIndexed { index, line ->
                if (allow.any { line.contains(it) }) return@forEachIndexed
                val code = line.substringBefore("//")
                if (hasCjkLiteral(code)) offenders += "${file.path}:${index + 1}: ${line.trim()}"
            }
        }
        if (offenders.isNotEmpty()) {
            fail(
                "hard-coded user-facing text in the agent module (use a TextKey + res/values):\n" +
                    offenders.joinToString("\n"),
            )
        }
    }

    /** A quoted literal (not a comment) that contains a CJK character. */
    private fun hasCjkLiteral(code: String): Boolean {
        val literal = Regex("\"([^\"\\\\]|\\\\.)*\"").findAll(code).map { it.value }
        return literal.any { chunk -> chunk.any { it.code in 0x4E00..0x9FFF || it.code in 0x3400..0x4DBF } }
    }

    /**
     * The other half: every [TextKey] has a resource in both languages.
     *
     * Read as files rather than through a `Context` so the check runs without Android, and so a key that lost
     * its translation is named by the test rather than by a phone in the wrong language.
     */
    @Test
    fun everyKeyIsTranslatedInBothLanguages() {
        val zh = java.io.File("src/main/res/values/strings.xml").readText()
        val en = java.io.File("src/main/res/values-en/strings.xml").readText()
        val missing = ArrayList<String>()
        for (key in TextKey.entries) {
            val name = key.resourceName()
            if (!zh.contains("name=\"$name\"")) missing += "values/$name"
            if (!en.contains("name=\"$name\"")) missing += "values-en/$name"
        }
        assertTrue("missing translations: $missing", missing.isEmpty())
    }
}
