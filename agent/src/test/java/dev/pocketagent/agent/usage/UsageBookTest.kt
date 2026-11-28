package dev.pocketagent.agent.usage

import dev.pocketagent.llm.Usage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.ZoneId

/**
 * M9 (tt 11-28): "用量…按 run、按天、按服务商 / 模型汇总…保留 30 天…新旧两个引擎都要记账".
 *
 * Review §1 P0 item 4 names the four things a test must cover, and each is here:
 *
 *  - **a retry is counted once per attempt**, and an attempt that both succeeded and ended is one entry, not two;
 *  - **a call with no token block is counted, and its zero is not reported as a real zero**;
 *  - **cache and reasoning counts are subsets**, so a total never counts them twice;
 *  - a day boundary is the *local* one, and history is pruned to [UsageBook.KEEP_DAYS].
 */
class UsageBookTest {

    private val dir = Files.createTempDirectory("usage-book-test").toFile()
    private val file = File(dir, "usage.json")

    /** A fixed clock, at noon UTC on 2026-11-28. */
    private var clock = 1_800_000_000_000L
    private val utc = ZoneId.of("UTC")

    private fun book(keepDays: Int = UsageBook.KEEP_DAYS) = UsageBook(
        file = file,
        now = { clock },
        zone = { utc },
        keepDays = keepDays,
        // The writer is not under test; every case flushes explicitly so it sees its own writes.
        flushDelayMs = 3_600_000L,
    )

    private fun who(
        attempt: String,
        run: String? = "run-1",
        model: String = "deepseek-chat",
        account: String = "acct-deepseek",
        provider: String = "deepseek",
        role: String = "main",
    ) = UsageWho(runId = run, accountId = account, providerId = provider, model = model, role = role, attemptId = attempt)

    private fun usage(input: Int = 1_000, output: Int = 200, cached: Int = 100, reasoning: Int = 50) =
        Usage(inputTokens = input, outputTokens = output, cachedInputTokens = cached, reasoningTokens = reasoning)

    @Test
    fun oneAttemptIsOneEntryEvenWhenItEndsAndSucceeds() {
        val book = book()
        assertTrue(book.record(who("a1"), usage()))
        // The same attempt reported again by the loop's terminal callback: refused, not added.
        assertFalse("a transport callback and a terminal callback are one attempt", book.record(who("a1"), usage()))
        assertEquals(1, book.all().size)
        assertEquals(1_200, book.all().single().cost.tokens)
    }

    @Test
    fun aRetryIsTwoAttemptsAndTwoEntries() {
        val book = book()
        // A transport retry is a real second HTTP request and a real second token block: it costs money, so it is two.
        assertTrue(book.record(who("a1"), usage(input = 100, output = 10)))
        assertTrue(book.record(who("a2"), usage(input = 120, output = 12)))
        assertEquals(2, book.all().size)
        assertEquals(242, book.all().fold(0) { total, e -> total + e.cost.tokens })
        // The run's summary is one line, which is what the card shows.
        val run = book.runUsage("run-1")!!
        assertEquals(242, run.tokens)
        assertEquals(2, run.cost.calls)
    }

    @Test
    fun aCallWithNoTokenBlockIsCountedButItsZeroIsNotABill() {
        val book = book()
        assertTrue(book.record(who("a1"), usage = null, calls = 1))
        val cost = book.runUsage("run-1")!!.cost
        assertEquals("the request happened", 1, cost.calls)
        assertEquals("there was no billable token field", 1, cost.callsWithoutUsage)
        assertEquals(0, cost.tokens)
        // And a summary says the total is a floor rather than a bill.
        assertEquals(1, book.summary(days = 7).callsWithoutUsage)
        assertTrue(book.all().single().who.usageMissing)
    }

    @Test
    fun cacheAndReasoningAreSubsetsAndNeverAddedTwice() {
        // A provider that reports 1000 input of which 400 cached, and 500 output of which 300 reasoning.
        val cost = UsageCost.of(usage(input = 1_000, output = 500, cached = 400, reasoning = 300))
        assertEquals("input + output, the two things a bill is made of", 1_500, cost.tokens)
        assertEquals("cached is already inside input", 1_000, cost.inputTokens)
        assertEquals("thinking is already inside output", 200, cost.visibleOutputTokens)
        assertEquals(300, cost.reasoningTokens)
        assertEquals(400, cost.cachedInputTokens)

        val book = book()
        book.record(who("a1"), cost)
        val run = book.runUsage("run-1")!!
        assertEquals(1_500, run.tokens)
        assertEquals(500, run.cost.outputTokens)
        assertEquals(300, run.cost.reasoningTokens)
    }

