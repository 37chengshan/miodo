package dev.pocketagent.model

/**
 * What a saved API key may contain: printable ASCII (0x21..0x7E), no spaces, no newlines.
 *
 * This is not cosmetic. OkHttp refuses to set a header whose value has a control character or a
 * non-ASCII byte, and its `IllegalArgumentException` message *contains the whole value* — so a key
 * with a stray newline (a common copy/paste accident) would leak itself into a crash report. It is
 * therefore rejected before it is stored, and the message below never quotes it.
 */
object ApiKey {

    const val MAX_LENGTH = 4_096

    /** null when [key] is acceptable; otherwise a message that never contains the key. */
    fun problem(key: String): String? = when {
        key.isEmpty() -> "密钥不能为空"
        key.length > MAX_LENGTH -> "密钥太长"
        key.any { it.code < 0x21 || it.code > 0x7E } ->
            "密钥里有空格、换行或非 ASCII 字符（常见的复制粘贴问题），请重新粘贴"
        else -> null
    }
}
