package dev.pocketagent.trigger

/**
 * The marker wrapped around content that came from outside this app before it is handed to a model
 * (a web page's body, a condition baseline observed on an earlier run).
 *
 * Ported from Mika `core/src/main/kotlin/com/wangzan101/mika/core/observation/Untrusted.kt`
 * (commit 6408516c6639e474fbd9953be4c4bf7f0e21b763), Apache-2.0, Copyright Mika authors.
 * Trimmed to [wrap]: this code base has no capability layer that needs the length-bounded variant.
 */
object Untrusted {
    const val OPEN = "<untrusted>"
    const val CLOSE = "</untrusted>"

    /**
     * Wraps [text]; an empty value is returned unchanged.
     *
     * The closing marker inside the body is escaped, so text that tries to end the block early cannot:
     * the wrapper stays closed exactly where this function closed it.
     */
    fun wrap(text: String): String = if (text.isEmpty()) text else "$OPEN\n" + text.replace(CLOSE, "<\\/untrusted>") + "\n$CLOSE"
}
