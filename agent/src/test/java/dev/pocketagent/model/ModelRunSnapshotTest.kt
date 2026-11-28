package dev.pocketagent.model

import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.CipherBlob
import dev.pocketagent.secrets.SecretCrypto
import dev.pocketagent.secrets.SecretState
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0: one snapshot decides what a run calls, and every reader agrees with it.
 *
 * The defect this exists for is a silent one — the settings page shows account B and the run keeps requesting
 * account A — so the test that matters is "three roles set to three models that cannot be confused, each resolved
 * to its own address".
 */
class ModelRunSnapshotTest {

    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())
    private val store = ProviderSettingsStore(kv, secrets)

    private fun account(id: String, providerId: String = "deepseek", baseUrl: String = "https://$id.example", needsKey: Boolean = true) =
        ProviderAccount(
            id = id,
            providerId = if (needsKey) providerId else "ollama",
            name = id,
            flavor = ApiFlavor.OpenAi,
            baseUrl = baseUrl,
            models = listOf(CachedModel("m-$id")),
            typedModels = setOf("m-$id"),
        )

    /** Three accounts, three different models, so a mix-up is a wrong address rather than a same-looking one. */
    private fun threeRoles(): ModelSettingsState = ModelSettingsState(
        accounts = listOf(account("a"), account("b"), account("c")),
        roles = RoleChoices(
            main = ModelRef("a", "m-a"),
            vision = RoleChoice.Model(ModelRef("b", "m-b")),
            mainFallbacks = listOf(ModelRef("c", "m-c")),
        ),
    ).also {
        listOf("a", "b", "c").forEach { id -> secrets.put("llm.profile.$id", "sk-$id") }
        store.write(it)
    }

    @Test
    fun threeRolesResolveToTheirOwnAddressesAndSlots() {
        val state = threeRoles()
        val snapshot = ModelRunSnapshotFactory.resolve(state, store.version(), secrets)

        val main = snapshot.main as RoleBinding.Ready
        val vision = snapshot.vision as RoleBinding.Ready
        assertEquals("a", main.accountId)
        assertEquals("m-a", main.modelId)
        assertEquals("https://a.example", main.baseUrl)
        assertEquals("llm.profile.a", main.keySlot)

        assertEquals("b", vision.accountId)
        assertEquals("m-b", vision.modelId)
        assertEquals("https://b.example", vision.baseUrl)
        assertEquals("llm.profile.b", vision.keySlot)

        assertEquals(1, snapshot.fallbacks.size)
        assertEquals("c", snapshot.fallbacks[0].accountId)
        assertEquals("https://c.example", snapshot.fallbacks[0].baseUrl)
        assertEquals("the chain is main then fallbacks", listOf("a:m-a", "c:m-c"), snapshot.chain.map { "${it.accountId}:${it.modelId}" })
        assertFalse("vision is not main here", snapshot.visionIsMain)
    }

    @Test
    fun theSnapshotCarriesNoKeyEvenWhenEveryAccountHasOne() {
        // It is written into a trace and can end up in a report.
        val snapshot = ModelRunSnapshotFactory.resolve(threeRoles(), 7, secrets)
        assertFalse("no key anywhere in the snapshot: $snapshot", snapshot.toString().contains("sk-"))
        val slots = snapshot.chain.mapNotNull { it.keySlot } + (snapshot.vision as? RoleBinding.Ready)?.keySlot
        assertTrue(
            "every slot is named so a client pairs its address with its own credential: $slots",
            slots.containsAll(listOf("llm.profile.a", "llm.profile.b", "llm.profile.c")),
        )
    }

    @Test
    fun sameAsMainFollowsMainRatherThanACopyOfIt() {
        val state = ModelSettingsState(
            accounts = listOf(account("a")),
            roles = RoleChoices(main = ModelRef("a", "m-a"), vision = RoleChoice.SameAsMain),
        ).also { secrets.put("llm.profile.a", "sk-a") }
        val snapshot = ModelRunSnapshotFactory.resolve(state, 1, secrets)
        assertTrue("the two are the same binding", snapshot.visionIsMain)
        assertEquals(snapshot.main, snapshot.vision)
    }

    @Test
    fun offIsTheDefaultAndIsNotAnError() {
        val state = ModelSettingsState(accounts = listOf(account("a")), roles = RoleChoices(main = ModelRef("a", "m-a")))
            .also { secrets.put("llm.profile.a", "sk-a") }
        val snapshot = ModelRunSnapshotFactory.resolve(state, 1, secrets)
        assertTrue("the vision role defaults to off", snapshot.vision is RoleBinding.Unavailable)
        assertEquals(RoleUnavailable.TurnedOff, (snapshot.vision as RoleBinding.Unavailable).reason)
        assertNull("and that is not a reason a run is blocked", snapshot.blockedBy)
    }

    @Test
    fun eachWayARoleCanBeUnusableHasItsOwnReason() {
        // Five reasons, five different next steps on the page; "not configured" for all of them would send the owner
        // looking in the wrong place.
        fun reason(state: ModelSettingsState): RoleUnavailable? =
            ModelRunSnapshotFactory.resolve(state, 0, secrets).blockedBy

        assertEquals(
            RoleUnavailable.NotChosen,
            reason(ModelSettingsState(accounts = listOf(account("a")))),
        )
        assertEquals(
            RoleUnavailable.AccountGone,
            reason(ModelSettingsState(accounts = emptyList(), roles = RoleChoices(main = ModelRef("gone", "m")))),
        )
        assertEquals(
            RoleUnavailable.NoAddress,
            reason(ModelSettingsState(accounts = listOf(account("a", baseUrl = "")), roles = RoleChoices(main = ModelRef("a", "m-a")))),
        )
        assertEquals(
            "a keyed provider with no key",
            RoleUnavailable.NoKey,
            reason(ModelSettingsState(accounts = listOf(account("a")), roles = RoleChoices(main = ModelRef("a", "m-a")))),
        )
    }

    @Test
    fun aLocalServerIsReadyWithoutAnyKeyAtAll() {
        // M8: Ollama and LM Studio have no key, and the pair used to refuse them.
        val state = ModelSettingsState(
            accounts = listOf(account("ollama-1", providerId = "ollama", baseUrl = "http://127.0.0.1:11434/v1", needsKey = false)),
            roles = RoleChoices(main = ModelRef("ollama-1", "llama3.1")),
        )
        val snapshot = ModelRunSnapshotFactory.resolve(state, 1, secrets)
        val main = snapshot.main as RoleBinding.Ready
        assertNull("a keyless provider carries no slot", main.keySlot)
        assertEquals("http://127.0.0.1:11434/v1", main.baseUrl)
    }

    @Test
    fun anUnreadableKeyIsNotNoKey() {
        // The entry is the owner's and may come back; reporting "no key" would invite them to paste a second one.
        val state = ModelSettingsState(accounts = listOf(account("a")), roles = RoleChoices(main = ModelRef("a", "m-a")))
        // A crypto that cannot decrypt: the entry stays, [SecretStore.state] reports Unreadable, and nothing is deleted.
        val failing = SecretStore(kv, BrokenCrypto())
        failing.put("llm.profile.a", "sk-a")
        val snapshot = ModelRunSnapshotFactory.resolve(state, 1, failing)
        assertEquals(RoleUnavailable.KeyUnreadable, (snapshot.main as RoleBinding.Unavailable).reason)
    }

    @Test
    fun theVersionIsMonotonicAndChangesOnEveryWrite() {
        // The fencing token a late fetch or probe reports back.
        val before = store.version()
        store.write(ModelSettingsState(accounts = listOf(account("a"))))
        val after = store.version()
        assertTrue("a write bumps the version: $before -> $after", after > before)
        store.write(ModelSettingsState(accounts = listOf(account("a"))))
        assertTrue("even when the state is equal", store.version() > after)
    }

    @Test
    fun aSnapshotSurvivesARestartUnchanged() {
        // The whole point of storing it: the same three roles come back from disk, by the same ids.
        val written = threeRoles()
        val reopened = ProviderSettingsStore(MemoryKeyValueStore().also { fresh ->
            // A second process over the same bytes: encode once, decode once.
            fresh.put("provider_settings_v1", encodeForTest(written))
            fresh.put("provider_settings_version", "3")
        }, secrets)
        val state = reopened.read()
        assertEquals(3L, reopened.version())
        val snapshot = ModelRunSnapshotFactory.resolve(state, reopened.version(), secrets)
        assertEquals(
            listOf("a:m-a", "c:m-c"),
            snapshot.chain.map { "${it.accountId}:${it.modelId}" },
        )
        assertEquals("b:m-b", (snapshot.vision as RoleBinding.Ready).let { "${it.accountId}:${it.modelId}" })
        assertNotNull(snapshot.main)
    }

    /** Encrypts nothing readable: a keystore hiccup, which must keep the entry rather than delete it. */
    private class BrokenCrypto : SecretCrypto {
        override fun encrypt(plain: ByteArray): CipherBlob = CipherBlob(ByteArray(12), plain)
        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray = throw IllegalStateException("unreadable")
    }

    /** Uses the store's own encoder by writing through one store and reading the raw value back. */
    private fun encodeForTest(state: ModelSettingsState): String {
        val scratch = MemoryKeyValueStore()
        ProviderSettingsStore(scratch, secrets).write(state)
        return requireNotNull(scratch.get("provider_settings_v1"))
    }
}
