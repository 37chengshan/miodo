package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.wangzan101.mika.core.testing.TOOLS

class HistoryPrunerTest {
    private val big = """[{"ref":"@e1","name":"${"x".repeat(500)}"}]"""
    private val task = Message(Role.User, listOf(Part.Text("task")), Author.User)
    private fun obs(id: String) = listOf(
        Message(Role.Assistant, listOf(Part.ToolCall(id, "phone_observe", "{}")), Author.Mika),
        Message(Role.Tool, listOf(Part.ToolResult(id, """{"ok":true,"currentApp":"com.x","snapshotId":"s$id","elements":$big}""", false)), Author.Mika),
    )
    private fun tap(id: String) = listOf(
        Message(Role.Assistant, listOf(Part.ToolCall(id, "phone_tap", "{}")), Author.Mika),
        Message(Role.Tool, listOf(Part.ToolResult(id, """{"ok":true,"changed":true}""", false)), Author.Mika),
    )
    private fun act(id: String, sid: String) = listOf(
        Message(Role.Assistant, listOf(Part.ToolCall(id, "phone_tap", "{}")), Author.Mika),
        Message(Role.Tool, listOf(Part.ToolResult(id,
            """{"ok":true,"screen":{"snapshotId":"$sid","base":"x","full":false,"added":$big,"removed":[],"changed":[],"unchanged":3}}""", false)), Author.Mika),
    )
    private fun shot(id: Int) = Message(Role.User, listOf(Part.Text("screen"), Part.Image("AAAA", "image/jpeg", 580, 1280, screenshotId = id)), Author.Mika)

    /** [n] 次读屏往返。 */
    private fun observations(n: Int) = listOf(task) + (1..n).flatMap { obs("c$it") }
    private fun results(ms: List<Message>) = ms.flatMap { it.parts }.filterIsInstance<Part.ToolResult>()
    /** 线前留最近 2 次往返原样(压缩时用的线由 [ContextCompressor] 定,这里只测裁法)。 */
    private val cut = HistoryPruner.Cut(2)
    private fun full(ms: List<Message>) = results(ms).filter { "@e1" in it.content }.map { it.callId }

    @Test fun cutLineKeepsTheLastWindowRounds() {
        assertEquals(listOf(0, 0, 1, 2, 3), (1..5).map { cut.before(it) })
        assertEquals(listOf(0, 1, 2), (1..3).map { HistoryPruner.LAST.before(it) })
    }

    @Test fun beforeTheLineShrinksExceptLatestFullRead() {
        val h = observations(7)
        val out = HistoryPruner.prune(h, TOOLS, cut)
        // 线在第 5 次之后:c1–c4 裁掉,线前最近的全量 c5 和线后的 c6、c7 原样
        assertEquals(listOf("c5", "c6", "c7"), full(out))
        val first = results(out).first { it.callId == "c1" }.content
        assertTrue(HistoryPruner.OMITTED in first && "\"snapshotId\":\"sc1\"" in first && "\"currentApp\":\"com.x\"" in first)
        assertEquals(h.size, out.size)
        assertEquals(results(h).map { it.callId }, results(out).map { it.callId })
        // 原历史不变
        assertTrue("@e1" in results(h).first { it.callId == "c1" }.content)
    }

    @Test fun oldScreenDropsTreeAndOtherLargeStructuresNotJustElements() {
        val long = "x".repeat(500)
        val structured = listOf(
            Message(Role.Assistant, listOf(Part.ToolCall("structured", "phone_observe", "{}")), Author.Mika),
            Message(Role.Tool, listOf(Part.ToolResult("structured",
                """{"ok":true,"snapshotId":"old","elements":$big,"tree":[{"id":1,"nodes":[{"role":"TextView","text":"$long"}]}],"screenMap":{"rows":["$long"]}}""",
                false)), Author.Mika),
        )
        // c2 是线前保留的最近全屏,因此 structured 必须按旧界面缩短。
        val h = listOf(task) + structured + obs("c2") + (1..6).flatMap { tap("t$it") }
        val old = results(HistoryPruner.prune(h, TOOLS, cut)).single { it.callId == "structured" }.content
        assertTrue(old, "\"snapshotId\":\"old\"" in old && "\"ok\":true" in old)
        assertTrue(old, "\"elements\":\"${HistoryPruner.OMITTED}\"" in old)
        assertTrue(old, "\"tree\":\"${HistoryPruner.OMITTED}\"" in old)
        assertTrue(old, "\"screenMap\":\"${HistoryPruner.OMITTED}\"" in old)
        assertTrue("old tree/read-aid payload survived pruning", long !in old)
    }

