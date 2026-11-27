package dev.pocketagent.m0c

import dev.pocketagent.engine.EvidenceLedger
import dev.pocketagent.engine.Grounding
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W3a: an answer is checked against what the phone actually showed, with a citation back to the screen.
 *
 * The narrowness is the feature. This can prove "the screen said this"; it cannot prove "this is the right
 * answer", and `Unverified` therefore means "the phone never showed this", never "this is wrong".
 */
class GroundingTest {

    private fun ledger(vararg screens: Pair<String, String>): EvidenceLedger {
        val l = EvidenceLedger()
        screens.forEachIndexed { i, (pkg, text) -> l.add(text, step = i + 1, pkg = pkg) }
        return l
    }

    @Test
    fun aQuotedAnswerThatWasOnScreenIsVerified() {
        val l = ledger("com.android.settings" to "已连接到 AndroidWifi\n信号强度 强")
        val record = Grounding.check("已连接的是「AndroidWifi」。", l.checkable())
        assertEquals(Grounding.Verdict.Verified, record.verdict)
        assertEquals(1, record.sources.size)
        assertEquals(1, record.sources[0].step)
        assertEquals("com.android.settings", record.sources[0].pkg)
    }

    @Test
    fun aQuoteThatWasNeverOnScreenIsUnverified() {
        // The claim is specific and checkable, and it is not in anything the run read.
        val l = ledger("com.android.settings" to "已连接到 AndroidWifi")
        val record = Grounding.check("已连接的是「Office5G」。", l.checkable())
        assertEquals(Grounding.Verdict.Unverified, record.verdict)
        assertEquals(listOf("Office5G"), record.ungrounded.map { it.text })
    }

    @Test
    fun anAnswerWithNothingCheckableIsNeither() {
        // A question back to the owner asserts nothing about a screen; calling it unverified would train everyone
        // to ignore the verdict.
        val l = ledger("com.x" to "screen")
        assertEquals(
            Grounding.Verdict.NothingToCheck,
            Grounding.check("要发哪一条？", l.checkable()).verdict,
        )
    }

    @Test
    fun aNotableNumberIsCheckedAndASmallBareOneIsNot() {
        val l = ledger("com.x" to "步数 1,234 次\n电量 87%")
        // 87% has a unit; 1234 is four digits with a thousands separator. Both must be there.
        assertEquals(
            Grounding.Verdict.Verified,
            Grounding.check("今天走了「1,234」步，电量「87%」。", l.checkable()).verdict,
        )
        // A small bare integer is counting, not observation: flagging it would mark every answer unverified.
        assertEquals(Grounding.Verdict.NothingToCheck, Grounding.check("发 2 条消息", l.checkable()).verdict)
    }

    @Test
    fun aNumberThatWasNotOnScreenIsUnverified() {
        val l = ledger("com.x" to "电量 87%")
        assertEquals(
            Grounding.Verdict.Unverified,
            Grounding.check("电量 42%", l.checkable()).verdict,
        )
    }

    @Test
    fun aQuantityMustMatchTheWholeObservedValueAndUnit() {
        for (screen in listOf("占比187%", "占比87.5%", "余额87元", "变化-87%", "计数87万%")) {
            val record = Grounding.check("占比87%", ledger("com.x" to screen).checkable())
            assertEquals(Grounding.Verdict.Unverified, record.verdict, screen)
            assertTrue(record.sources.isEmpty(), screen)
        }
        val screens = ledger("com.x" to "剩余空间１，２３４ MB").checkable()
        assertEquals(Grounding.Verdict.Verified, Grounding.check("剩余空间1234MB", screens).verdict)
        assertEquals(Grounding.Verdict.Unverified, Grounding.check("剩余空间1234GB", screens).verdict)
        assertEquals(Grounding.Verdict.Unverified, Grounding.check("剩余空间1234TB", screens).verdict)
    }

    @Test
    fun aValueIsComparedAsANumberAndAGroupedAmountIsOneAmount() {
        // 5f9282f0 review P2-3.
        val balance = ledger("com.x" to "余额1.20元").checkable()
        assertEquals(Grounding.Verdict.Verified, Grounding.check("余额1.2元", balance).verdict)
        val total = ledger("com.x" to "总额1\u202F234元").checkable()
        assertEquals(Grounding.Verdict.Unverified, Grounding.check("总额234元", total).verdict)
        assertEquals(Grounding.Verdict.Verified, Grounding.check("总额1234元", total).verdict)
        assertEquals(Grounding.Verdict.Verified, Grounding.check("总额1,234元", total).verdict)
        // 05caeebb review P2-3: a plain space is a field boundary, not a group.
        val receipt = ledger("com.x" to "交易 08:15 123元").checkable()
        assertEquals(Grounding.Verdict.Unverified, Grounding.check("金额15123元", receipt).verdict)
        assertEquals(Grounding.Verdict.Verified, Grounding.check("金额123元", receipt).verdict)
        // 47c58833 review: full-width digits group the same way, and a no-break space after a time is still a boundary.
        val wide = ledger("com.x" to "总额１\u202F２３４元").checkable()
        assertEquals(Grounding.Verdict.Unverified, Grounding.check("总额234元", wide).verdict)
        assertEquals(Grounding.Verdict.Verified, Grounding.check("总额1234元", wide).verdict)
        val timed = ledger("com.x" to "交易 08:15\u00A0123元").checkable()
        assertEquals(Grounding.Verdict.Unverified, Grounding.check("金额15123元", timed).verdict)
        assertEquals(Grounding.Verdict.Verified, Grounding.check("金额123元", timed).verdict)
        for (labelled in listOf("金额:12\u202F345元", "金额：１２\u202F３４５元")) {
            val screens = ledger("com.x" to labelled).checkable()
            assertEquals(Grounding.Verdict.Verified, Grounding.check("金额12345元", screens).verdict, labelled)
            assertEquals(Grounding.Verdict.Unverified, Grounding.check("金额345元", screens).verdict, labelled)
        }
        val raw = Grounding.Claim("1\u202F234元", Grounding.Claim.Kind.NUMBER)
        assertTrue(Grounding.appearsIn(raw, "1\u202F234元"))
    }

