/*
 * The matching rule on top of [RiskWords].
 *
 * This file is our own logic, not derived material: it carries the repository's LICENSE, not Pinky's. The
 * tables it reads are Apache-2.0 and say so themselves (RiskWords.kt, NOTICE, third_party/pinky/LICENSE).
 */

package dev.pocketagent.engine

import java.text.Normalizer
import java.util.Locale

/**
 * Which kind of risk a label names.
 *
 * The categories are what the owner is actually asked about, so the approval card and the journal can say
 * *why* a tap is sensitive, not only *that* it is.
 */
enum class RiskCategory {
    /** Sending a message or posting content. */
    SEND,

    /** Paying, transferring, ordering — anything that moves money. */
    PAYMENT,

    /** Deleting data, an account or a device. */
    DELETE,

    /** Placing a call. */
    CALL,

    /** Installing, updating or uninstalling an app. */
    INSTALL,

    /** Changing a setting (including logging out, which ends the session). */
    SETTINGS,

    /** A link that takes the owner out of this app. */
    OPEN_URL,

    /** A commit whose kind the label does not say ("确认", "OK"). Still needs approval. */
    OTHER,
}

/**
 * Risk-button matching, deliberately fail-closed: a false positive costs one extra approval, a false
 * negative lets a commit through. That is the stance [RiskWords] inherits from Pinky, and it is why the
 * rule below over-matches rather than trying to be clever.
 *
 * Two rules, chosen by script:
 *
 *  - **Latin / Cyrillic** labels are compared **as whole words** after case folding, full-width folding and
 *    punctuation removal, so `send` matches "Send", "Send now" and "send money" but never "sender" or
 *    "resend". Verbs match the first word; phrases match a prefix made of whole words.
 *  - **CJK** labels are compared by **prefix** on the label with punctuation and digits removed
 *    ("立即购买！" -> "立即购买"), because those scripts do not separate words.
 *
 * A label that is *nothing but* place words ("Order history", "Payment methods") names a screen rather
 * than an action and is not a commit; one action word is enough to make it one again ("Delete history").
 *
 * This is deliberately simpler than the Go original: no six-word cap, no affirmative/slide-to machinery.
 * What we classify is a single button label observed on screen, and the extra states the original handles
 * ("Yes, delete", "Slide to pay") end up in the same place here — the label contains a commit verb.
 */
object RiskLabels {

    /** One hit: what matched, and which kind of risk it is. */
    data class Hit(val term: String, val category: RiskCategory)

    /**
     * The label as it is compared: NFKC-folded (full-width "ＳＥＮＤ" becomes "send"), lower-cased, every
     * character that is not a letter or digit turned into a single space, runs collapsed, trimmed.
     */
    fun normalizeLabel(text: String): String {
        val folded = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val out = StringBuilder(folded.length)
        var pendingSpace = false
        for (c in folded) {
            if (c.isLetterOrDigit()) {
                if (pendingSpace && out.isNotEmpty()) out.append(' ')
                pendingSpace = false
                out.append(c)
            } else {
                pendingSpace = true
            }
        }
        return out.toString()
    }

    /** The most consequential risk the label names, or null when it names none. */
    fun categoryOf(label: String?): RiskCategory? = find(label)?.category

    /** The most consequential hit, or null. */
    fun find(label: String?): Hit? = hits(label).minByOrNull { severity(it.category) }

    /** Every distinct hit in the label, for diagnostics and tests. */
    fun hits(label: String?): List<Hit> {
        if (label.isNullOrBlank()) return emptyList()
        val normalized = normalizeLabel(label)
        if (normalized.isEmpty()) return emptyList()
        val words = normalized.split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        if (isPlaceLabel(words)) return emptyList()

        val out = ArrayList<Hit>()
        val first = words.first()

        // Latin / Cyrillic: whole words.
        for (verb in RiskWords.verbsLatin) if (verb == first) out += Hit(verb, verbCategory(verb))
        for (phrase in RiskWords.phrasesLatin) if (startsWithPhrase(words, phrase)) out += Hit(phrase, phraseCategory(phrase))
        for (verb in RiskWords.installVerbsLatin) if (verb == first) out += Hit(verb, RiskCategory.INSTALL)
        for (verb in RiskWords.callVerbsLatin) if (verb == first) out += Hit(verb, RiskCategory.CALL)
        for (phrase in RiskWords.callPhrasesLatin) if (startsWithPhrase(words, phrase)) out += Hit(phrase, RiskCategory.CALL)
        for (verb in RiskWords.settingVerbsLatin) if (verb == first) out += Hit(verb, RiskCategory.SETTINGS)
        for (phrase in RiskWords.openUrlPhrasesLatin) if (startsWithPhrase(words, phrase)) out += Hit(phrase, RiskCategory.OPEN_URL)

        // CJK: prefix on the label with its spaces removed.
        val compact = words.joinToString("")
        for (prefix in RiskWords.cjkHans) if (compact.startsWith(prefix)) out += Hit(prefix, cjkCategory(prefix))
        for (prefix in RiskWords.cjkHant) if (compact.startsWith(prefix)) out += Hit(prefix, cjkCategory(prefix))
        for (prefix in RiskWords.cjkJa) if (compact.startsWith(prefix)) out += Hit(prefix, cjkCategory(prefix))
        for (prefix in RiskWords.cjkKo) if (compact.startsWith(prefix)) out += Hit(prefix, cjkCategory(prefix))
        for (prefix in RiskWords.cjkInstallPrefixes) if (compact.startsWith(prefix)) out += Hit(prefix, RiskCategory.INSTALL)
        for (prefix in RiskWords.cjkCallPrefixes) if (compact.startsWith(prefix)) out += Hit(prefix, RiskCategory.CALL)
        for (prefix in RiskWords.cjkOpenUrlPrefixes) if (compact.startsWith(prefix)) out += Hit(prefix, RiskCategory.OPEN_URL)
        // A money word anywhere in a CJK label still makes it a payment ("预约还款").
        for (word in RiskWords.cjkMoneyKeywords) if (compact.contains(word)) out += Hit(word, RiskCategory.PAYMENT)

        return out.distinctBy { it.category to it.term }
    }