    @Test fun oldSmallTableIsOmittedAtTheSamePressureBoundaryAsElements() {
        val packed = obs("p").map { m -> m.copy(parts = m.parts.map { p ->
            if (p is Part.ToolResult) p.copy(content = """{"ok":true,"snapshotId":"s1","elementTables":[{"columns":["ref"],"rows":[["@e1"]]}]}""") else p
        }) }
        val h = listOf(task) + packed + obs("latest") + (1..5).flatMap { tap("t$it") }
        val visible = results(HistoryPruner.prune(h, TOOLS, cut))
        assertTrue(HistoryPruner.OMITTED in visible.first().content)
        assertTrue("@e1" in visible[1].content)
    }

    @Test fun smallResultsAndHeadUntouched() {
        val h = listOf(task) + (1..8).flatMap { obs("c$it") + tap("t$it") }
        val out = HistoryPruner.prune(h, TOOLS, cut)
        assertEquals(results(h).filter { it.callId.startsWith("t") }, results(out).filter { it.callId.startsWith("t") })
        assertEquals(task, out[0])
        assertEquals(observations(2), HistoryPruner.prune(observations(2), TOOLS, cut))
    }

    @Test fun neverBreaksToolPairs() {
        for (n in 1..14) {
            val h = observations(n)
            val out = HistoryPruner.prune(h, TOOLS, cut)
            assertEquals(h.map { it.role }, out.map { it.role })
            assertEquals(results(h).map { it.callId }, results(out).map { it.callId })
            assertTrue(full(out).isNotEmpty())
        }
    }

    @Test fun nonScreenRoundsDoNotCountAgainstKeepRecentScreens() {
        // Speed-review P0-2: request_confirmation / web_search have no screen. Counting them as rounds pushed the
        // last visible frame out of the context precisely before the tap/search that needed its refs.
        val h = listOf(task) + obs("c1") + listOf(
            Message(Role.Assistant, listOf(Part.ToolCall("q", "request_confirmation", "{}")), Author.Mika),
            Message(Role.Tool, listOf(Part.ToolResult("q", """{"ok":true}""", false)), Author.Mika),
            Message(Role.Assistant, listOf(Part.ToolCall("w", "web_search", "{}")), Author.Mika),
            Message(Role.Tool, listOf(Part.ToolResult("w", """{"ok":true,"results":[]}""", false)), Author.Mika),
        )
        val out = HistoryPruner.pruneScreens(h, TOOLS, keepRecent = 1)
        val c1 = results(out).first { it.callId == "c1" }
        assertTrue("the only screen round must stay readable: ${c1.content.take(80)}", "@e1" in c1.content)
    }

    @Test fun incrementalScreenKeepsTheFullScreenItDependsOn() {
        // keepRecent = 1 keeps the post-action diff; its base full screen is older than the window but without it
        // the model only sees a handful of changed nodes instead of the page.
        val h = listOf(task) + obs("c1") + act("a1", "s-a1")
        val out = HistoryPruner.pruneScreens(h, TOOLS, keepRecent = 1)
        val base = results(out).first { it.callId == "c1" }
        assertTrue("the diff's base full screen must not be omitted: ${base.content.take(80)}", "@e1" in base.content)
        val diff = results(out).first { it.callId == "a1" }
        assertTrue("the retained diff itself stays intact: ${diff.content.take(80)}", "\"full\":false" in diff.content)
    }

    @Test fun shortenedScreenStillNamesItsSnapshotAndBase() {
        val h = listOf(task) + obs("c0") + act("a0", "s-old") + obs("c1") + act("a1", "s-new")
        val out = HistoryPruner.pruneScreens(h, TOOLS, keepRecent = 1)
        val old = results(out).first { it.callId == "a0" }
        assertTrue("older diff body is omitted: ${old.content.take(80)}", HistoryPruner.OMITTED in old.content)
        assertTrue("but its snapshot id survives: ${old.content.take(200)}", "\"snapshotId\":\"s-old\"" in old.content)
        assertTrue("and its base id survives", "\"base\":\"x\"" in old.content)
    }

