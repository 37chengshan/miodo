package dev.pocketagent.secrets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The keystore invalidation path, on a JVM: the real AndroidKeyStore does not exist here, so the
 * session is faked and only [AndroidKeystoreCrypto]'s retry logic is exercised. The exception the
 * platform throws is `KeyPermanentlyInvalidatedException`, a subclass of `InvalidKeyException`; the
 * base class is what a JVM test can construct.
 */
class AndroidKeystoreCryptoTest {

    private class FakeSession : KeystoreSession {
        var key: SecretKey = AesGcmCrypto.generate()
        var invalidations = 0
        var initCalls = 0

        /** Thrown by the next [cipher] call (the dead-key case happens at init, not at getEntry). */
        var pendingFailure: GeneralSecurityException? = null

        /** When true, every decryption fails like a key that was invalidated after the ciphertext was written. */
        var deadForDecrypt = false

        override fun cipher(mode: Int, iv: ByteArray?): Cipher {
            initCalls++
            pendingFailure?.let {
                pendingFailure = null
                throw it
            }
            if (deadForDecrypt && mode == Cipher.DECRYPT_MODE) throw InvalidKeyException("permanently invalidated")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            if (mode == Cipher.DECRYPT_MODE) {
                cipher.init(mode, key, GCMParameterSpec(128, requireNotNull(iv)))
            } else {
                cipher.init(mode, key)
            }
            return cipher
        }

        override fun invalidateKey() {
            invalidations++
            key = AesGcmCrypto.generate()
        }
    }

    private val session = FakeSession()
    private val prefs = MemoryKeyValueStore()
    private val store = SecretStore(prefs, AndroidKeystoreCrypto(session))

    @Test
    fun anInvalidatedKeyIsDeletedAndTheWriteSucceeds() {
        val deadKey = session.key
        session.pendingFailure = InvalidKeyException("permanently invalidated")

        store.put(SecretStore.LLM, "sk-test-healed")

        assertEquals("sk-test-healed", store.get(SecretStore.LLM))
        assertEquals("the alias must be deleted once", 1, session.invalidations)
        assertNotSame("a new key must be generated", deadKey, session.key)
        assertTrue(prefs.values.getValue("secret." + SecretStore.LLM).startsWith("v1."))
    }

    @Test
    fun theRetryHappensOnlyOnce() {
        var invalidations = 0
        val alwaysDead = object : KeystoreSession {
            override fun cipher(mode: Int, iv: ByteArray?): Cipher = throw InvalidKeyException("still invalid")

            override fun invalidateKey() {
                invalidations++
            }
        }
        val failing = SecretStore(prefs, AndroidKeystoreCrypto(alwaysDead))
        assertThrows(SecretStoreException::class.java) { failing.put(SecretStore.LLM, "sk-test-never") }
        assertEquals("exactly one regeneration attempt", 1, invalidations)
        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun otherKeystoreFailuresAreNotRetried() {
        session.pendingFailure = GeneralSecurityException("keystore provider broken")
        val error = assertThrows(SecretStoreException::class.java) {
            store.put(SecretStore.LLM, "sk-test-nope")
        }
        assertEquals(0, session.invalidations)
        assertTrue(error.cause is GeneralSecurityException)
        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun aTransientDecryptionFailureKeepsTheCiphertext() {
        store.put(SecretStore.LLM, "sk-test-then-rotated")
        session.deadForDecrypt = true

        assertNull(store.get(SecretStore.LLM))
        // A generic InvalidKeyException is also how AndroidKeyStore reports a busy backend, so the
        // bytes stay until the failure is positively identified as permanent.
        assertEquals(1, prefs.values.size)
        assertEquals(SecretState.Unreadable, store.state(SecretStore.LLM))
        assertTrue("decrypt must not silently regenerate the key", session.invalidations == 0)
    }

    @Test
    fun aWrongIvLengthIsRejectedBeforeTheKeystore() {
        val callsBefore = session.initCalls
        assertThrows(IllegalArgumentException::class.java) {
            AndroidKeystoreCrypto(session).decrypt(ByteArray(8), ByteArray(32))
        }
        assertEquals(callsBefore, session.initCalls)
    }

    @Test
    fun aSecondWriteAfterHealingUsesOneKey() {
        session.pendingFailure = InvalidKeyException("permanently invalidated")
        store.put(SecretStore.LLM, "sk-test-one")
        store.put(SecretStore.ASR, "sk-test-two")
        assertEquals(1, session.invalidations)
        assertEquals("sk-test-one", store.get(SecretStore.LLM))
        assertEquals("sk-test-two", store.get(SecretStore.ASR))
    }
}
