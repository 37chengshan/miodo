package dev.pocketagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiKeyTest {

    @Test
    fun printableAsciiWithoutSpacesIsAccepted() {
        assertNull(ApiKey.problem("sk-test-1234567890abcdef"))
        assertNull(ApiKey.problem("sk-proj-ABC_-.~+/=:?"))
        assertEquals(null, ApiKey.problem("x".repeat(ApiKey.MAX_LENGTH)))
    }

    @Test
    fun rejectedKeysNeverAppearInTheMessage() {
        val withNewline = "sk-test-very-secret\nMORE"
        val message = ApiKey.problem(withNewline)!!
        assertFalse(message.contains("sk-test"))
        assertFalse(message.contains("very-secret"))
        assertTrue(message.contains("ASCII"))

        val chinese = "sk-test-中文密钥"
        assertFalse(ApiKey.problem(chinese)!!.contains("sk-test"))

        assertTrue(ApiKey.problem("sk-test with space")!!.isNotBlank())
        assertTrue(ApiKey.problem("")!!.isNotBlank())
        assertTrue(ApiKey.problem("x".repeat(ApiKey.MAX_LENGTH + 1))!!.contains("太长"))
    }
}