    @Test fun transitiveDiffChainAndPriceComparisonKeepUpstreamFullBaseAndTwoScreens() {
        // Multi-hop diff chain: sc1 (full) -> d1 (diff base=sc1) -> d2 (diff base=d1)
        val hop1 = listOf(
            Message(Role.Assistant, listOf(Part.ToolCall("d1", "phone_tap", "{}")), Author.Mika),
            Message(Role.Tool, listOf(Part.ToolResult("d1",
                """{"ok":true,"screen":{"snapshotId":"sd1","screenshotId":41,"base":"sc1","full":false,"added":$big,"removed":[],"changed":[],"unchanged":2}}""", false)), Author.Mika),
        )
        val hop2 = listOf(
            Message(Role.Assistant, listOf(Part.ToolCall("d2", "phone_tap", "{}")), Author.Mika),
            Message(Role.Tool, listOf(Part.ToolResult("d2",
                """{"ok":true,"screen":{"snapshotId":"sd2","base":"sd1","full":false,"added":$big,"removed":[],"changed":[],"unchanged":2}}""", false)), Author.Mika),
        )
        val h = listOf(task) + obs("c1") + hop1 + hop2
        val out = HistoryPruner.pruneScreens(h, TOOLS, keepRecent = 1)
        assertTrue("transitive upstream full base c1 must stay intact", "@e1" in results(out).first { it.callId == "c1" }.content)
        assertTrue("intermediate diff d1 in chain must stay intact", "@e1" in results(out).first { it.callId == "d1" }.content)
        assertTrue("latest diff d2 must stay intact", "@e1" in results(out).first { it.callId == "d2" }.content)

        // When hop1 becomes old behind a fresh full screen, its omitted placeholder keeps screenshotId too.
        val afterNewFull = h + obs("c2")
        val prunedAfterFull = HistoryPruner.pruneScreens(afterNewFull, TOOLS, keepRecent = 1)
        val shrunkHop1 = results(prunedAfterFull).first { it.callId == "d1" }.content
        assertTrue("omitted screen keeps screenshotId: $shrunkHop1", "\"screenshotId\":41" in shrunkHop1)

        // Price-comparison scenario (keepRecent = COMPACT_KEEP_SCREENS = 2): Product A screen + non-screen round + Product B screen
        val prodA = listOf(
            Message(Role.Assistant, listOf(Part.ToolCall("pa", "phone_observe", "{}")), Author.Mika),
            Message(Role.Tool, listOf(Part.ToolResult("pa", """{"ok":true,"currentApp":"com.shop","snapshotId":"spa","elements":[{"ref":"@p1","name":"Product A ¥199"}]}""", false)), Author.Mika),
        )
        val prodB = listOf(
            Message(Role.Assistant, listOf(Part.ToolCall("pb", "phone_observe", "{}")), Author.Mika),
            Message(Role.Tool, listOf(Part.ToolResult("pb", """{"ok":true,"currentApp":"com.shop","snapshotId":"spb","elements":[{"ref":"@p2","name":"Product B ¥179"}]}""", false)), Author.Mika),
        )
        val nonScreen = listOf(
            Message(Role.Assistant, listOf(Part.ToolCall("nt", "load_tool_guide", "{}")), Author.Mika),
            Message(Role.Tool, listOf(Part.ToolResult("nt", """{"ok":true}""", false)), Author.Mika),
        )
        val cmpOut = HistoryPruner.pruneScreens(listOf(task) + obs("home") + prodA + nonScreen + prodB, TOOLS, keepRecent = ModelCaller.COMPACT_KEEP_SCREENS)
        assertTrue("home screen is pruned", HistoryPruner.OMITTED in results(cmpOut).first { it.callId == "home" }.content)
        assertTrue("Product A screen stays visible for price comparison", "Product A ¥199" in results(cmpOut).first { it.callId == "pa" }.content)
        assertTrue("Product B screen stays visible for price comparison", "Product B ¥179" in results(cmpOut).first { it.callId == "pb" }.content)
    }

    @Test fun diffChainKeepsItsBase() {
        val h = listOf(task) + obs("c1") + (1..6).flatMap { act("a$it", "d$it") }
        val r = results(HistoryPruner.prune(h, TOOLS, cut))
        // 线前最近的全量 c1 是差异的底,不裁;线前的差异裁掉(短字段留着),线后的原样
        assertTrue("@e1" in r.first { it.callId == "c1" }.content)
        val diffs = r.filter { it.callId.startsWith("a") }
        assertTrue(diffs.take(4).all { HistoryPruner.OMITTED in it.content && "@e1" !in it.content && "\"ok\":true" in it.content })
        assertTrue(diffs.drop(4).all { "@e1" in it.content })
        // 全量的 screen 结果也算全量读屏:线前最近的全量是 f,c1 照常裁
        val withFull = listOf(task) + obs("c1") +
            listOf(Message(Role.Assistant, listOf(Part.ToolCall("f", "phone_back", "{}")), Author.Mika),
                Message(Role.Tool, listOf(Part.ToolResult("f", """{"ok":true,"screen":{"snapshotId":"z","full":true,"elements":$big}}""", false)), Author.Mika)) +
            (1..5).flatMap { act("a$it", "d$it") }
        val r2 = results(HistoryPruner.prune(withFull, TOOLS, cut))
        assertTrue("@e1" !in r2.first { it.callId == "c1" }.content)
        assertTrue("@e1" in r2.first { it.callId == "f" }.content)
    }