    @Test
    fun aDateIsAClaimEvenWhenSmall() {
        val l = ledger("com.calendar" to "10月23日 开会")
        assertEquals(Grounding.Verdict.Verified, Grounding.check("是「10月23日」开会。", l.checkable()).verdict)
        assertEquals(
            Grounding.Verdict.Unverified,
            Grounding.check("是「10月24日」开会。", l.checkable()).verdict,
        )
    }

    @Test
    fun fullWidthAndThousandsSeparatorsDoNotChangeTheClaim() {
        // The same number typed two ways is the same claim about the screen; a checker that says otherwise is a
        // checker people stop believing.
        val l = ledger("com.x" to "总价 1234 元")
        assertEquals(Grounding.Verdict.Verified, Grounding.check("总价「1,234」元", l.checkable()).verdict)
    }

    @Test
    fun textTheAssistantTypedCannotVerifyItsOwnAnswer() {
        // Otherwise every answer would be "verified" by the message it just composed.
        val l = EvidenceLedger()
        l.noteTyped("今晚七点到家")
        l.add("今晚七点到家\n发送", step = 1, pkg = "com.tencent.mm")
        val record = Grounding.check("内容是「今晚七点到家」。", l.checkable())
        assertEquals(
            Grounding.Verdict.Unverified,
            record.verdict,
            "the typed line must not count as evidence",
        )
    }

    @Test
    fun theSameScreenReadTwiceIsOnePieceOfEvidence() {
        val l = EvidenceLedger()
        l.add("a screen", step = 1, pkg = "com.x")
        l.add("a screen", step = 2, pkg = "com.x")
        assertEquals(1, l.all.size, "a repeated read must not look like corroboration")
    }

    @Test
    fun theLedgerIsCappedAndOldScreensAreGone() {
        // A run that reads hundreds of screens must not grow without bound; a claim from an evicted screen is then
        // unverified rather than assumed.
        val l = EvidenceLedger(capChars = 50)
        l.add("first screen about the weather", step = 1, pkg = "com.x")
        repeat(5) { l.add("later screen number $it", step = it + 2, pkg = "com.x") }
        assertTrue(l.all.size < 6, "the cap must drop the oldest: ${l.all.size}")
        assertTrue(l.all.none { it.text.contains("weather") }, "the oldest should be the one dropped")
    }

    @Test
    fun anEmptyLedgerVerifiesNothing() {
        val record = Grounding.check("屏幕上是「微信」", emptyList())
        assertEquals(Grounding.Verdict.Unverified, record.verdict)
        assertTrue(record.sources.isEmpty())
    }

    @Test
    fun theCitationPointsAtTheStepAndPackage() {
        // "Verified" alone is a badge; the citation is what makes it useful.
        val l = ledger("com.a" to "nothing here", "com.tencent.mm" to "妈妈 在吗")
        val record = Grounding.check("是「妈妈」。", l.checkable())
        assertEquals(Grounding.Verdict.Verified, record.verdict)
        val source = record.sources.single()
        assertEquals(2, source.step)
        assertEquals("com.tencent.mm", source.pkg)
    }

    @Test
    fun aTimeCannotBeCitedFromTheMiddleOfAnotherTime() {
        val wrong = ledger("clock.synthetic" to "Alarm 19:05").checkable()
        val miss = Grounding.check("Alarm at 9:05", wrong)
        assertEquals(Grounding.Verdict.Unverified, miss.verdict)
        assertTrue(miss.sources.isEmpty())
        val exact = ledger("clock.synthetic" to "Alarm 9:05").checkable()
        assertEquals(Grounding.Verdict.Verified, Grounding.check("Alarm at ９：０５", exact).verdict)
    }

    @Test
    fun commasInQuotedNamesAreContentNotThousandsSeparators() {
        val screens = ledger("notes.synthetic" to "AB", "other.synthetic" to "A,B").checkable()
        val result = Grounding.check("「A,B」", screens)
        assertEquals(Grounding.Verdict.Verified, result.verdict)
        assertEquals("other.synthetic", result.sources.single().pkg)
        assertEquals(Grounding.Verdict.Unverified, Grounding.check("「A,B」", screens.take(1)).verdict)
    }

    @Test
    fun aSnapshotSurvivesARestore() {
        // The record is written down and read back; a citation must still point at the same step afterwards.
        val l = ledger("com.x" to "hello")
        val copy = EvidenceLedger()
        copy.restore(l.snapshot())
        assertEquals(1, copy.all.size)
        assertEquals(1, copy.all[0].step)
        assertEquals(Grounding.Verdict.Verified, Grounding.check("「hello」", copy.checkable()).verdict)
    }
}
