package dev.pocketagent.obstacle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * Portions derived from wangzan101/Mika (Apache-2.0, core/uistate/ScreenDiagnosis.kt) and HKUDS/PhoneGo (MIT,
 * phoneagent/risk.py + agent.py's challenge list) — see the sources' headers and NOTICE.
 */

class ScreenDiagnosisTest {
    private fun facts(
        texts: List<String> = emptyList(),
        hasWindow: Boolean = true,
        elements: Int = 4,
        changing: Boolean = false,
        black: List<Boolean> = emptyList(),
        password: Boolean = false,
        anyWindow: Boolean = hasWindow,
        foreground: String? = null,
        app: String? = "com.example.shop",
    ) = ScreenFacts(app, hasWindow, elements, changing, black, texts, password, anyWindow, foreground)

    @Test
    fun aCaptchaNeedsAPersonEvenWhileItAnimates() {
        // The human check comes before loading: a slider that keeps animating is still a slider, and waiting for it
        // to settle burns the run against a screen no automatic action can pass.
        for (text in listOf("请完成验证", "請完成驗證", "拖动滑块", "Verify you are human", "I'm not a robot")) {
            val check = ScreenDiagnosis.classify(facts(texts = listOf(text), changing = true))
            assertEquals(ScreenState.NEEDS_HUMAN, check.state, text)
            assertEquals(HumanReason.CAPTCHA, check.reason, text)
            assertTrue(check.needsHuman, text)
        }
    }

    @Test
    fun aVerificationCodeAndAPaymentAreBothTheOwners() {
        assertEquals(HumanReason.VERIFICATION_CODE, ScreenDiagnosis.classify(facts(texts = listOf("请输入验证码"))).reason)
        assertEquals(HumanReason.VERIFICATION_CODE, ScreenDiagnosis.classify(facts(texts = listOf("請輸入驗證碼"))).reason)
        assertEquals(HumanReason.PAYMENT, ScreenDiagnosis.classify(facts(texts = listOf("确认支付"))).reason)
        assertEquals(HumanReason.PAYMENT, ScreenDiagnosis.classify(facts(texts = listOf("Confirm payment"))).reason)
        assertEquals(HumanReason.LOGIN, ScreenDiagnosis.classify(facts(password = true)).reason)
    }

    @Test
    fun theReasonNamesTheEvidence() {
        val check = ScreenDiagnosis.classify(facts(texts = listOf("请完成验证", "验证码")))
        assertTrue(check.cause!!.startsWith("captcha text:"), check.cause)
        assertTrue(check.cause!!.contains("请完成验证"), "the words that matched are in the cause")
    }

    @Test
    fun anOrdinarySettingsPageWithACodeButtonIsNotAChallenge() {
        // "验证码" alone is on ordinary pages (a "get a code" button in account settings); the list names the puzzle
        // and the demand instead. This is the false positive that would send every settings task to the owner.
        val check = ScreenDiagnosis.classify(facts(texts = listOf("验证码", "账号与安全")))
        assertEquals(ScreenState.NORMAL, check.state)
        assertFalse(check.needsHuman)
    }

    @Test
    fun aBlackFrameWhileLoadingIsLoadingNotACaptureFailure() {
        val check = ScreenDiagnosis.classify(facts(changing = true, black = listOf(true), elements = 0, hasWindow = false))
        assertEquals(ScreenState.LOADING, check.state)
        assertFalse(check.needsHuman)
    }

    @Test
    fun twoQuietBlackFramesWithAReadableTreeKeepGoing() {
        // A secure window and a display that drew nothing cannot be told apart, so a usable tree means act on the
        // tree rather than asking the owner for a screen nobody can see either way.
        val check = ScreenDiagnosis.classify(facts(black = listOf(true, true), elements = 3))
        assertEquals(ScreenState.CAPTURE_UNAVAILABLE, check.state)
        assertFalse(check.needsHuman)
        assertNull(check.reason)
        // One black frame of two is a transition, not a failure: only a screen that stays black is.
        assertEquals(ScreenState.NORMAL, ScreenDiagnosis.classify(facts(black = listOf(false, true))).state)
    }

    @Test
    fun persistentBlackWithNoReadableContentNeedsTheOwnerWithoutInventingACaptcha() {
        val check = ScreenDiagnosis.classify(facts(black = listOf(true, true), elements = 0, hasWindow = false, anyWindow = true))
        assertEquals(ScreenState.CAPTURE_UNAVAILABLE, check.state)
        assertTrue(check.needsHuman)
        // Nothing named a puzzle, so nothing may claim one: the owner would look for a captcha that is not there.
        assertNull(check.reason)
    }

    @Test
    fun aChangingScreenWithNothingReadableIsLoadingAndAnEmptyOneIsBlank() {
        assertEquals(ScreenState.LOADING, ScreenDiagnosis.classify(facts(changing = true, elements = 0)).state)
        val blank = ScreenDiagnosis.classify(facts(elements = 0))
        assertEquals(ScreenState.BLANK, blank.state)
        assertFalse(blank.needsHuman)
        assertEquals(ScreenDiagnosis.NO_WINDOW, ScreenDiagnosis.classify(facts(hasWindow = false, anyWindow = false, elements = 0)).cause)
        assertEquals(ScreenDiagnosis.UNREADABLE_WINDOW, ScreenDiagnosis.classify(facts(hasWindow = false, anyWindow = true, elements = 0)).cause)
    }

    @Test
    fun aNormalScreenSaysSo() {
        val check = ScreenDiagnosis.classify(facts(elements = 5))
        assertEquals(ScreenState.NORMAL, check.state)
        assertEquals("com.example.shop", check.currentApp)
        assertFalse(check.needsHuman)
    }

    @Test
    fun paymentTextIsAvailableForWhoeverNamesWhatItSaw() {
        assertEquals("确认支付", ScreenDiagnosis.paymentText(listOf("订单", "确认支付 ¥99")))
        assertNull(ScreenDiagnosis.paymentText(listOf("订单")))
        assertEquals("人机验证", ScreenDiagnosis.challengeText(listOf("人机验证")))
    }
}

class RiskLedgerTest {
    private val day = 24L * 60 * 60 * 1000

    private fun ledger(start: Long = 0L) = RiskLedger(MemoryRiskStore(), decayMs = 7 * day)

    @Test
    fun aChallengeKeepsAnAppOnTheList() {
        val l = ledger()
        assertFalse(l.shouldAvoid("com.shop", 0))
        l.record("com.shop", 1_000)
        assertTrue(l.shouldAvoid("com.shop", 2_000))
        assertEquals(1, l.get("com.shop")!!.count)
    }

    @Test
    fun theRecordDecays() {
        val l = ledger()
        l.record("com.shop", 0)
        assertTrue(l.shouldAvoid("com.shop", 6 * day))
        assertFalse(l.shouldAvoid("com.shop", 8 * day), "a challenge a week ago is not this app today")
    }

    @Test
    fun aHandMarkNeverExpires() {
        val l = ledger()
        l.mark("com.bank", 0, note = "风控很严")
        assertTrue(l.shouldAvoid("com.bank", 400 * day))
        assertEquals("风控很严", l.get("com.bank")!!.note)
        assertTrue(l.isSerious("com.bank", 400 * day))
    }

    @Test
    fun theThirdChallengeIsSeriousAndTheFirstIsNot() {
        val l = ledger()
        l.record("com.shop", 1_000)
        assertTrue(l.shouldAvoid("com.shop", 2_000), "the next attempt is handed over")
        assertFalse(l.isSerious("com.shop", 2_000), "one challenge may be bad luck")
        l.record("com.shop", 3_000)
        l.record("com.shop", 5_000)
        assertEquals(3, l.get("com.shop")!!.count)
        assertTrue(l.isSerious("com.shop", 6_000))
    }

    @Test
    fun aClockSetBackBeforeTheChallengeIsNotEvidence() {
        // The record is stamped in the future: "it happened -5 minutes ago" says nothing about now.
        val l = ledger()
        l.record("com.shop", 10 * day)
        assertFalse(l.shouldAvoid("com.shop", 0))
        assertFalse(l.isSerious("com.shop", 0))
    }

    @Test
    fun clearingForgetsIt() {
        val l = ledger()
        l.record("com.shop", 0)
        assertTrue(l.shouldAvoid("com.shop", 1))
        l.clear("com.shop")
        assertFalse(l.shouldAvoid("com.shop", 1))
        assertNull(l.get("com.shop"))
    }

    @Test
    fun onlyCurrentRecordsAreListed() {
        val l = ledger()
        l.record("fresh", 0)
        l.record("stale", 0)
        // Age one of them past the decay by re-recording the other, then asking what is current at day 8.
        l.record("fresh", 8 * day)
        assertEquals(listOf("fresh"), l.all(8 * day).map { it.packageName })
    }

    @Test
    fun aBlankPackageIsIgnored() {
        val l = ledger()
        assertNull(l.record("", 0))
        assertNull(l.mark("  ", 0))
        assertFalse(l.shouldAvoid("", 0))
    }

    @Test
    fun theFileKeepsTheRecords() {
        val dir = java.nio.file.Files.createTempDirectory("pocket-risk").toFile()
        try {
            val file = dir.resolve("risk.json")
            val first = RiskLedger(FileRiskStore(file), decayMs = 7 * day)
            first.record("com.shop", 1_000)
            first.mark("com.bank", 2_000, note = "strict")
            val second = RiskLedger(FileRiskStore(file), decayMs = 7 * day)
            assertEquals(1, second.get("com.shop")!!.count)
            assertEquals("strict", second.get("com.bank")!!.note)
            assertTrue(second.shouldAvoid("com.shop", 2_000))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aCorruptFileIsSetAsideAndTheLedgerStartsEmpty() {
        val dir = java.nio.file.Files.createTempDirectory("pocket-risk").toFile()
        try {
            val file = dir.resolve("risk.json")
            file.writeText("not json")
            val ledger = RiskLedger(FileRiskStore(file), decayMs = 7 * day)
            assertFalse(ledger.shouldAvoid("com.shop", 1))
            assertTrue(dir.listFiles().orEmpty().any { it.name.endsWith(".corrupt") })
        } finally {
            dir.deleteRecursively()
        }
    }
}