    // 压缩时线之前的图换占位;平常只有图的张数超过服务商上限时才换
    @Test fun imagesDroppedBeforeTheLineAndAtTheProviderLimit() {
        val file = Message(Role.User, listOf(Part.Text("file"), Part.Image("BBBB", "image/jpeg")), Author.Mika)
        val h = listOf(task) + tap("t0") + file + (1..6).flatMap { tap("t$it") + shot(it) }
        fun ids(out: List<Message>) = out.flatMap { it.parts }.filterIsInstance<Part.Image>().map { it.screenshotId }
        assertEquals(h, HistoryPruner.limitImages(h, Int.MAX_VALUE))
        // 压缩:线在第 6 次往返之后,画面 1–5 换成可回看的占位,读到的图片文件换成省略
        val tight = HistoryPruner.prune(h, TOOLS, HistoryPruner.LAST)
        assertEquals(listOf<Int?>(6), ids(tight))
        val texts = tight.flatMap { it.parts }.filterIsInstance<Part.Text>().map { it.text }
        assertTrue((1..5).all { HistoryPruner.olderImage(it) in texts } && HistoryPruner.OMITTED_IMAGE in texts)
        // 服务商明确给出上限后,只从最早的助手画面开始换,留下最多 4 张
        assertEquals(listOf<Int?>(3, 4, 5, 6), ids(HistoryPruner.limitImages(h, 4)))
        val early = listOf(task) + tap("t0") + file + (1..5).flatMap { tap("t$it") + shot(it) }
        assertEquals(listOf<Int?>(2, 3, 4, 5), ids(HistoryPruner.limitImages(early, 4)))
    }

    // 缩短按结果里读到的观察是什么样的东西,缩短后留着结局和观察编号
    @Test fun shrinksByObservationFormAndKeepsOutcomeAndObsIds() {
        fun round(id: String, tool: String, content: String, form: com.wangzan101.mika.core.observation.ObsForm, obsId: Int) = listOf(
            Message(Role.Assistant, listOf(Part.ToolCall(id, tool, "{}")), Author.Mika),
            Message(Role.Tool, listOf(Part.ToolResult(id, content, false, listOf(com.wangzan101.mika.core.observation.ReadTag(obsId, form)))), Author.Mika),
        )
        val long = "x".repeat(5000)
        val h = listOf(task) +
            round("i", "phone_launch_app", """{"ok":true,"currentApp":"com.x","note":"${"y".repeat(400)}"}""", com.wangzan101.mika.core.observation.ObsForm.Interface, 1) +
            round("p", "web_read_page", """{"ok":true,"url":"https://a.example.com/","text":"$long"}""", com.wangzan101.mika.core.observation.ObsForm.Page, 2) +
            round("s", "web_read_page", """{"ok":true,"url":"https://a.example.com/","text":"短的正文"}""", com.wangzan101.mika.core.observation.ObsForm.Page, 3) +
            round("m", "memory_search", """{"ok":true,"memories":[{"content":"$long"}]}""", com.wangzan101.mika.core.observation.ObsForm.UserSaid, 4) +
            round("c", "run_command", """{"ok":false,"error":"exit_nonzero","message":"命令失败","exitCode":2,"output":"$long"}""", com.wangzan101.mika.core.observation.ObsForm.Command, 5) +
            (1..6).flatMap { tap("t$it") }
        val rs = results(HistoryPruner.prune(h, TOOLS, cut)).associateBy { it.callId }
        // 界面状态一律缩短;页面、命令输出只在大时缩短;用户说的不缩
        assertTrue(HistoryPruner.OMITTED in rs["i"]!!.content && "\"obsIds\":[1]" in rs["i"]!!.content && "\"currentApp\":\"com.x\"" in rs["i"]!!.content)
        assertTrue(HistoryPruner.OMITTED_READ in rs["p"]!!.content && "\"obsIds\":[2]" in rs["p"]!!.content && "https://a.example.com/" in rs["p"]!!.content)
        assertTrue("短的正文" in rs["s"]!!.content && "obsIds" !in rs["s"]!!.content)
        assertTrue(long in rs["m"]!!.content)
        val c = rs["c"]!!.content
        assertTrue(c, "\"ok\":false" in c && "\"error\":\"exit_nonzero\"" in c && "命令失败" in c && "\"exitCode\":2" in c && "\"obsIds\":[5]" in c && long !in c)
    }

