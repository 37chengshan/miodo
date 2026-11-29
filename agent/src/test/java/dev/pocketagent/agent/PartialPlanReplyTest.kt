package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * C1: what may be shown from a reply that is still arriving.
 *
 * The old engine's plan request answers in **one JSON object** — `{"reply":"…"}`, `{"clarify":"…"}`, or a task —
 * so the visible answer is a field of a document that is half-written. Showing the raw prefix would print braces and
 * keys at the owner; showing nothing until the end is the defect this task exists to fix.
 *
 * The rules, in the order they matter:
 *
 *  - **only a `reply`/`clarify` document has visible text.** A task's JSON is never an answer, and a fragment of it
 *    that happens to contain letters must not be published as one.
 *  - **the escape sequence is completed before the value is shown** — a half-arrived `\u4f60` is not yet a character,
 *    and rendering its middle would print the escape itself.
 *  - **a closing quote means the value is whole**; the rest of the document cannot change it.
 */
class PartialPlanReplyTest {

    @Test fun planningProgressOnlyReadsItsOwnRootField() {
        assertNull(PartialPlanThought.visible("Title: metadata"))
        assertNull(PartialPlanThought.visible("""{"title":"metadata","meta":{"thought":"metadata"}}"""))
        assertNull(PartialPlanThought.visible("""{"reply":"quoted \"thought\":\"metadata\""}"""))
        assertEquals("Read Wi-Fi", PartialPlanThought.visible("""{"meta":{"thought":"metadata"},"thought":"Read Wi-Fi"}"""))
        assertEquals("second", PartialPlanThought.visible("""{"thought":"first","meta":{"thought":"metadata"},"thought":"second"}"""))
        assertEquals("Explain Title:", PartialPlanThought.visible("""{"thought":"Explain Title:"}"""))
        assertEquals("😀", PartialPlanThought.visible("""{"thought":"\ud83d\ude00"}"""))
        assertEquals("a", PartialPlanThought.visible("""{"thought":"a\u4f"""))
    }

    private fun visible(text: String) = PartialPlanReply.visible(text)

    @Test
    fun nothingIsVisibleBeforeTheKeyIsComplete() {
        for (prefix in listOf("", "{", "{\"", "{\"rep", "{\"reply", "{\"reply\"", "{\"reply\":", "{\"reply\":\"")) {
            assertNull(prefix, visible(prefix))
        }
    }

    @Test
    fun theReplyTextGrowsAsTheValueArrives() {
        assertEquals("", visible("{\"reply\":\"\""))
        assertEquals("你", visible("{\"reply\":\"你"))
        assertEquals("你好", visible("{\"reply\":\"你好"))
        assertEquals("你好，", visible("{\"reply\":\"你好，"))
        assertEquals("你好，世界", visible("{\"reply\":\"你好，世界\""))
    }

    @Test
    fun aClarifyingQuestionStreamsTheSameWay() {
        assertEquals("要发给谁", visible("{\"clarify\":\"要发给谁"))
        assertEquals("要发给谁？", visible("{\"clarify\":\"要发给谁？\"}"))
    }

    @Test
    fun aTaskDocumentIsNeverVisibleText() {
        for (prefix in listOf(
            "{\"title\":\"发消息\"",
            "{\"title\":\"发消息\",\"app\":\"微信\"",
            "{\"steps\":[\"打开微信\"]",
            "{\"settings\":{\"theme\":\"dark\"",
        )) {
            assertNull(prefix, visible(prefix))
        }
    }

    @Test
    fun aKeyThatIsOnlyAPrefixOfTheWantedOneIsNotIt() {
        assertNull("a longer member name", visible("{\"replies\":\"x"))
        assertNull("a longer member name", visible("{\"clarifies\":\"x"))
        // A nested answer is still the answer: `PlannerJson.parse` unwraps one `plan` level, and the readers here are
        // depth-blind for the same reason — the words are what the owner will read either way.
        assertEquals("x", visible("{\"plan\":{\"reply\":\"x"))
    }

    @Test
    fun escapesAreShownOnlyOnceTheyAreWhole() {
        assertEquals("你好", visible("{\"reply\":\"\\u4f60\\u597d"))
        // Half an escape is not a character yet, and printing it would show the backslash.
        assertEquals("你", visible("{\"reply\":\"\\u4f60\\u59"))
        assertEquals("a\nb", visible("{\"reply\":\"a\\nb"))
        assertEquals("a\"b", visible("{\"reply\":\"a\\\"b"))
        assertEquals("a\\", visible("{\"reply\":\"a\\\\"))
    }

    @Test
    fun aSurrogatePairIsNeverSplit() {
        // 😀 is one code point, two UTF-16 units, four bytes of `\u`-escaped JSON.
        assertEquals("笑😀", visible("{\"reply\":\"笑\\ud83d\\ude00"))
        assertEquals("笑", visible("{\"reply\":\"笑\\ud83d"))
    }

    @Test
    fun aFencedDocumentIsReadLikeABareOne() {
        for (open in listOf("```json\n", "```json\r\n", "```\n")) {
            assertEquals("在", visible(open + "{\"reply\":\"在"))
        }
        // A fence whose line has not ended yet has no body: nothing to show rather than the fence text.
        assertNull(visible("  ```json  {\"reply\":\"在"))
        assertEquals("在", visible("  ```json\n{\"reply\":\"在"))
    }

    @Test
    fun leadingWhitespaceAndBomDoNotHideTheDocument() {
        assertEquals("在", visible("\n\n  {\"reply\":\"在"))
        assertEquals("在", visible("\uFEFF{\"reply\":\"在"))
    }

    @Test
    fun theLastReplyFieldWinsIfTheModelRepeatsItself() {
        // Not something a good model does, but a visible answer must never be an earlier draft of the same field.
        assertEquals("第二版", visible("{\"reply\":\"第一版\",\"reply\":\"第二版"))
    }
}
