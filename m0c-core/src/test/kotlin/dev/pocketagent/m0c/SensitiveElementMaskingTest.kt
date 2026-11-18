package dev.pocketagent.m0c

import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.engine.CredentialFields
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The observation-layer half of the fix, on JVM.
 *
 * `M0cService` needs an `AccessibilityService`, so the *node reading* cannot run here — what can
 * is the exact projection it applies: what a credential field's [Element] is allowed to carry. The
 * two fields that matter are `value` (must be null) and `sensitiveField` (must be true); a test
 * that only checked the rule would miss a mapping bug at the call site.
 */
class SensitiveElementMaskingTest {

    /**
     * The projection `M0cService.observe` applies, repeated so its contract is pinned here: a
     * credential field keeps its hint as a label, drops its content, and is flagged.
     */
    private fun elementFor(
        ref: String = "com.example:id/password",
        hint: String? = "密码",
        actualText: String? = "hunter2-SECRET",
        isPassword: Boolean = true,
        inputType: Int? = null,
        isEditor: Boolean = true,
    ): Element {
        val credential = isEditor && CredentialFields.isCredentialField(
            isPassword = isPassword,
            hint = hint,
            resourceId = ref,
            inputType = inputType,
        )
        return Element(
            ref = ref,
            role = if (isEditor) ElementRole.EDIT_TEXT else ElementRole.TEXT,
            label = if (credential) hint else actualText,
            value = if (isEditor && !credential) (actualText ?: "") else null,
            sensitive = isPassword,
            pkg = TARGET_PKG,
            windowId = 10,
            bounds = dev.pocketagent.contracts.Bounds(0, 0, 800, 200),
            sensitiveField = credential,
        )
    }

    @Test
    fun aPasswordFieldCarriesNoText() {
        val element = elementFor()
        assertTrue(element.sensitiveField)
        assertNull(element.value, "a password's content must not be in the observation")
        assertEquals("密码", element.label, "the hint may stay: it says what the box is for")
        assertFalse(element.toString().contains("hunter2-SECRET"), "nor anywhere else on the element")
    }

    @Test
    fun anOtpFieldCarriesNoText() {
        val element = elementFor(ref = "com.example:id/otp", hint = "验证码", isPassword = false)
        assertTrue(element.sensitiveField)
        assertNull(element.value)
        assertFalse(element.toString().contains("hunter2-SECRET"))
    }

    @Test
    fun anOtpChildNeverReachesTheParentLabel() {
        // `aggregateChildText` builds a clickable parent's label from its children. It used to
        // skip only `isPassword` children, so an OTP field's digits were collected into the
        // parent's label — the same leak, one level up. The classifier must decide, not the flag.
        // The shape `M0cService.isCredentialNode` sees: flag, hint, resource id.
        fun masked(isPassword: Boolean, hint: String?, ref: String?) =
            CredentialFields.isCredentialField(isPassword = isPassword, hint = hint, resourceId = ref)

        assertTrue(masked(true, null, null), "a password child is masked")
        assertTrue(
            masked(false, "验证码", "com.example:id/otp"),
            "an OTP child is masked too, even though isPassword is false",
        )
        assertFalse(
            masked(false, "输入消息", "com.example:id/message"),
            "an ordinary child still contributes its text",
        )
    }

    @Test
    fun anOrdinaryFieldKeepsItsText() {
        // Without this the masking could "pass" by nulling everything.
        val element = elementFor(
            ref = "com.example:id/message",
            hint = "输入消息",
            actualText = "报告正文",
            isPassword = false,
        )
        assertFalse(element.sensitiveField)
        assertEquals("报告正文", element.value)
    }

    @Test
    fun anOtpRecognizedOnlyByItsInputTypeStillLosesItsText() {
        // The last-resort signal: no flag, no telling hint, but the keyboard type says password.
        val element = elementFor(
            ref = "com.example:id/field1",
            hint = null,
            isPassword = false,
            inputType = 0x00000080,
        )
        assertTrue(element.sensitiveField)
        assertNull(element.value)
    }
}