    @Test fun userMessagesNeverPruned() {
        val photo = Message(Role.User, listOf(Part.Text("就按这张图找"), Part.Image("CCCC", screenshotId = 9)), Author.User)
        val h = listOf(task) + tap("t0") + photo + (1..6).flatMap { tap("t$it") }
        assertTrue(photo in HistoryPruner.prune(h, TOOLS, cut))
        val withFrames = h + shot(10) + shot(11)
        assertTrue(photo in HistoryPruner.limitImages(withFrames, 1))
    }

    @Test fun recallBeforeTheLineLosesElementText() {
        val text = "x".repeat(500)
        val recall = listOf(
            Message(Role.Assistant, listOf(Part.ToolCall("r1", "view_past_screens", """{"ids":[1]}""")), Author.Mika),
            Message(Role.Tool, listOf(Part.ToolResult("r1", """{"ok":true,"screenshots":[{"id":1,"step":1,"app":"com.x","elementsText":"$text"}]}""", false)), Author.Mika),
        )
        val old = results(HistoryPruner.prune(obs("c1") + recall + (2..6).flatMap { obs("c$it") }, TOOLS, cut)).first { it.callId == "r1" }.content
        assertTrue(old, HistoryPruner.OMITTED in old && text !in old && "\"id\":1" in old)
        val recent = (1..6).flatMap { obs("c$it") } + recall
        assertTrue(text in results(HistoryPruner.prune(recent, TOOLS, cut)).first { it.callId == "r1" }.content)
    }

    @Test fun omittedPlaceholderIsNotCountedAsVisibleAndOldRuntimeStateIsStripped() {
        val rt1 = Part.Text(ContextBuilder.envelope(ContextKind.RuntimeState, "runtime", "Step: 1 of at most 60"))
        val rt2 = Part.Text(ContextBuilder.envelope(ContextKind.RuntimeState, "runtime", "Step: 2 of at most 60"))
        val rt3 = Part.Text(ContextBuilder.envelope(ContextKind.RuntimeState, "runtime", "Step: 3 of at most 60"))
        val userWithRt = Message(Role.User, listOf(Part.Text("查看设置"), rt1), Author.User)
        val r1 = listOf(
            Message(Role.Assistant, listOf(Part.ToolCall("c1", "phone_observe", "{}")), Author.Mika),
            Message(Role.Tool, listOf(Part.ToolResult("c1", """{"ok":true,"currentApp":"com.x","snapshotId":"p1","elements":$big}""", false), rt2), Author.Mika),
        )
        val d1 = listOf(
            Message(Role.Assistant, listOf(Part.ToolCall("d1", "phone_tap", "{}")), Author.Mika),
            Message(Role.Tool, listOf(Part.ToolResult("d1", """{"ok":true,"screen":{"snapshotId":"p2","base":"p1","full":false,"added":$big,"removed":[],"changed":[],"unchanged":1}}""", false)), Author.Mika),
        )
        val r2 = listOf(
            Message(Role.Assistant, listOf(Part.ToolCall("c2", "phone_observe", "{}")), Author.Mika),
            Message(Role.Tool, listOf(Part.ToolResult("c2", """{"ok":true,"currentApp":"com.x","snapshotId":"p3","elements":$big}""", false), rt3), Author.Mika),
        )
        val out = HistoryPruner.pruneScreens(listOf(userWithRt) + r1 + d1 + r2, TOOLS, keepRecent = 1)
        assertEquals("only retained screen p3 is visible", setOf("p3"), visibleReads(out))
        assertEquals("user text kept while stale runtime_state stripped", listOf(Part.Text("查看设置")), out[0].parts)
        val allText = out.flatMap { it.parts }.filterIsInstance<Part.Text>().map { it.text }
        assertTrue("old runtime_state stripped before cut line", allText.none { "Step: 1 " in it || "Step: 2 " in it })
        assertTrue("latest runtime_state kept", allText.any { "Step: 3 " in it })
    }
}
