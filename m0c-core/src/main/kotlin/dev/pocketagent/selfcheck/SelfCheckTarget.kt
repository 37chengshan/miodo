/*
 * The self-check's own target-page contract, shared by the device port and the page.
 *
 * The page is the existing bundled inbox, but while a self-check is running it draws a small test surface: a count
 * button, an input, a ticking line, an alternating strip and a row list. That is what gives every action an effect to
 * verify and gives STAYS_ALIVE something that really changes. Outside a self-check the inbox is the normal inbox;
 * [active] is time-bounded so a crashed run cannot leave the test surface behind forever.
 *
 * Why a file rather than an Intent extra: the display launch goes through the product's shell launch path
 * (`M0cService.launchOnTaskDisplay`), which takes a component and no extras. The service and the `:inbox` process
 * share this app's files directory, so a small timestamped marker is the one channel both see.
 */
package dev.pocketagent.selfcheck

import java.io.File

object SelfCheckTarget {
    const val MODE_FILE = "selfcheck-target.mode"

    /** A stale marker cannot survive a crashed run and surprise a later task. */
    const val MAX_AGE_MS = 10 * 60 * 1000L

    const val TITLE_LABEL = "自检页面"
    const val BUTTON_LABEL = "自检按钮"
    const val INPUT_LABEL = "输入消息"
    const val COUNT_PREFIX = "点击次数"
    const val TICK_PREFIX = "自检刷新"
    const val ROW_PREFIX = "自检第"
    const val LONG_PRESS_LABEL = "长按按钮"
    const val LONG_PRESS_EFFECT = "长按已触发"

    /** The one known colour the SCREEN_READING frame must contain; its absence means a mirrored/wrong frame. */
    @JvmField
    val MARKER_COLOR: Int = 0xFF00FF41.toInt()

    @JvmField
    val STRIP_DARK: Int = 0xFF333333.toInt()

    @JvmField
    val STRIP_LIGHT: Int = 0xFFEEEEEE.toInt()

    /** Controls the screen-reading item requires, matched by containment. */
    val EXPECTED: List<String> = listOf(BUTTON_LABEL, INPUT_LABEL, TICK_PREFIX, ROW_PREFIX)

    /** Writes/refreshes the marker that tells the inbox to draw the self-check surface on [displayId]. */
    @JvmStatic
    @JvmOverloads
    fun enable(dir: File, displayId: Int = -1, now: Long = System.currentTimeMillis()) {
        runCatching {
            dir.mkdirs()
            File(dir, MODE_FILE).writeText("$now:$displayId")
        }
    }

    /**
     * Whether the inbox should draw the self-check surface.
     *
     * The recorded display id is part of the answer: a marker left behind by a crashed run must not turn the owner's
     * own inbox on display 0 into a test page, and a normal task on another display keeps the normal inbox. A negative
     * [displayId] on either side means "no display was recorded" (tests, older markers) and keeps the time-only rule.
     */
    @JvmStatic
    @JvmOverloads
    fun active(dir: File, displayId: Int = -1, now: Long = System.currentTimeMillis()): Boolean {
        val file = File(dir, MODE_FILE)
        if (!file.isFile) return false
        val raw = runCatching { file.readText().trim() }.getOrNull() ?: return false
        val writtenAt = raw.substringBefore(':').toLongOrNull() ?: return false
        val recordedDisplay = raw.substringAfter(':', "").toIntOrNull() ?: return false
        val age = now - writtenAt
        if (age !in 0..MAX_AGE_MS) return false
        return displayId < 0 || recordedDisplay < 0 || recordedDisplay == displayId
    }

    /** Removes the marker. Idempotent; safe to call on every way out. */
    @JvmStatic
    fun disable(dir: File) {
        runCatching { File(dir, MODE_FILE).delete() }
    }
}
