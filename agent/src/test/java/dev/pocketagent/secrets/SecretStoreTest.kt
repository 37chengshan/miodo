package dev.pocketagent.secrets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException

class SecretStoreTest {

    private val prefs = MemoryKeyValueStore()
    private val crypto = AesGcmCrypto()
    private val store = SecretStore(prefs, crypto)

    @Test
    fun roundTripsASecret() {
        store.put(SecretStore.LLM, "sk-test-1234567890")
        assertEquals("sk-test-1234567890", store.get(SecretStore.LLM))
        assertTrue(store.has(SecretStore.LLM))
    }

    @Test
    fun idsAreIndependent() {
        store.put(SecretStore.LLM, "sk-test-llm")
        store.put(SecretStore.ASR, "sk-test-asr")
        assertEquals("sk-test-llm", store.get(SecretStore.LLM))
        assertEquals("sk-test-asr", store.get(SecretStore.ASR))
        store.remove(SecretStore.LLM)
        assertNull(store.get(SecretStore.LLM))
        assertEquals("sk-test-asr", store.get(SecretStore.ASR))
    }

    @Test
    fun unknownIdIsAbsent() {
        assertNull(store.get("nope"))
        assertFalse(store.has("nope"))
    }

    @Test
    fun removeDeletesTheEntry() {
        store.put(SecretStore.LLM, "sk-test-1")
        store.remove(SecretStore.LLM)
        assertNull(store.get(SecretStore.LLM))
        assertFalse(prefs.values.containsKey("secret." + SecretStore.LLM))
        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun aRefusedDeleteIsReportedAndTheCiphertextStays() {
        // Review P0-1b: a delete that did not land must not be reported as done — the old ciphertext is still the
        // one a request would send.
        store.put(SecretStore.LLM, "sk-test-keep")
        prefs.refuseWrites = true
        assertFalse("the device refused the delete", store.remove(SecretStore.LLM))
        prefs.refuseWrites = false
        assertEquals("sk-test-keep", store.get(SecretStore.LLM))
    }

    @Test
    fun aRefusedRestoreIsReportedAndTheSameSnapshotCanRetry() {
        store.put(SecretStore.LLM, "sk-test-old")
        val snapshot = store.snapshot(SecretStore.LLM)
        store.put(SecretStore.LLM, "sk-test-new")
        prefs.refuseWrites = true
        assertFalse("the rollback did not land", store.restore(SecretStore.LLM, snapshot))
        prefs.refuseWrites = false
        assertEquals("the newer value is still what is stored", "sk-test-new", store.get(SecretStore.LLM))
        assertTrue("once the device accepts writes the snapshot restores", store.restore(SecretStore.LLM, snapshot))
        assertEquals("sk-test-old", store.get(SecretStore.LLM))
    }

    @Test
    fun blankSecretRemovesInsteadOfStoring() {
        store.put(SecretStore.LLM, "sk-test-1")
        store.put(SecretStore.LLM, "   ")
        assertNull(store.get(SecretStore.LLM))
        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun diskNeverHoldsThePlaintext() {
        val secret = "sk-test-plaintext-never-on-disk"
        store.put(SecretStore.LLM, secret)
        val raw = prefs.values.getValue("secret." + SecretStore.LLM)
        assertFalse(raw.contains(secret))
        assertFalse(raw.contains("sk-test"))
        assertTrue(raw.startsWith("v1."))
    }

    @Test
    fun sameSecretEncryptsDifferentlyEveryTime() {
        store.put(SecretStore.LLM, "sk-test-same")
        val first = prefs.values.getValue("secret." + SecretStore.LLM)
        store.put(SecretStore.LLM, "sk-test-same")
        val second = prefs.values.getValue("secret." + SecretStore.LLM)
        assertNotEquals(first, second)
    }

    @Test
    fun clearedKeystoreReturnsNullAndDropsTheEntry() {
        store.put(SecretStore.LLM, "sk-test-lost")
        // A restored device: same bytes, a different keystore key.
        val afterRestore = SecretStore(prefs, AesGcmCrypto())
        assertNull(afterRestore.get(SecretStore.LLM))
        assertTrue(prefs.values.isEmpty())
        assertFalse(afterRestore.has(SecretStore.LLM))
    }

    @Test
    fun anInvalidatedKeyIsReportedUnreadableInsteadOfCrashing() {
        store.put(SecretStore.LLM, "sk-test-lost")
        val rotated = SecretStore(prefs, RotatedCrypto())
        assertNull(rotated.get(SecretStore.LLM))
        assertEquals(SecretState.Unreadable, rotated.state(SecretStore.LLM))
    }

    @Test
    fun aGenericInvalidKeyExceptionKeepsTheCiphertext() {
        // AndroidKeyStore also wraps transient backend failures in InvalidKeyException; only a
        // permanently invalidated key may be deleted, and that arrives as a different type.
        store.put(SecretStore.LLM, "sk-test-keep-on-invalid-key")
        val broken = SecretStore(prefs, TransientKeyCrypto())
        assertNull(broken.get(SecretStore.LLM))
        assertEquals("a transient failure is not proof of corruption", 1, prefs.values.size)
        assertEquals("sk-test-keep-on-invalid-key", store.get(SecretStore.LLM))
    }

    @Test
    fun stateDistinguishesAbsentUnreadableAndReadable() {
        assertEquals(SecretState.Absent, store.state(SecretStore.LLM))
        store.put(SecretStore.LLM, "sk-test-state")
        assertEquals(SecretState.Readable("sk-test-state"), store.state(SecretStore.LLM))
        prefs.put("secret." + SecretStore.LLM, "v1.AAAA.BBBB")
        assertEquals(SecretState.Unreadable, store.state(SecretStore.LLM))
        assertTrue("state() never deletes", prefs.values.containsKey("secret." + SecretStore.LLM))
    }

    @Test
    fun readableNeverPrintsTheSecret() {
        store.put(SecretStore.LLM, "sk-test-hidden")
        val state = store.state(SecretStore.LLM)
        assertFalse(state.toString().contains("sk-test-hidden"))
    }

    @Test
    fun aRefusedReplacementKeepsThePreviousCiphertext() {
        store.put(SecretStore.LLM, "sk-test-previous")
        prefs.refuseWrites = true
        assertThrows(SecretStoreException::class.java) { store.put(SecretStore.LLM, "sk-test-new") }
        prefs.refuseWrites = false
        assertEquals("the saved key must survive a refused overwrite", "sk-test-previous", store.get(SecretStore.LLM))
    }

    @Test
    fun aRefusedWriteNeverDeletesAnotherInstancesValue() {
        // Two stores on one prefs file; the failing writer must not remove what the other saved.
        val first = SecretStore(prefs, crypto)
        val second = SecretStore(prefs, crypto)
        first.put(SecretStore.LLM, "sk-test-first")
        second.put(SecretStore.LLM, "sk-test-second")
        prefs.refuseWrites = true
        assertThrows(SecretStoreException::class.java) { first.put(SecretStore.LLM, "sk-test-third") }
        prefs.refuseWrites = false
        assertEquals("sk-test-second", second.get(SecretStore.LLM))
    }

    @Test
    fun corruptCiphertextIsDropped() {
        prefs.put("secret." + SecretStore.LLM, "v1.not-base64!!.also-not-base64!!")
        assertNull(store.get(SecretStore.LLM))
        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun unknownFormatIsDropped() {
        prefs.put("secret." + SecretStore.LLM, "v0.AAAA.BBBB")
        assertNull(store.get(SecretStore.LLM))
        assertTrue(prefs.values.isEmpty())
        prefs.put("secret." + SecretStore.LLM, "just-a-string")
        assertNull(store.get(SecretStore.LLM))
        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun encryptionFailureSurfacesWithoutTheSecret() {
        val secret = "sk-test-very-secret-value"
        val failing = SecretStore(MemoryKeyValueStore().also { it.put("x", "y") }, FailingCrypto())
        val error = assertThrows(SecretStoreException::class.java) {
            failing.put(SecretStore.LLM, secret)
        }
        assertFalse(error.message.orEmpty().contains(secret))
        assertFalse(error.message.orEmpty().contains("sk-test"))
        var cause = error.cause
        while (cause != null) {
            assertFalse(cause.message.orEmpty().contains(secret))
            cause = cause.cause
        }
    }

    @Test
    fun toStringAndMessagesNeverCarryTheSecret() {
        val secret = "sk-test-should-not-appear"
        store.put(SecretStore.LLM, secret)
        assertFalse(store.toString().contains(secret))
        assertEquals("dev.pocketagent.secrets.SecretStore", store.javaClass.name)
        // A failed save of a *bad* id must not echo the value either.
        val error = assertThrows(IllegalArgumentException::class.java) {
            store.put("", secret)
        }
        assertFalse(error.message.orEmpty().contains(secret))
    }

    @Test
    fun aTransientProviderFailureKeepsTheCiphertext() {
        store.put(SecretStore.LLM, "sk-test-keep-me")
        val broken = SecretStore(prefs, BrokenProviderCrypto())
        assertNull(broken.get(SecretStore.LLM))
        assertEquals("a provider hiccup is not proof the bytes are unreadable", 1, prefs.values.size)
        // And the real crypto still reads it afterwards.
        assertEquals("sk-test-keep-me", store.get(SecretStore.LLM))
    }

    @Test
    fun aRefusedWriteIsReportedAndLeavesNothingBehind() {
        prefs.refuseWrites = true
        val error = assertThrows(SecretStoreException::class.java) {
            store.put(SecretStore.LLM, "sk-test-not-stored")
        }
        assertFalse(error.message.orEmpty().contains("sk-test"))
        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun aStaleReadNeverDeletesAKeySavedInTheMeantime() {
        store.put(SecretStore.LLM, "sk-test-old")
        // While the old value is being decrypted, another thread saves a new key (the real race).
        val replacing = object : SecretCrypto {
            private val real = crypto
            override fun encrypt(plain: ByteArray): CipherBlob = real.encrypt(plain)
            override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
                val fresh = real.encrypt("sk-test-new".toByteArray())
                prefs.put("secret." + SecretStore.LLM, "v1." + b64(fresh.iv) + "." + b64(fresh.ciphertext))
                throw java.security.InvalidKeyException("old key invalidated")
            }
        }
        assertNull(SecretStore(prefs, replacing).get(SecretStore.LLM))
        assertEquals("the newer key must survive the stale delete", 1, prefs.values.size)
        assertEquals("sk-test-new", store.get(SecretStore.LLM))
    }

    private fun b64(bytes: ByteArray): String = java.util.Base64.getEncoder().encodeToString(bytes)

    @Test
    fun hasReflectsDecryptability() {
        store.put(SecretStore.ASR, "sk-test-live")
        assertTrue(store.has(SecretStore.ASR))
        prefs.put("secret." + SecretStore.ASR, "v1.AAAA.BBBB")
        assertFalse(store.has(SecretStore.ASR))
    }

    @Test
    fun aRefusedWriteRestoresTheCiphertextEvenWhenTheCommitClearedMemory() {
        val losing = LosingStore()
        val storeOnLosing = SecretStore(losing, crypto)
        storeOnLosing.put(SecretStore.LLM, "sk-test-must-survive")
        val saved = losing.values.getValue("secret." + SecretStore.LLM)

        losing.failPuts = true
        assertThrows(SecretStoreException::class.java) { storeOnLosing.put(SecretStore.LLM, "sk-test-new") }
        losing.failPuts = false

        assertEquals("the previous ciphertext is put back", saved, losing.values.getValue("secret." + SecretStore.LLM))
        assertEquals("sk-test-must-survive", storeOnLosing.get(SecretStore.LLM))
    }

    /**
     * OCR-F3 #4: an UnrecoverableKeyException wrapping the *Android* backend exception
     * (`android.security.KeyStoreException`) is a transient failure, not corruption: the ciphertext
     * must survive a read that could not decrypt it.
     */
    @Test
    fun anAndroidBackendFailureWrappedInUnrecoverableKeepsTheCiphertext() {
        store.put(SecretStore.LLM, "sk-test-backend")
        val broken = SecretStore(prefs, AndroidBackendCrypto())

        assertNull(broken.get(SecretStore.LLM))
        assertEquals(SecretState.Unreadable, broken.state(SecretStore.LLM))
        assertEquals("the backend failed, the record did not", "sk-test-backend", store.get(SecretStore.LLM))
    }

    @Test
    fun snapshotAndRestoreRoundTripTheExactCiphertext() {
        store.put(SecretStore.LLM, "sk-test-snapshot")
        val raw = prefs.values.getValue("secret." + SecretStore.LLM)
        val snapshot = store.snapshot(SecretStore.LLM)
        store.put(SecretStore.LLM, "sk-test-replaced")
        assertNotEquals(raw, prefs.values.getValue("secret." + SecretStore.LLM))

        store.restore(SecretStore.LLM, snapshot)

        assertEquals(raw, prefs.values.getValue("secret." + SecretStore.LLM))
        assertEquals("sk-test-snapshot", store.get(SecretStore.LLM))
    }

    @Test
    fun anAbsentSnapshotRemovesTheEntryOnRestore() {
        val snapshot = store.snapshot(SecretStore.LLM)
        assertEquals(SecretSnapshot.Absent, snapshot)
        store.put(SecretStore.LLM, "sk-test-wrote")
        store.restore(SecretStore.LLM, snapshot)
        assertNull(store.get(SecretStore.LLM))
        assertTrue(prefs.values.isEmpty())
    }

    /**
     * OCR-F3 #4: the two classes named KeyStoreException are both "the backend failed right now".
     * The Android one is matched by name (it only exists on device), so its spelling is asserted
     * directly rather than by loading the class.
     */
    @Test
    fun bothKeystoreExceptionClassesCountAsBackendFailures() {
        assertTrue(SecretStore.isKeystoreBackendFailureName("java.security.KeyStoreException"))
        assertTrue(SecretStore.isKeystoreBackendFailureName("android.security.KeyStoreException"))
        assertFalse(SecretStore.isKeystoreBackendFailureName("java.security.UnrecoverableKeyException"))
        assertFalse(SecretStore.isKeystoreBackendFailureName("javax.crypto.AEADBadTagException"))
    }
}
