package dev.pocketagent.model

import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The account a legacy setting becomes must be **named after what it actually is**.
 *
 * Found on emulator-5554: the seeded Open Design account was migrated with the name "Custom", the catalogue's generic
 * English name for the escape-hatch entry — because the legacy setting's provider id was `custom` (the owner had
 * pasted their own endpoint) while its address was Open Design's. The page then showed a service called "Custom" at
 * amr-link.open-design.ai, which names nothing and reads like a bug in the catalogue.
 */
class LegacyAccountNamingTest {

    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())
    private val store = ProviderSettingsStore(kv, secrets)

    private fun legacy(provider: String = Providers.CUSTOM, baseUrl: String, model: String = "deepseek-v4-pro") =
        ModelSettings(provider = provider, baseUrl = baseUrl, model = model)

    @Test
    fun aMigratedCustomAccountIsNamedAfterTheCatalogueEntryItsAddressBelongsTo() {
        // The exact seeded shape: provider `custom`, Open Design's address.
        val account = store.migrate(legacy(baseUrl = "https://amr-link.open-design.ai/v1")).accounts.single()
        assertEquals("Open Design", account.name)
        assertEquals("and its identity is unchanged: a custom endpoint is still a custom endpoint", "custom", account.providerId)
    }

    @Test
    fun anAddressWithNoCatalogueEntryIsNamedAfterItsHost() {
        val account = store.migrate(legacy(baseUrl = "https://llm.proxy.example/v1")).accounts.single()
        assertEquals("llm.proxy.example", account.name)
        assertEquals("custom", account.providerId)
    }

    @Test
    fun aCatalogueProviderKeepsItsOwnName() {
        val account = store.migrate(legacy(provider = Providers.DEEPSEEK, baseUrl = "https://api.deepseek.com")).accounts.single()
        assertEquals("DeepSeek", account.name)
    }

    @Test
    fun anAddressThatCannotBeParsedFallsBackToTheOwnersProviderName() {
        // Never an empty row: the page shows something, and it is at least the id the owner used.
        val account = store.migrate(legacy(provider = Providers.CUSTOM, baseUrl = "")).accounts.single()
        assertTrue("a name must exist", account.name.isNotBlank())
        assertNotEquals("and it is not an empty host", " ", account.name)
    }

    @Test
    fun anExistingGenericCustomAccountIsRenamedTheNextTimeItIsRead() {
        // Upgraded builds already wrote "Custom" into the store, so a value-only fix would leave every existing
        // emulator showing the same wrong row. Reading repairs it.
        secrets.put("llm.profile.mine", "sk-open-design")
        store.write(
            ModelSettingsState(
                accounts = listOf(
                    ProviderAccount(
                        id = "mine",
                        providerId = "custom",
                        // Exactly the catalogue's generic English name, which is what migration produced.
                        name = ProviderCatalog.custom.nameEn,
                        flavor = ApiFlavor.OpenAi,
                        baseUrl = "https://amr-link.open-design.ai/v1",
                    ),
                ),
                roles = RoleChoices(main = ModelRef("mine", "deepseek-v4-pro")),
            ),
        )

        val repaired = store.read().accounts.single()

        assertEquals("Open Design", repaired.name)
        assertEquals("and the id did not move, so its key is still found", "llm.profile.mine", repaired.keySlot)
        assertEquals("and the role still names it", ModelRef("mine", "deepseek-v4-pro"), store.read().roles.main)
    }

    @Test
    fun theRepairedNameIsWhatTheNextWritePersists() {
        // A read must not write (an earlier P0: an empty read once wiped a migration). So the repair is in memory, and
        // the first real write after it — any account edit — is what makes it durable. Pinned because "the page looks
        // right until something saves" is exactly the kind of half-fix worth catching here.
        store.write(
            ModelSettingsState(
                accounts = listOf(
                    ProviderAccount(
                        id = "mine",
                        providerId = "custom",
                        name = ProviderCatalog.custom.nameEn,
                        flavor = ApiFlavor.OpenAi,
                        baseUrl = "https://amr-link.open-design.ai/v1",
                    ),
                ),
            ),
        )
        val versionBefore = store.version()
        assertEquals("Open Design", store.read().accounts.single().name)
        assertEquals("the read itself wrote nothing", versionBefore, store.version())

        // Any write of the state a page just read carries the repaired name with it.
        val asRead = store.read()
        store.write(asRead)
        assertTrue(
            "the stored document now says Open Design",
            requireNotNull(kv.get("provider_settings_v1")).contains("Open Design"),
        )
    }

    @Test
    fun anOwnerWhoNamedTheirOwnAccountKeepsThatName() {
        // The repair only replaces the generic catalogue name; a name a person typed is theirs.
        store.write(
            ModelSettingsState(
                accounts = listOf(
                    ProviderAccount(
                        id = "mine",
                        providerId = "custom",
                        name = "我的 Open Design",
                        flavor = ApiFlavor.OpenAi,
                        baseUrl = "https://amr-link.open-design.ai/v1",
                    ),
                ),
            ),
        )
        assertEquals("我的 Open Design", store.read().accounts.single().name)
    }

    @Test
    fun aNamedCatalogueAccountIsNotTouchedEvenWhenItHasTheGenericName() {
        // A DeepSeek account literally called "Custom" is the owner's choice; only a *custom endpoint* whose name is
        // still the catalogue's own generic default is repaired.
        store.write(
            ModelSettingsState(
                accounts = listOf(
                    ProviderAccount(
                        id = "d",
                        providerId = "deepseek",
                        name = ProviderCatalog.custom.nameEn,
                        flavor = ApiFlavor.OpenAi,
                        baseUrl = "https://api.deepseek.com",
                    ),
                ),
            ),
        )
        assertEquals(ProviderCatalog.custom.nameEn, store.read().accounts.single().name)
    }
}
