package dev.pocketagent.m0c

import dev.pocketagent.engine.RiskCategory
import dev.pocketagent.engine.RiskLabels
import dev.pocketagent.engine.RiskLanguage
import dev.pocketagent.engine.RiskWords
import dev.pocketagent.engine.SensitivityRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * RISK-WORDS: the multilingual risk vocabulary and the rule that reads it.
 *
 * The tables are data ported from DIYgod/pinky (Apache-2.0, commit in [RiskWords]); the matching rule is
 * ours. Two things are pinned here that a refactor could silently break:
 *
 *  - the **existing 17 Chinese terms behave exactly as before** (they are what the shipped app asks
 *    about, so a change here is a behaviour change, not an improvement);
 *  - every one of the 11 languages has both a positive and a negative case, so a table that was emptied
 *    or mistyped shows up as a failure rather than as a missing approval on a phone.
 */
class RiskWordsTest {

    // --- the legacy behaviour, unchanged -----------------------------------------------------------------

    @Test
    fun theOriginalChineseTermsStillMatchExactlyWhatTheyDid() {
        // The same 17 words, and the same "contains, after stripping punctuation and spaces" rule.
        for (term in SensitivityRules.terms) {
            assertTrue(SensitivityRules.matchesTerm("请$term"), "$term must still match its own label")
            assertEquals(term, SensitivityRules.matchingTerm("$term。"))
        }
        assertTrue(SensitivityRules.matchesTerm("立 即 购 买，"), "spacing inside a label is ignored")
        assertTrue(SensitivityRules.matchesTerm("去结算!"))
        assertFalse(SensitivityRules.matchesTerm("打开设置"), "a harmless label stays harmless")
        assertFalse(SensitivityRules.matchesTerm(""))
        assertFalse(SensitivityRules.matchesTerm(null))
        assertEquals(17, SensitivityRules.terms.size)
    }

    // --- the per-language contract -----------------------------------------------------------------------

    /** One language's cases: at least three labels that must be sensitive and two that must not. */
    private data class Case(
        val language: RiskLanguage,
        val positive: List<String>,
        val negative: List<String>,
        /** The category at least one positive must carry. */
        val expected: RiskCategory,
    )

    private val cases = listOf(
        Case(RiskLanguage.EN,
            listOf("Send", "Place order", "Delete account", "Install", "Call back", "Open in browser"),
            listOf("Sender", "Resend", "Order history", "Payment methods", "Cancel"),
            RiskCategory.SEND),
        Case(RiskLanguage.ZH_HANS,
            listOf("发送消息", "立即购买", "删除", "安装", "拨打"),
            listOf("打开设置", "订单记录", "取消"),
            RiskCategory.SEND),
        Case(RiskLanguage.ZH_HANT,
            listOf("傳送", "立即購買", "刪除", "下載", "撥打"),
            listOf("設定", "取消"),
            RiskCategory.SEND),
        Case(RiskLanguage.JA,
            listOf("送信", "購入", "削除", "インストール", "発信"),
            listOf("設定", "キャンセル"),
            RiskCategory.SEND),
        Case(RiskLanguage.KO,
            listOf("보내기", "구매", "삭제", "설치", "발신"),
            listOf("설정", "취소"),
            RiskCategory.SEND),
        Case(RiskLanguage.ES,
            listOf("Enviar", "Comprar", "Eliminar", "Instalar", "Llamar"),
            listOf("Historial", "Cancelar"),
            RiskCategory.SEND),
        Case(RiskLanguage.FR,
            listOf("Envoyer", "Acheter", "Supprimer", "Installer", "Appeler"),
            listOf("Historique", "Annuler"),
            RiskCategory.SEND),
        Case(RiskLanguage.DE,
            listOf("Senden", "Kaufen", "Löschen", "Installieren", "Anrufen"),
            listOf("Verlauf", "Abbrechen"),
            RiskCategory.SEND),
        Case(RiskLanguage.PT,
            listOf("Enviar", "Comprar", "Excluir", "Instalar", "Ligar"),
            listOf("Histórico", "Cancelar"),
            RiskCategory.SEND),
        Case(RiskLanguage.IT,
            listOf("Invia", "Acquista", "Elimina", "Installa", "Chiama"),
            listOf("Cronologia", "Annulla"),
            RiskCategory.SEND),
        Case(RiskLanguage.RU,
            listOf("Отправить", "Купить", "Удалить", "Установить", "Позвонить"),
            listOf("История", "Отмена"),
            RiskCategory.SEND),
    )

