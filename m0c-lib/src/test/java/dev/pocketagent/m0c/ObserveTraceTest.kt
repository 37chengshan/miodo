/*
 * The alignment file itself: one line per observation, the three stages on it, rotation at the ceiling, never throwing.
 *
 * A diagnostic that silently loses lines, or that breaks a run when the disk is full, is worse than none: the whole
 * point (loop/evidence/2026-11-27-jd-m6mini) is answering "which stage lost the node" *after* the fact, on a phone
 * nobody is attached to.
 */
package dev.pocketagent.m0c

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ObserveTraceTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun node(
        path: String,
        outcome: Outcome,
        visible: Boolean = true,
    ) = TraceNode(
        path = path,
        depth = 1,
        childCount = 0,
        role = "other",
        pkg = "com.jingdong.app.mall",
        viewId = "com.jingdong.app.mall:id/bjg".takeIf { path == "0.3.0" },
        text = null,
        description = "搜索栏".takeIf { path == "0.3.0" },
        hint = null,
        visible = visible,
        bounds = "0,297,1260,418",
        clickable = false,
        scrollable = false,
        outcome = when (outcome) {
            is Outcome.Kept -> "kept:${outcome.ref}:${outcome.because.wire}"
            is Outcome.Dropped -> "dropped:${outcome.reason.wire}"
        },
    )

    private fun record(
        displayId: Int = 4,
        leaseId: String? = "lease-1",
        source: String = "tree",
        nodes: List<TraceNode> = listOf(
            node("0.3.0", Outcome.Dropped(DropReason.NO_LABEL_NOT_ACTIONABLE)),
            node("0.3.0.0.0.0.1.1", Outcome.Kept("path:42:0.3.0.0.0.0.1.1", KeptBecause.ANONYMOUS_INTERACTIVE)),
        ),
        filtered: List<String> = listOf("--- [n0-x] other: 可口可乐330ml24瓶", "- (not actionable) other: 搜索栏"),
        prompt: String? = null,
    ) = ObserveTraceRecord(
        runId = "run-1",
        taskId = "task",
        epoch = 3L,
        displayId = displayId,
        leaseId = leaseId,
        windowId = 42,
        pkg = "com.jingdong.app.mall",
        windowSource = "windowsOnAllDisplays",
        incarnation = "lease",
        generation = 7L,
        contentVersion = 7L,
        capturedAt = 1_700_000_000_000L,
        nodes = nodes,
        filtered = filtered,
        prompt = prompt,
        source = source,
        truncated = false,
        captureNote = "ok",
        windowInventory = listOf("w42:com.jingdong.app.mall", "w43:com.android.systemui"),
    )

    @Test
    fun theThreeStagesAreOneLine() {
        val file = File(temp.root, "observe-trace.jsonl")
        val trace = ObserveTrace(file)
        trace.write(record(prompt = "已做过的：\n  1. 打开京东\n现在屏幕上显示：\n- (not actionable) other: 搜索栏"))
        val line = file.readLines().single()
        assertEquals("one observation is one line, whatever is in it", 1, file.readLines().count { it.isNotBlank() })
        assertTrue("the raw stage carries every node with its verdict", line.contains("\"outcome\":\"dropped:no_label_not_actionable\""))
        assertTrue("and the kept one names its reason", line.contains("\"outcome\":\"kept:path:42:0.3.0.0.0.0.1.1:anonymous_interactive\""))
        assertTrue("the filtered stage is the table", line.contains("\"filtered\":[\"--- [n0-x] other: 可口可乐330ml24瓶\""))
        assertTrue("the prompt stage is verbatim, newlines escaped", line.contains("\\n现在屏幕上显示："))
        assertTrue("the identity of the screen travels with it", line.contains("\"displayId\":4") && line.contains("\"leaseId\":\"lease-1\""))
        assertTrue("and the window inventory, so a second window is not invisible", line.contains("\"windowInventory\":[\"w42:com.jingdong.app.mall\""))
        assertTrue("the channel that produced the table says so", line.contains("\"source\":\"tree\""))
    }

    @Test
    fun anOcrTableSaysSo() {
        val file = File(temp.root, "observe-trace.jsonl")
        ObserveTrace(file).write(record(source = "ocr", nodes = emptyList(), filtered = listOf("搜索 @ 620,360")))
        assertTrue(file.readText().contains("\"source\":\"ocr\""))
        assertTrue("an empty raw stage is stated, not omitted", file.readText().contains("\"counts\":{\"visited\":0"))
    }

    @Test
    fun aLabelWithQuotesAndNewlinesCannotBreakTheFile() {
        val file = File(temp.root, "observe-trace.jsonl")
        val tricky = node("0.9", Outcome.Dropped(DropReason.STRUCTURAL)).copy(
            description = "他说\"买这个\"\n然后\\跑了\t一下",
        )
        ObserveTrace(file).write(record(nodes = listOf(tricky)))
        val lines = file.readLines()
        assertEquals("still one line", 1, lines.size)
        assertTrue("the quotes and backslash are escaped", lines[0].contains("\\\"买这个\\\"") && lines[0].contains("\\\\"))
        assertTrue("and the tab", lines[0].contains("\\t"))
    }

    @Test
    fun theFileRotatesAtFiveMegabytesAndKeepsOnePrevious() {
        val file = File(temp.root, "observe-trace.jsonl")
        val trace = ObserveTrace(file)
        // Fill past the ceiling with whole records, the way a long run does. The brace is on the *rotation*, not on a
        // length: the file is renamed the moment the next line would cross the ceiling, so the live file is always
        // under it afterwards.
        var written = 0
        while (!File(temp.root, "observe-trace.jsonl.1").exists() && written < 20_000) {
            trace.write(record(filtered = (0 until 40).map { "- (not actionable) other: 第${it}行" }))
            written++
        }
        assertTrue("the test really reached the ceiling", File(temp.root, "observe-trace.jsonl.1").exists())
        trace.write(record())
        val previous = File(temp.root, "observe-trace.jsonl.1")
        assertTrue("the old file is kept as .1", previous.exists() && previous.length() > 0)
        assertTrue("and the live file starts again below the ceiling", file.length() < ObserveTraceRecord.MAX_BYTES)
        assertTrue("one previous only: no .2", !File(temp.root, "observe-trace.jsonl.2").exists())
        assertEquals("both files are line-clean", true, file.readLines().all { it.startsWith("{") } && previous.readLines().all { it.startsWith("{") })
    }

    @Test
    fun aNullFileIsAReleaseBuildAndDoesNothing() {
        val trace = ObserveTrace(null)
        assertEquals(false, trace.enabled)
        trace.write(record())
        assertEquals(0, trace.written)
    }

    @Test
    fun aDirectoryThatCannotBeCreatedDropsTheLineInsteadOfThrowing() {
        // A file where the parent directory should be: `mkdirs` fails, and the write must be a drop, not an exception
        // in the middle of an observation.
        val blocked = File(temp.root, "blocked")
        blocked.writeText("not a directory")
        val trace = ObserveTrace(File(blocked, "observe-trace.jsonl"))
        trace.write(record())
        assertEquals("nothing was written", 0, trace.written)
        assertEquals("and nothing threw", "not a directory", blocked.readText())
    }

    @Test
    fun theElementListIsTheSameListTheTableWasBuiltFrom() {
        // TraceCapture's middle stage is a List<Element>, not a rendering: the type is the guarantee that the filtered
        // lines were produced from exactly these elements.
        val element = Element(
            ref = "path:42:0.3.0.0.0.0.1.1",
            role = ElementRole.OTHER,
            label = "可口可乐330ml24瓶",
            pkg = "com.jingdong.app.mall",
            windowId = 42,
            bounds = Bounds(161, 297, 588, 418),
            actionable = true,
            displayId = 4,
        )
        val capture = TraceCapture(
            displayId = 4,
            windowId = 42,
            pkg = "com.jingdong.app.mall",
            windowSource = "windowsOnAllDisplays",
            captureNote = "ok",
            windowInventory = listOf("w42:com.jingdong.app.mall"),
            nodes = listOf(node("0.3.0.0.0.0.1.1", Outcome.Kept(element.ref, KeptBecause.ANONYMOUS_INTERACTIVE))),
            elements = listOf(element),
            truncated = false,
        )
        assertEquals(element, capture.elements.single())
    }
}
