package dev.pocketagent.appui.voice

/**
 * U12 (vivo 11-30 / 12-01): on a speaker-phone call the recognizer turns room noise, a filler sound or the cat's own
 * voice into "text", and each one became a task in the chat history — the pdd run planned three times from a call
 * nobody spoke in. True when [heard] is not a request: fewer than two letters or digits, only filler sounds, or a
 * piece of one of the cat's [recentReplies] heard back through the speaker.
 *
 * Only a new turn is asked: a confirm phrase ("好", "发") is answered by the open window before this runs.
 */
internal fun isCallNoise(heard: String, recentReplies: List<String>): Boolean {
    val core = meaningful(heard)
    if (core.length < 2) return true
    if (core.all { it in FILLER_CHARS } || core.lowercase() in FILLER_WORDS) return true
    // Short enough that the owner could be repeating the cat on purpose ("打开微信"): only longer pieces are echo.
    return core.length >= ECHO_MIN && recentReplies.any { meaningful(it).contains(core) }
}

private fun meaningful(s: String): String = s.filter { it.isLetterOrDigit() }

private const val FILLER_CHARS = "嗯啊呃哦噢额唉哎哈呀嘿喂嗨呵唔"
private val FILLER_WORDS = setOf("um", "uh", "umm", "uhm", "hmm", "hm", "ah", "oh", "eh", "mm", "mhm")
private const val ECHO_MIN = 6
