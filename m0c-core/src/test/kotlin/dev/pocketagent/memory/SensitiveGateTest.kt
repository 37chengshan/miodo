package dev.pocketagent.memory

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W4a: a credential is never remembered, and an ordinary fact always is.
 *
 * The second half matters as much as the first: a filter that refuses 我妈电话 138… would make the feature useless,
 * so the cases are written in pairs — one refusal next to the fact that must still be stored.
 */
class SensitiveGateTest {

    @Test
    fun passwordsAndOneTimeCodesAreRefused() {
        for (text in listOf(
            "密码是 1234",
            "我的密码 abcdef",
            "验证码 8891",
            "登录验证码：5566",
            "短信验证码 123456",
            "otp is 998877",
            "password: hunter2",
            "my passcode 4f9a2b",
        )) {
            val verdict = SensitiveGate.inspect(text)
            assertNotNull(verdict, "must be refused: $text")
            assertTrue(
                verdict!!.kind == SensitiveKind.PASSWORD || verdict.kind == SensitiveKind.ONE_TIME_CODE,
                "$text was refused as ${verdict.kind}",
            )
        }
    }

    @Test
    fun aPhoneNumberIsAFactAndIsStored() {
        // The one that makes the feature worth having. Eleven digits, no keyword, so nothing should fire.
        assertNull(SensitiveGate.inspect("我妈电话 13812345678"))
        assertNull(SensitiveGate.inspect("妈妈的手机号是 139-0000-1111"))
        assertTrue(SensitiveGate.allowed("我家地址是中山路 12 号 3 单元"))
        assertTrue(SensitiveGate.allowed("我生日 1995 年 3 月 12 日"))
    }

    @Test
    fun aCredentialWordWithoutAValueIsNotEnough() {
        // 密码 in a sentence about remembering to change it is not a password. Refusing this would make the filter
        // fire on ordinary conversation, which is how a safety check gets turned off by its owner.
        assertNull(SensitiveGate.inspect("改了密码要记得告诉我"))
        assertNull(SensitiveGate.inspect("我不喜欢每次都输密码"))
        assertNull(SensitiveGate.inspect("验证码老是收不到，很烦"))
    }

    @Test
    fun oneSentenceAboutTwoThingsIsNotRefusedBecauseOfTheOther() {
        // A credential word and a number in one sentence, far apart: the gap rule is what keeps them separate.
        assertNull(
            SensitiveGate.inspect("密码我早忘了，顺便记一下我生日是 1995 年 3 月 12 日，那天很好"),
        )
    }

    @Test
    fun aValueBeforeTheWordCountsToo() {
        // 1234 是密码 is how people write it as often as 密码是 1234.
        assertNotNull(SensitiveGate.inspect("1234 是密码"))
        assertNotNull(SensitiveGate.inspect("889911 是我的验证码"))
    }

    @Test
    fun aLuhnValidCardNumberIsRefusedWithNoKeyword() {
        // 4111 1111 1111 1111 is a published test number and passes Luhn; a random 16-digit string does not.
        assertNotNull(SensitiveGate.inspect("记一下 4111 1111 1111 1111"))
        assertEquals(SensitiveKind.PAYMENT, SensitiveGate.inspect("4111111111111111")!!.kind)
    }

    @Test
    fun aLongNumberThatIsNotACardIsStored() {
        // A phone number is eleven digits and fails Luhn. The rule is shaped (a checksum), not "long digits".
        assertNull(SensitiveGate.inspect("订单号 1234567890123456"))
    }

    @Test
    fun aChecksumValidIdNumberIsRefused() {
        // A real 18-digit ID with a valid ISO 7064 check digit and a real birth date in the middle.
        val id = validChineseId()
        assertEquals(SensitiveKind.ID_NUMBER, SensitiveGate.inspect("我身份证 $id")!!.kind)
        // The same digits with the last one changed are not an ID (the checksum fails), so they are storable.
        val broken = id.dropLast(1) + if (id.last() == '0') '1' else '0'
        assertNull(SensitiveGate.inspect("编号 $broken"), "a number that fails the checksum is not an ID")
    }

    @Test
    fun apiKeysAreRefusedByShape() {
        assertNotNull(SensitiveGate.inspect("记住 sk-abcdefghijklmnopqrstuvwxyz012345"))
        assertEquals(SensitiveKind.API_KEY, SensitiveGate.inspect("token: ghp_abcdefghijklmnopqrstuvwxyz")!!.kind)
    }

    @Test
    fun theReportedMatchNeverEchoesTheWholeSecret() {
        // The verdict travels into a sentence and a log; a full card or ID number there would be the leak the
        // filter exists to prevent.
        val card = SensitiveGate.inspect("4111111111111111")!!
        assertFalse(card.matched.contains("1111111111"), "the match is truncated: ${card.matched}")
        val id = SensitiveGate.inspect("身份证 ${validChineseId()}")!!
        assertFalse(id.matched.length > 8, "the match is truncated: ${id.matched}")
    }

    @Test
    fun fullWidthDigitsAndSpacingAreNormalisedBeforeChecking() {
        // A keyboard set to full-width digits is still a password.
        assertNotNull(SensitiveGate.inspect("密码是 １２３４"))
    }

    /** A checksum-valid 18-digit ID (test data, not a real person). */
    private fun validChineseId(): String {
        val body = "11010519491231002" // 18 chars minus the check digit
        val weights = intArrayOf(7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2)
        val check = "10X98765432"
        val sum = body.indices.sumOf { (body[it] - '0') * weights[it] }
        return body + check[sum % 11]
    }
}
