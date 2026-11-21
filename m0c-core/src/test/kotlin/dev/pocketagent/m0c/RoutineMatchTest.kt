package dev.pocketagent.m0c

import dev.pocketagent.routines.Routine
import dev.pocketagent.routines.RoutineMatch
import dev.pocketagent.routines.RoutineStep
import dev.pocketagent.routines.RoutineTarget
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W4b: which saved route a task should offer — decided without a model, before the first turn.
 *
 * The rule that matters: a route is only ever proposed for **its own app**, and a stale one is never proposed at all.
 * Offering a route that fails on its first step costs a run and teaches the owner not to trust the feature.
 */
class RoutineMatchTest {

    private fun route(
        id: String,
        name: String,
        app: String = "com.tencent.mm",
        failStreak: Int = 0,
        steps: Int = 2,
        updatedAt: Long = 1L,
    ) = Routine(
        id = id,
        name = name,
        appPackage = app,
        targetTitle = name,
        steps = List(steps) { RoutineStep("tap", RoutineTarget("", "按钮$it", null)) },
        params = emptyList(),
        failuresInARow = failStreak,
        createdAt = 1L,
        updatedAt = updatedAt,
    )

    @Test
    fun `a route in the task's app with matching words is proposed`() {
        val best = RoutineMatch.best(
            listOf(route("r1", "给联系人发消息")),
            task = "给妈妈发消息",
            pkg = "com.tencent.mm",
        )
        assertEquals("r1", best?.id)
    }

    @Test
    fun `a route recorded in another app is never proposed`() {
        val best = RoutineMatch.best(
            listOf(route("r1", "给联系人发消息", app = "com.taobao.taobao")),
            task = "给妈妈发消息",
            pkg = "com.tencent.mm",
        )
        assertNull(best, "a route cannot leave the app it was recorded in")
    }

    @Test
    fun `a stale route is not offered even when it matches perfectly`() {
        val best = RoutineMatch.best(
            listOf(route("r1", "给联系人发消息", failStreak = 2)),
            task = "给妈妈发消息",
            pkg = "com.tencent.mm",
        )
        assertNull(best, "two stops in a row is no longer a route")
    }

    @Test
    fun `a route about something else scores too low to be offered`() {
        val best = RoutineMatch.best(
            listOf(route("r1", "查看快递到哪了")),
            task = "发一条朋友圈",
            pkg = "com.tencent.mm",
        )
        assertNull(best, "unrelated words are not a reason to replay")
    }

    /** More shared terms wins. The score is Poki's raw count, so this is what the ranking actually promises. */
    @Test
    fun `the route that shares more words with the task wins`() {
        val ranked = RoutineMatch.ranked(
            listOf(route("exact", "查看快递"), route("partial", "查快递")),
            task = "查看快递到哪了",
            pkg = "com.tencent.mm",
        )
        assertEquals(listOf("exact", "partial"), ranked.map { it.id })
    }

    /**
     * Equal scores are broken by recency: two routes that fit equally well, and the newer one is the one that fits the
     * app as it is today. A short name and a long one score the same on shared terms — that is the raw-count rule, and
     * this test pins it rather than pretending the shorter name is worse.
     */
    @Test
    fun `equally good routes are ordered newest first`() {
        val ranked = RoutineMatch.ranked(
            listOf(
                route("old", "给联系人发消息", updatedAt = 1L),
                route("new", "给联系人发消息", updatedAt = 9L),
            ),
            task = "给妈妈发消息",
            pkg = "com.tencent.mm",
        )
        assertEquals(listOf("new", "old"), ranked.map { it.id })

        val tiedWithShortName = RoutineMatch.ranked(
            listOf(route("long", "给联系人发消息", updatedAt = 1L), route("short", "发消息", updatedAt = 9L)),
            task = "给妈妈发消息",
            pkg = "com.tencent.mm",
        )
        assertEquals(
            listOf("short", "long"),
            tiedWithShortName.map { it.id },
            "same shared-term count, so the newer route leads",
        )
    }

    @Test
    fun `a route with no steps or no app is not proposed`() {
        assertNull(
            RoutineMatch.best(listOf(route("r1", "发消息", steps = 0)), "发消息", "com.tencent.mm"),
            "a route that does nothing is not a route",
        )
        assertNull(
            RoutineMatch.best(listOf(route("r2", "发消息", app = "")), "发消息", ""),
            "no app means no scope, and no scope means no replay",
        )
    }

    @Test
    fun `task terms are Han bigrams and Latin words, with the noise removed`() {
        val terms = RoutineMatch.terms("帮我给妈妈发消息 send a message")
        assertTrue("妈妈" in terms, "a Han bigram is a term")
        assertTrue("消息" in terms)
        assertTrue("send" in terms)
        assertTrue("帮我" !in terms, "the words every task has are no evidence")
        assertTrue("a" !in terms)
    }

    /**
     * Bigrams are the tokenizer, so a character inside a run is not a term of its own ("份辣" is one). A Han run that is
     * a single character *is* the whole word and is kept.
     */
    @Test
    fun `a Han run of one character is a term and one inside a run is not`() {
        assertTrue("辣" in RoutineMatch.terms("辣，来一份"))
        val inRun = RoutineMatch.terms("点一份辣")
        assertFalse("辣" in inRun, "它在一串汉字里，双字切分给出的是 份辣")
        assertTrue("份辣" in inRun)
    }
}