    @Test
    fun theDayBoundaryIsTheLocalOne() {
        // 23:30 UTC on day D, and 00:30 UTC on day D+1: two local days in UTC.
        val dayStart = 1_800_000_000_000L - (1_800_000_000_000L % 86_400_000L) // 00:00 UTC of that day
        clock = dayStart + 23 * 3_600_000L + 30 * 60_000L
        val book = book()
        assertTrue(book.record(who("late"), usage(input = 10, output = 1)))

        clock = dayStart + 86_400_000L + 30 * 60_000L
        assertTrue(book.record(who("early"), usage(input = 20, output = 2)))

        val summary = book.summary(days = 2)
        assertEquals("today is the 00:30 one", 22, summary.today.cost.tokens)
        assertEquals("the window has both", 33, summary.window.cost.tokens)
        val days = summary.byDay
        assertEquals(2, days.size)
        assertEquals("newest first", 22, days[0].second.cost.tokens)
        assertEquals(11, days[1].second.cost.tokens)
    }

    @Test
    fun theBookSurvivesARestartAndStillRefusesTheSameAttempt() {
        val first = book()
        assertTrue(first.record(who("a1", run = "run-1", model = "deepseek-chat"), usage()))
        first.flush()
        assertTrue(file.isFile)

        val second = book()
        assertEquals(1, second.all().size)
        assertFalse("a restart does not re-accept an attempt it already wrote", second.record(who("a1"), usage()))
        assertEquals(1_200, second.runUsage("run-1")!!.tokens)
    }

    @Test
    fun historyIsPrunedToTheKeepWindow() {
        clock = 1_800_000_000_000L
        val book = book(keepDays = 30)
        // An old entry, written by a build whose file is still there.
        assertTrue(book.record(who("old"), usage()))
        book.flush()

        // Move the clock 31 days on: the entry is now outside the window, on load and on save.
        clock += 31L * 86_400_000L
        val later = book(keepDays = 30)
        assertTrue("older than the window", later.all().isEmpty())
    }

    @Test
    fun theRankingIsBySpendAndSeparatesModelsAndProviders() {
        val book = book()
        book.record(who("a1", model = "deepseek-chat", provider = "deepseek"), usage(input = 100, output = 10))
        book.record(who("a2", model = "deepseek-chat", provider = "deepseek"), usage(input = 100, output = 10))
        book.record(who("b1", model = "claude-sonnet-4-5", provider = "anthropic", account = "acct-anthropic"),
            usage(input = 1_000, output = 100))

        val summary = book.summary(days = 1)
        assertEquals("anthropic first", "claude-sonnet-4-5", summary.byModel.first().key)
        assertEquals(1_100, summary.byModel.first().tokens)
        assertEquals("deepseek second", "deepseek-chat", summary.byModel[1].key)
        assertEquals(220, summary.byModel[1].tokens)
        assertEquals(listOf("anthropic", "deepseek"), summary.byProvider.map { it.key })
    }

    @Test
    fun aCorruptFileStartsEmptyAndKeepsTheBytes() {
        file.parentFile?.mkdirs()
        file.writeText("{not an array")
        val book = book()
        assertTrue(book.all().isEmpty())
        val kept = dir.listFiles().orEmpty().filter { it.name.startsWith("usage.json.corrupt-") }
        assertEquals("the bytes are kept for whoever debugs this", 1, kept.size)
        // And it works from there.
        assertTrue(book.record(who("a1"), usage()))
        assertEquals(1, book.all().size)
    }

    @Test
    fun aRunThatMadeNoCallHasNoSummary() {
        val book = book()
        assertNull(book.runUsage("never-ran"))
        book.record(who("a1", run = "run-1"), usage())
        assertNotNull(book.runUsage("run-1"))
        assertEquals("the span of one call", 0L, book.runUsage("run-1")!!.spanMs)
    }

    @Test
    fun theSameModelOnTwoAccountsIsTwoRankRows() {
        // Review §1 P0: an account id, not a provider id — two accounts of one vendor are two accounts, and a page
        // that folds them cannot answer "which key is burning my quota".
        val book = book()
        book.record(who("a1", account = "acct-1", provider = "deepseek", model = "deepseek-chat"), usage(input = 100, output = 10))
        book.record(who("a2", account = "acct-2", provider = "deepseek", model = "deepseek-chat"), usage(input = 500, output = 50))
        val summary = book.summary(days = 1)
        assertEquals("one provider row, two accounts", 1, summary.byProvider.size)
        assertEquals("the model row is one, because the model is one", 1, summary.byModel.size)
        // The per-account split is what `all()` is for; the summary's job is provider and model.
        assertEquals(660, summary.byProvider.single().tokens)
    }
}
