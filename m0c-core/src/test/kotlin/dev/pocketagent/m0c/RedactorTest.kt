package dev.pocketagent.m0c

import dev.pocketagent.diagnostics.Redactor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W5e: a diagnostic report must not carry anything the owner cannot take back.
 *
 * Every case here is a format a report could plausibly pick up. The rule behind them: when unsure, mask — a secret
 * that survives one of these is not recoverable, because the owner has no way to know it leaked.
 */
class RedactorTest {

    private fun red(text: String) = Redactor.text(text)

    @Test
    fun apiKeysOfEveryCommonShapeAreMasked() {
        listOf(
            "sk-ant-api03-abcdefghijklmnop",
            "sk-proj-abcdefghijklmnopqrst",
            "sk-abcdefghijklmnopqrstuvwx",
            "AIzaSyA1234567890abcdefghijklmnopqrstu",
            "ghp_abcdefghijklmnopqrstuvwxyz0123456789",
            "xoxb-123456789012-abcdefghijkl",
            "glpat-abcdefghijklmnopqrst",
        ).forEach { key ->
            val out = red("key=$key")
            assertFalse(out.contains(key), "a $key-shaped key survived: $out")
            assertTrue(out.contains("***"), out)
        }
    }

    @Test
    fun aBareLongHexStringIsMaskedToo() {
        // Some providers hand out a raw 32-character hex key with no prefix at all.
        val hex = "a3f9c1d7e2b84f60a1c35d7e9b0f2a48"
        assertFalse(red("api: $hex").contains(hex))
    }

    @Test
    fun aBearerHeaderIsMaskedButKeepsItsShape() {
        // Keeping "Bearer" matters: the report still says what kind of credential was involved.
        val out = red("Authorization: Bearer abcdefghijklmnop123456")
        assertTrue(out.contains("Bearer"), out)
        assertFalse(out.contains("abcdefghijklmnop123456"), out)
    }

    @Test
    fun aNamedCredentialInAQuerySurvivesAsItsName() {
        // `?key=***` tells a reader what went wrong; deleting the whole query does not.
        val out = red("https://api.example.com/v1/chat?key=sk-secretvalue123456&model=x")
        assertTrue(out.contains("key=***"), out)
        assertFalse(out.contains("secretvalue"), out)
    }

    @Test
    fun anyOtherQueryStringIsRemoved() {
        // Parameter names can be revealing and values often carry a signature or session.
        val out = red("GET https://x.example/cb?session=abcdef&sig=1234567890")
        assertFalse(out.contains("abcdef"), out)
        assertFalse(out.contains("1234567890"), out)
        assertTrue(out.contains("https://x.example/cb"), out)
    }

    @Test
    fun phoneNumbersOfEveryCommonSpellingAreMasked() {
        listOf("13812345678", "+8613812345678", "138-1234-5678", "138 1234 5678").forEach { phone ->
            val out = red("收件人 $phone")
            assertFalse(out.contains("13812345678") || out.contains("1234-5678"), "a phone number survived: $out")
        }
    }

    @Test
    fun emailsAreMasked() {
        val out = red("contact: someone@example.com")
        assertFalse(out.contains("someone"), out)
        assertFalse(out.contains("example.com"), out)
    }

    @Test
    fun aVerificationCodeIsMaskedInBothLanguages() {
        assertFalse(red("验证码：123456").contains("123456"))
        assertFalse(red("验证码 987654").contains("987654"))
        assertFalse(red("your code: 445566").contains("445566"))
        assertFalse(red("OTP 778899").contains("778899"))
    }

    @Test
    fun aCardNumberAndAJwtAreMasked() {
        assertFalse(red("card 4111 1111 1111 1111").contains("4111"))
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dBjftJeZ4CVPmB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        assertFalse(red("token: $jwt").contains(jwt))
    }

    @Test
    fun ordinaryDiagnosticTextIsLeftAlone() {
        // Over-masking makes the report useless: a reader must still be able to see the model name and the error.
        val text = "provider failover: deepseek -> zhipu reason=timeout\nmodel gpt-4o-mini\n503 Service Unavailable"
        assertEquals(text, red(text))
    }

    @Test
    fun aModelNameAndAVersionAreNotMistakenForSecrets() {
        // `gpt-4o` and `1.2.3` are what a report is for; masking them would be the failure mode of being too eager.
        val text = "model=deepseek-chat version=1.2.3 api=https://api.deepseek.com"
        assertEquals(text, red(text))
    }

    @Test
    fun containsSensitiveAgreesWithText() {
        assertTrue(Redactor.containsSensitive("sk-abcdefghijklmnopqrstuvwx"))
        assertFalse(Redactor.containsSensitive("nothing to see here"))
    }
}
