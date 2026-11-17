package dev.pocketagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ApiKeyTest {

    @Test
    fun printableAsciiWithoutSpacesIsAccepted() {
        assertNull(ApiKey.problem("sk-test-1234567890abcdef"))
        assertNull(ApiKey.problem("sk-proj-ABC_-.~+/=:?"))
        assertNull(ApiKey.problem("x".repeat(ApiKey.MAX_LENGTH)))
    }

    @Test
    fun eachBadKeyHasItsReason() {
        assertEquals(ApiKey.Problem.BadCharacters, ApiKey.problem("sk-test-very-secret\nMORE"))
        assertEquals(ApiKey.Problem.BadCharacters, ApiKey.problem("sk-test-中文密钥"))
        assertEquals(ApiKey.Problem.BadCharacters, ApiKey.problem("sk-test with space"))
        assertEquals(ApiKey.Problem.Empty, ApiKey.problem(""))
        assertEquals(ApiKey.Problem.TooLong, ApiKey.problem("x".repeat(ApiKey.MAX_LENGTH + 1)))
    }
}