    @Test
    fun everyLanguageHasItsCases() {
        assertEquals(11, RiskLanguage.entries.size, "11 UI languages")
        for (case in cases) {
            for (label in case.positive) {
                assertTrue(
                    SensitivityRules.matchesTerm(label),
                    "${case.language}: \"$label\" must be sensitive",
                )
            }
            for (label in case.negative) {
                assertFalse(
                    SensitivityRules.matchesTerm(label),
                    "${case.language}: \"$label\" must not be sensitive",
                )
            }
        }
    }

    @Test
    fun everyLanguageReportsACategory() {
        for (case in cases) {
            val categories = case.positive.mapNotNull { RiskLabels.categoryOf(it) }
            assertTrue(
                categories.isNotEmpty(),
                "${case.language}: a positive label must carry a category (got $categories)",
            )
            assertTrue(case.expected in categories, "${case.language}: expected ${case.expected} among $categories")
        }
    }

    // --- provenance, which the licence requires ---------------------------------------------------------

    @Test
    fun theTablesSayWhereTheyCameFrom() {
        // Apache-2.0 §4: the derived file carries the source, the commit and the licence.
        val words = java.io.File("src/main/kotlin/dev/pocketagent/engine/RiskWords.kt").readText()
        assertTrue(words.contains("SPDX-License-Identifier: Apache-2.0"), "SPDX identifier")
        assertTrue(words.contains("DIYgod/pinky"), "the upstream project")
        assertTrue(words.contains("288146226d4a47e57c3e24de3e1fbe9539edf6f5"), "the exact commit")
        assertTrue(words.contains("internal/policy/words.go"), "the files taken")
        assertTrue(words.contains("third_party/pinky/LICENSE"), "the licence path")
        assertTrue(words.contains("Only the *data* is taken"), "and the reasoning is stated, not just the fact")
    }

    @Test
    fun theRepositorySaysWhereTheyCameFrom() {
        // …and so does the repository-level NOTICE, with the licence text actually present.
        val notice = java.io.File("../NOTICE").let { if (it.exists()) it else java.io.File("../../NOTICE") }
        assertTrue(notice.isFile, "NOTICE is at the repository root")
        val text = notice.readText()
        assertTrue(text.contains("Portions derived from DIYgod/pinky (Apache-2.0)"))
        assertTrue(text.contains("288146226d4a47e57c3e24de3e1fbe9539edf6f5"))
        assertTrue(text.contains("m0c-core/src/main/kotlin/dev/pocketagent/engine/RiskWords.kt"))
        assertTrue(text.contains("third_party/pinky/LICENSE"))
        val licence = java.io.File(notice.parentFile, "third_party/pinky/LICENSE")
        assertTrue(licence.isFile, "the Apache-2.0 text is in the repository")
        val full = licence.readText()
        assertTrue(full.contains("Apache License"))
        assertTrue(full.contains("Version 2.0, January 2004"))
        assertTrue(full.length > 10_000, "the full terms, not a stub")
    }

    @Test
    fun everyTableIsActuallyCoveredByTheAttribution() {
        // A table that exists but is not named in the NOTICE would be unattributed data. The NOTICE lists the
        // upstream variables, so this pins that the ported tables are the ones named there.
        // 14 ported + 2 authored here (the open-URL tables, which Pinky does not have).
        assertEquals(16, RiskWords.all().size, "every table in RiskWords.all")
        val notice = java.io.File("../NOTICE").let { if (it.exists()) it else java.io.File("../../NOTICE") }.readText()
        for (upstream in listOf("commitVerbs", "commitPhrases", "cjkCommitPrefixes", "negativeWords",
            "installVerbs", "cjkInstallPrefixes", "callWords", "callPhrases", "cjkCallPrefixes",
            "settingVerbs", "cjkMoneyKeywords")) {
            assertTrue(notice.contains(upstream), "NOTICE omits $upstream")
        }
    }

    // --- the word rule, which is the whole point of rewriting the detector -------------------------------

    @Test
    fun aLatinWordNeverMatchesInsideAnotherWord() {
        // Fail-closed does not mean "substring": "sender" is not a send button, and matching it would put an
        // approval card in front of ordinary text.
        assertFalse(SensitivityRules.matchesTerm("Sender"))
        assertFalse(SensitivityRules.matchesTerm("Resend"))
        assertFalse(SensitivityRules.matchesTerm("Unsend"))
        assertFalse(SensitivityRules.matchesTerm("Payment"), "a place word is not a commit")
        assertTrue(SensitivityRules.matchesTerm("Send"), "the bare word still matches")
        assertTrue(SensitivityRules.matchesTerm("Send now"), "and so does a label that starts with it")
    }

    @Test
    fun caseFullWidthAndPunctuationAreFolded() {
        assertTrue(SensitivityRules.matchesTerm("SEND"))
        assertTrue(SensitivityRules.matchesTerm("ＳＥＮＤ"), "full-width letters fold to ASCII")
        assertTrue(SensitivityRules.matchesTerm("  Send!  "))
        assertTrue(SensitivityRules.matchesTerm("Send\n"))
        assertTrue(SensitivityRules.matchesTerm("立即购买！"))
        assertTrue(SensitivityRules.matchesTerm("立　即　购　买"), "full-width spaces are punctuation too")
    }

