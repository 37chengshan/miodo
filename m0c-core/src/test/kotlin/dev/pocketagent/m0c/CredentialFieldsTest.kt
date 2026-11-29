package dev.pocketagent.m0c

import dev.pocketagent.engine.CredentialFields
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The credential-field rule on its own.
 *
 * Every case here is one the security review named, plus the negative case that keeps the rule
 * from swallowing ordinary inputs. The bias is "refuse rather than leak", so the positive cases
 * are allowed to be generous; the negative one is what stops the generosity from being useless.
 */
class CredentialFieldsTest {

    @Test
    fun aUrlBarIsNotAPasswordBox() {
        // CAP-2: Chrome's omnibox is `TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_URI`. The variation bits alone (0x10)
        // are shared with `TYPE_NUMBER_VARIATION_PASSWORD`, so the old mask-only rule called the URL bar a
        // password box and the gate refused every write into it (`sensitive_field`, measured 20261129-114604).
        assertFalse(
            CredentialFields.isCredentialField(
                isPassword = false,
                resourceId = "com.android.chrome:id/url_bar",
                hint = "Search or type web address",
                inputType = 0x00000001 or 0x00000010, // TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_URI
            ),
        )
        // A filter/search variation is not a password either (0xb0 used to be in the password list).
        assertFalse(
            CredentialFields.isCredentialField(
                isPassword = false,
                hint = "Filter",
                inputType = 0x00000001 or 0x000000b0, // TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_FILTER
            ),
        )
        // A real number-password field keeps the class it belongs to and is still a credential field.
        assertTrue(
            CredentialFields.isCredentialField(
                isPassword = false,
                inputType = 0x00000002 or 0x00000010, // TYPE_CLASS_NUMBER | TYPE_NUMBER_VARIATION_PASSWORD
            ),
        )
    }

    @Test
    fun aPasswordBoxIsACredentialField() {
        // The platform flag alone is enough.
        assertTrue(CredentialFields.isCredentialField(isPassword = true))
        // And so is a password inputType when the flag is missing (a web view, a custom control).
        assertTrue(
            CredentialFields.isCredentialField(
                isPassword = false,
                inputType = 0x00000080, // TYPE_TEXT_VARIATION_PASSWORD
            ),
        )
        assertTrue(
            CredentialFields.isCredentialField(
                isPassword = false,
                hint = "请输入密码",
            ),
        )
    }

    @Test
    fun anOtpBoxRecognizedByItsAutofillHintIsACredentialField() {
        // What an app sets when it wants the platform to fill a one-time code.
        assertTrue(
            CredentialFields.isCredentialField(
                isPassword = false,
                autofillHints = listOf("oneTimeCode"),
            ),
        )
        assertTrue(
            CredentialFields.isCredentialField(
                isPassword = false,
                autofillHints = listOf("smsOTPCode"),
            ),
        )
    }

    @Test
    fun anOtpBoxWithAChineseHintIsACredentialField() {
        assertTrue(CredentialFields.isCredentialField(isPassword = false, hint = "验证码"))
        assertTrue(CredentialFields.isCredentialField(isPassword = false, hint = "请输入 6 位短信验证码"))
        // A resource id is just as good as a hint.
        assertTrue(
            CredentialFields.isCredentialField(
                isPassword = false,
                resourceId = "com.example.shop:id/otp_input",
            ),
        )
    }

    @Test
    fun anOrdinaryInputIsNotACredentialField() {
        // The message box the agent actually writes into must keep working.
        assertFalse(
            CredentialFields.isCredentialField(
                isPassword = false,
                hint = "输入消息",
                resourceId = "com.example.chat:id/input",
                inputType = 0x00000001, // TYPE_CLASS_TEXT
            ),
        )
        assertFalse(CredentialFields.isCredentialField(isPassword = false))
        // A code-like word that is not an OTP must not swallow a normal field.
        assertFalse(
            CredentialFields.isCredentialField(
                isPassword = false,
                hint = "Zip code",
                resourceId = "com.example.shop:id/zip",
            ),
        )
    }

    @Test
    fun aShortWordMustBeItsOwnToken() {
        // The bug this pins: a substring rule made `otp` match `footprint` and `hotpot`.
        assertFalse(CredentialFields.isCredentialField(hint = "footprint"))
        assertFalse(CredentialFields.isCredentialField(resourceId = "hotpot_menu"))
        assertFalse(CredentialFields.isCredentialField(resourceId = "footprint_id"))
        // And the real thing still matches, in every spelling an app uses.
        assertTrue(CredentialFields.isCredentialField(resourceId = "otp_input"))
        assertTrue(CredentialFields.isCredentialField(hint = "smsOtp"))
        assertTrue(CredentialFields.isCredentialField(resourceId = "sms-otp"))
        assertTrue(CredentialFields.isCredentialField(resourceId = "com.example:id/otp"))
    }

    @Test
    fun theTokenSplitterSeesCamelCaseAndSeparators() {
        assertEquals(setOf("sms", "otp", "code", "smsotpcode"), CredentialFields.tokens("smsOtpCode"))
        assertEquals(setOf("otp", "input"), CredentialFields.tokens("otp_input"))
        assertEquals(setOf("footprint"), CredentialFields.tokens("footprint"))
        assertEquals(emptySet<String>(), CredentialFields.tokens("   "))
    }

    @Test
    fun separatorsAndCaseDoNotHideAnOtpHint() {
        // The same words with different separators must all be recognized: a hint written
        // "One-Time Code" or "ONE_TIME_CODE" is still an OTP prompt.
        assertTrue(CredentialFields.isCredentialField(hint = "One-Time Code"))
        assertTrue(CredentialFields.isCredentialField(hint = "ONE_TIME_CODE"))
        assertTrue(CredentialFields.isCredentialField(resourceId = "id/oneTimeCode"))
    }
}
