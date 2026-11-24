package dev.pocketagent.appui.i18n

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentLogic
import dev.pocketagent.agent.FixedTexts
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.ResourcesTexts
import dev.pocketagent.agent.TerminalMessage
import dev.pocketagent.agent.TextKey
import dev.pocketagent.agent.Texts
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * M1-i18n item 4: the agent module's sentences follow the phone's language.
 *
 * The point is not that `getString` works — it is that *no path falls back to a hard-coded* sentence. So each
 * locale is exercised through the same production entry point ([ResourcesTexts]) over every key, plus a walk of
 * the messages a demo run actually produces (`FakeAgentSession`: open → fill → approve → done, and the deny
 * path), checked for characters from the other language.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentLocaleGateTest {

    private fun contextFor(tag: String): Context {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val config = Configuration(base.resources.configuration)
        config.setLocale(Locale.forLanguageTag(tag))
        return base.createConfigurationContext(config)
    }

    private fun texts(tag: String): Texts = ResourcesTexts(contextFor(tag))

    /**
     * The arguments every key is rendered with.
     *
     * Four, because the weekly schedule sentence names days, a clock, a goal and the next run; the gate's question is
     * whether the *copy* is right (no Han in English, no key name shown), and a template with more placeholders than
     * arguments cannot answer it at all.
     */
    private val sampleArgs = arrayOf<Any?>("X", "Y", "Z", "W")

    /** What a "CJK character" means for this gate: Han script, the marks that only Chinese copy carries. */
    private fun hasCjk(text: String): Boolean = text.any { it.code in 0x4E00..0x9FFF || it.code in 0x3400..0x4DBF }

    /** 5560, 11-24: a reason whose sentence wanted an argument its caller never passed took the whole app down. */
    @Test
    fun everyHandbackReasonCanBeSaid() {
        for (tag in listOf("zh", "en")) for (reason in dev.pocketagent.agent.display.LoopHandback.entries) {
            val said = texts(tag).text(
                dev.pocketagent.agent.LoopOutcome.reasonKey(reason),
                *dev.pocketagent.agent.LoopOutcome.reasonArgs(reason, "App").toTypedArray(),
            )
            assertTrue("$tag $reason", said.isNotBlank() && '%' !in said)
        }
    }

    @Test
    fun englishCopyHasNoChinese() {
        val en = texts("en")
        val offenders = TextKey.entries.map { it to en.text(it, *sampleArgs) }.filter { (_, s) -> hasCjk(s) }
        assertTrue("keys still Chinese in English: ${offenders.map { it.first }}", offenders.isEmpty())
    }

    @Test
    fun chineseCopyIsNotTheEnglishOne() {
        // A key that fell back to `values-en` would read as English here. A proper noun ("M0 Inbox") is the same
        // in both languages and is not a fallback, so the rule is "differs from the English resource", not
        // "contains Chinese".
        val en = texts("en")
        val zh = texts("zh")
        // Product names are spelled the same in every language on purpose; anything else must differ.
        val properNouns = setOf(TextKey.DemoApp)
        val untranslated = TextKey.entries
            .filterNot { it in properNouns }
            .filter { key -> zh.text(key, *sampleArgs) == en.text(key, *sampleArgs) }
        assertTrue("keys that are not translated: $untranslated", untranslated.isEmpty())
        assertTrue("a proper noun is still spellable", properNouns.all { en.text(it, *sampleArgs).isNotBlank() })
    }

    @Test
    fun neitherLanguageShowsAKeyName() {
        // `getString` on a missing resource throws; on a *present* one it can still be the key's own name if
        // somebody wired it that way. The user must never read `agent_demo_title` or `DemoTitle`.
        for (tag in listOf("en", "zh")) {
            val t = texts(tag)
            for (key in TextKey.entries) {
                val shown = t.text(key, *sampleArgs)
                assertFalse("$tag shows the enum name for $key: $shown", shown.contains("TextKey") || shown.contains(key.name))
                assertFalse("$tag shows the resource name for $key: $shown", shown.contains("agent_"))
            }
        }
    }

    @Test
    fun theDemoRunSpeaksThePhoneLanguage() {
        // The messages a demo run really produces, not the keys: open → fill → approve, and the deny path.
        for (tag in listOf("en", "zh")) {
            val t = texts(tag)
            // The demo session speaks from its own coroutines; the test reads this after each step.
            val said: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
            val done = demoRun(t, said, approve = true)
            val denied = demoRun(t, said, approve = false)
            assertTrue("$tag said nothing", said.isNotEmpty())
            assertEquals(
                "an English run must not speak Chinese (and the reverse)",
                tag.startsWith("zh"),
                said.any { hasCjk(it) },
            )
            assertTrue("$tag: the approved path ends with a reply", done)
            assertTrue("$tag: the deny path ends with a reply", denied)
        }

        // Same rule for a fixed text the session defaults to when nothing is injected.
        for (tag in listOf("en", "zh")) {
            val session = dev.pocketagent.agent.FakeAgentSession(clock = { 1L }, texts = texts(tag))
            session.send("x"); session.next(); session.next(); session.next()
            session.allow()
            val replies = session.rows.filterIsInstance<dev.pocketagent.agent.Row.Assistant>().map { it.text }
            assertTrue("$tag: no reply", replies.isNotEmpty())
            assertEquals("$tag: replies in the wrong language: $replies", tag.startsWith("zh"), replies.any { hasCjk(it) })
        }
    }

    /** One demo run; returns whether it reached a reply at the end. */
    private fun demoRun(texts: Texts, said: MutableList<String>, approve: Boolean): Boolean {
        val session = dev.pocketagent.agent.FakeAgentSession(clock = { 1L }, texts = texts)
        session.send("x")
        session.next() // plan + task
        session.next(); session.next() // steps
        if (approve) session.allow() else session.deny()
        val replies = session.rows.filterIsInstance<dev.pocketagent.agent.Row.Assistant>().map { it.text }
        said.addAll(replies)
        val steps = session.rows.filterIsInstance<dev.pocketagent.agent.Row.Task>().flatMap { row -> row.steps.map { it.text } }
        said.addAll(steps)
        return replies.isNotEmpty()
    }

    @Test
    fun theTerminalKeysResolveInBothLanguages() {
        // The one place the key->resource mapping has branching logic: every key must resolve in both locales,
        // including the blocked-launch case, which is not a [TerminalMessage.Key] at all.
        for (tag in listOf("en", "zh")) {
            val t = texts(tag)
            val resolved = listOf(
                TerminalMessage.LaunchBlocked,
                AgentLogic.terminalMessage("COMPLETED", "", ""),
                AgentLogic.terminalMessage("STOPPED", "NOT_DISPATCHED", ""),
                AgentLogic.terminalMessage("STOPPED", "", ""),
                AgentLogic.terminalMessage("NEEDS_OWNER", "NOT_DISPATCHED", ""),
                AgentLogic.terminalMessage("NEEDS_OWNER", "", ""),
                AgentLogic.terminalMessage("FAILED", "NOT_DISPATCHED", ""),
                AgentLogic.terminalMessage("", "", ""),
                AgentLogic.terminalMessage("NEEDS_OWNER", "NOT_DISPATCHED", "body_equals_hint"),
            ).map { message ->
                when (message) {
                    TerminalMessage.LaunchBlocked -> t.text(TextKey.TargetLaunchBlocked)
                    is TerminalMessage.Key -> t.text(message.key)
                }
            }
            assertTrue("$tag: ${resolved.size} sentences", resolved.size == 9)
            assertTrue("$tag: an empty sentence", resolved.none { it.isBlank() })
        }
        // And the fixed fallback agrees with the English resources (it is the no-Android default).
        val en = texts("en")
        for (key in TextKey.entries) {
            assertEquals("en/$key", FixedTexts.text(key, *sampleArgs), en.text(key, *sampleArgs))
        }
    }

    private fun assertEquals(message: String, expected: Boolean, actual: Boolean) =
        org.junit.Assert.assertEquals(message, expected, actual)

    private fun assertEquals(message: String, expected: String, actual: String) =
        org.junit.Assert.assertEquals(message, expected, actual)
}