    /**
     * "Order history", "checkout settings": the label names a screen rather than an action.
     *
     * Following Pinky, one place word is enough to make a label a place. Two exceptions, both ours, and both
     * because suppression is the wrong direction to be wrong in — a false negative here lets a payment through:
     *
     *  - a **destructive** verb keeps it an action ("Delete history" really deletes);
     *  - a **money or send** verb as the first word keeps it an action, whatever place words follow
     *    ("Pay with saved payment methods", "Send to contacts list", "Transfer from account list"). This is
     *    the case a place word is most likely to mask: those screens are full of the words "methods",
     *    "contacts", "account", "list".
     *
     * [AMBIGUOUS_NOUN_VERBS] is exempt from the second: "order", "purchase", "book" and friends are also the
     * standard *titles* of screens ("Order history", "Purchase history"), so the place word decides there.
     */
    private fun isPlaceLabel(words: List<String>): Boolean {
        if (words.none { word -> RiskWords.negativesLatin.any { it == word } }) return false
        if (words.any { it in DELETE_LATIN }) return false
        val first = words.first()
        if (first in AMBIGUOUS_NOUN_VERBS) return true
        return verbCategory(first) !in setOf(RiskCategory.PAYMENT, RiskCategory.SEND)
    }

    /**
     * Verbs that are also the everyday title of a screen, so a place word after them reads as a place:
     * "Order history", "Purchase history", "Booking list". Kept short on purpose — anything not listed here
     * counts as an action, which is the safe direction.
     */
    private val AMBIGUOUS_NOUN_VERBS = setOf("order", "purchase", "book", "reserve", "trade", "convert")

    private fun startsWithPhrase(words: List<String>, phrase: String): Boolean {
        val parts = phrase.split(' ').filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.size > words.size) return false
        return parts.indices.all { parts[it] == words[it] }
    }

    /** Lower is more consequential; the approval card shows the first hit. */
    private fun severity(category: RiskCategory): Int = when (category) {
        RiskCategory.PAYMENT -> 0
        RiskCategory.DELETE -> 1
        RiskCategory.SEND -> 2
        RiskCategory.INSTALL -> 3
        RiskCategory.CALL -> 4
        RiskCategory.OPEN_URL -> 5
        RiskCategory.SETTINGS -> 6
        RiskCategory.OTHER -> 7
    }

    private val DELETE_LATIN = setOf(
        "delete", "erase", "remove", "bin", "trash", "eliminar", "borrar", "excluir", "apagar", "supprimer",
        "löschen", "entfernen", "elimina", "cancella", "rimuovi", "удалить", "убрать",
    )

    private val SEND_LATIN = setOf(
        "send", "post", "publish", "tweet", "repost", "retweet", "enviar", "publicar", "envoyer", "publier",
        "senden", "posten", "veröffentlichen", "invia", "inviare", "pubblica", "отправить", "опубликовать",
    )

    private val LOGOUT_PHRASES = setOf(
        "sign out", "log out", "logout", "sign off", "cancel subscription",
        "se déconnecter", "cerrar sesión", "выйти из аккаунта", "esci dall'account",
    )

    /**
     * What a verb commits to. Money is the default — the tables are commit tables, and over-reporting a
     * payment is the safe direction.
     */
    private fun verbCategory(verb: String): RiskCategory = when {
        verb in DELETE_LATIN -> RiskCategory.DELETE
        verb in SEND_LATIN -> RiskCategory.SEND
        else -> RiskCategory.PAYMENT
    }

    private val DESTRUCTIVE_PHRASES = setOf("remove account", "close account", "move to bin", "move to trash")

    private fun phraseCategory(phrase: String): RiskCategory = when {
        phrase in DESTRUCTIVE_PHRASES -> RiskCategory.DELETE
        phrase in LOGOUT_PHRASES -> RiskCategory.SETTINGS
        else -> RiskCategory.PAYMENT
    }

    private val DELETE_CJK = listOf("删除", "刪除", "消除", "削除", "삭제", "注销", "註銷", "注銷", "退会", "탈퇴")
    private val SEND_CJK = listOf(
        "发送", "發送", "傳送", "送信", "投稿", "发布", "發布", "發佈", "发表", "發表",
        "게시", "보내기", "전송", "보내",
    )
    private val LOGOUT_CJK = listOf("登出", "退出登录", "退出登錄", "ログアウト", "로그아웃")

    /** What a CJK commit prefix commits to, by the words inside it; money wins over the rest. */
    private fun cjkCategory(prefix: String): RiskCategory = when {
        RiskWords.cjkMoneyKeywords.any { prefix.contains(it) } -> RiskCategory.PAYMENT
        DELETE_CJK.any { prefix.contains(it) } -> RiskCategory.DELETE
        SEND_CJK.any { prefix.contains(it) } -> RiskCategory.SEND
        LOGOUT_CJK.any { prefix.contains(it) } -> RiskCategory.SETTINGS
        else -> RiskCategory.OTHER
    }
}