    @Test
    fun emojiNeverHideACommit() {
        assertTrue(SensitivityRules.matchesTerm("Send 🚀"))
        assertTrue(SensitivityRules.matchesTerm("🚀 Send"))
        assertTrue(SensitivityRules.matchesTerm("立即购买🔥"))
        // An emoji-only label says nothing: it must not match, and the caller's "no readable label" rule
        // (UNKNOWN, fail-closed) is what handles that case.
        assertFalse(SensitivityRules.matchesTerm("🚀🔥"))
    }

    @Test
    fun aPlaceLabelIsNotACommit() {
        // "Order history" names a screen. One action word makes it an action again.
        assertFalse(SensitivityRules.matchesTerm("Order history"))
        assertFalse(SensitivityRules.matchesTerm("Payment methods"))
        assertNull(RiskLabels.categoryOf("Order history"))
        assertNull(RiskLabels.categoryOf("Payment methods"))
        // A destructive verb keeps a place label an action: this one really deletes.
        assertTrue(SensitivityRules.matchesTerm("Delete history settings"))
        assertTrue(SensitivityRules.matchesTerm("Delete history"))
    }

    @Test
    fun aPlaceWordNeverMasksAPaymentOrASend() {
        // The suppression must only ever point at screens, never at money. These labels carry place words
        // ("methods", "contacts", "list", "account") inside a screen that really pays, sends or transfers.
        assertEquals(RiskCategory.PAYMENT, RiskLabels.categoryOf("Pay with saved payment methods"))
        assertEquals(RiskCategory.PAYMENT, RiskLabels.categoryOf("Transfer from account list"))
        assertEquals(RiskCategory.SEND, RiskLabels.categoryOf("Send to contacts list"))
        assertTrue(SensitivityRules.matchesTerm("Pay with saved payment methods"))
        assertTrue(SensitivityRules.matchesTerm("Transfer from account list"))
        assertTrue(SensitivityRules.matchesTerm("Send to contacts list"))
        // The same words *without* a commit verb stay a place: the verb is what decides, not the place word.
        assertNull(RiskLabels.categoryOf("Saved payment methods"))
        assertNull(RiskLabels.categoryOf("Contacts list"))
        // …and a money verb is a money verb even when a place word follows: reporting one extra checkout
        // screen costs an approval, hiding a real one costs the purchase.
        assertEquals(RiskCategory.PAYMENT, RiskLabels.categoryOf("Checkout settings"))
    }

    @Test
    fun aPhraseOnlyMatchesOnWordBoundaries() {
        assertTrue(SensitivityRules.matchesTerm("Place order"))
        assertTrue(SensitivityRules.matchesTerm("Check out"))
        assertFalse(SensitivityRules.matchesTerm("Replace ordering"), "a phrase is not a substring rule")
    }

    @Test
    fun theCategoriesAreTheOnesTheOwnerIsAskedAbout() {
        assertEquals(RiskCategory.PAYMENT, RiskLabels.categoryOf("Place order"))
        assertEquals(RiskCategory.DELETE, RiskLabels.categoryOf("Delete account"))
        assertEquals(RiskCategory.SEND, RiskLabels.categoryOf("Send"))
        assertEquals(RiskCategory.INSTALL, RiskLabels.categoryOf("Install"))
        assertEquals(RiskCategory.CALL, RiskLabels.categoryOf("Call back"))
        // Destructive verbs outrank "change a setting": removing an account destroys it.
        assertEquals(RiskCategory.DELETE, RiskLabels.categoryOf("Remove account"))
        assertEquals(RiskCategory.SETTINGS, RiskLabels.categoryOf("Log out"))
        assertEquals(RiskCategory.OPEN_URL, RiskLabels.categoryOf("Open in browser"))
        // A payment outranks a confirmation when a label names both ("Confirm and pay").
        assertEquals(RiskCategory.PAYMENT, RiskLabels.categoryOf("Confirm and pay"))
        assertNull(RiskLabels.categoryOf("Cancel"))
        assertNull(RiskLabels.categoryOf(null))
    }

    @Test
    fun theChineseMoneyWordsActInsideALabel() {
        // Pinky's cjkMoneyKeywords rule: "预约还款" is a repayment even though it does not start with one.
        assertEquals(RiskCategory.PAYMENT, RiskLabels.categoryOf("预约还款"))
        assertEquals(RiskCategory.PAYMENT, RiskLabels.categoryOf("立即还款"))
    }
}
