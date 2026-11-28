package dev.pocketagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M1: one provider catalogue, with the fields a page needs to draw a row and a form.
 *
 * The defect is a table that was two tables: the app offered seven providers and the agent knew eleven, and nothing
 * said which category or which logo a provider was. The tests below are about the *data* — that every entry is
 * complete, that a search box finds it, and that the five categories the owner sees are the five that exist.
 */
class ProviderCatalogTest {

    private val categories = ProviderCategory.entries

    @Test
    fun everyEntryCanBeDrawnAndFilledIn() {
        for (entry in ProviderCatalog.all) {
            assertTrue("${entry.id} needs an id", entry.id.isNotBlank())
            assertTrue("${entry.id} needs a Chinese name", entry.nameZh.isNotBlank())
            assertTrue("${entry.id} needs an English name", entry.nameEn.isNotBlank())
            assertTrue("${entry.id} needs a logo the page can resolve", entry.logo.startsWith("ic_provider_"))
            assertTrue("${entry.id} needs a brand colour", Regex("^#[0-9A-Fa-f]{6}$").matches(entry.brandColor))
            assertTrue("${entry.id} needs a category from the five", entry.category in categories)
        }
    }

    @Test
    fun theFiveCategoriesAreExactlyTheOnesTheOwnerSees() {
        assertEquals(
            listOf("subscription", "official", "aggregator", "local", "custom"),
            categories.map { it.wire },
        )
        // Every category has at least one provider, or the group header would be an empty section.
        for (category in categories) {
            assertTrue("no provider in $category", ProviderCatalog.all.any { it.category == category })
        }
    }

    @Test
    fun theAddressAndModelOfEverySelfContainedEntryNormalizeToSomethingUsable() {
        for (entry in ProviderCatalog.all.filter { it.selfContained }) {
            val base = Providers.normalize(entry.spec, entry.baseUrl)
            assertTrue("${entry.id} must not end with /: $base", !base.endsWith("/"))
            assertTrue("${entry.id} must be http(s): $base", base.startsWith("http"))
        }
    }

    @Test
    fun anEntryWithNoAddressSaysSoRatherThanInventingOne() {
        // Three of them, each for its own reason: the owner's endpoint, a subscription whose address is unconfirmed,
        // and one whose protocol the owner picks.
        val unset = ProviderCatalog.all.filter { it.baseUrl.isEmpty() }.map { it.id }
        // Open Design's endpoint is confirmed (tt 11-28); Command Code's is not, so that one must not be invented.
        assertTrue("an unconfirmed subscription: $unset", unset.contains("command-code"))
        assertTrue("the escape hatch never has an address of its own", unset.contains("custom"))
        for (entry in ProviderCatalog.all.filter { it.baseUrl.isEmpty() }) {
            assertFalse("${entry.id} cannot be added in one tap without an address", entry.selfContained)
        }
    }

    @Test
    fun aSearchBoxFindsAProviderByNameInEitherLanguageOrById() {
        assertEquals(listOf("deepseek"), ProviderCatalog.search("deep").map { it.id })
        assertEquals(listOf("zhipu"), ProviderCatalog.search("智谱").map { it.id })
        assertEquals(listOf("dashscope"), ProviderCatalog.search("百炼").map { it.id })
        assertEquals(listOf("siliconflow"), ProviderCatalog.search("硅基").map { it.id })
        assertEquals(listOf("ollama"), ProviderCatalog.search("ollama").map { it.id })
        // A category name and a host both narrow, because an owner types either.
        assertTrue(ProviderCatalog.search("local").all { it.category == ProviderCategory.Local })
        assertEquals(listOf("deepseek"), ProviderCatalog.search("api.deepseek.com").map { it.id })
        // A blank box is everything, not nothing.
        assertEquals(ProviderCatalog.all, ProviderCatalog.search(""))
        assertEquals(ProviderCatalog.all, ProviderCatalog.search(null))
        assertEquals(emptyList<ProviderEntry>(), ProviderCatalog.search("no-such-provider"))
    }

    @Test
    fun theSubscriptionProvidersTheOwnerNamedArePresent() {
        // Command Code and OpenCode were named by tt; Open Design is the one whose endpoint the owner supplies.
        for (id in listOf("command-code", "opencode", "open-design")) {
            val entry = ProviderCatalog.byId(id)
            assertNotNull("missing subscription provider $id", entry)
            assertEquals("$id is a subscription", ProviderCategory.Subscription, entry!!.category)
            assertTrue("$id is vision-capable", entry.vision)
        }
    }

    @Test
    fun anUnconfirmedAddressSaysSoInsteadOfGuessing() {
        // A guessed address sends the owner's key to the wrong host; "verify this" is the honest row.
        val unverified = ProviderCatalog.all.filter { it.needsVerification }.map { it.id }
        assertTrue("command-code has no confirmed endpoint: $unverified", "command-code" in unverified)
        assertTrue("opencode's came from a preset list, not its page: $unverified", "opencode" in unverified)
        // Everything the owner can add in one tap must have been checked, or the form says so.
        for (entry in ProviderCatalog.all.filter { it.selfContained }) {
            assertFalse("${entry.id} can be added in one tap, so its address must be confirmed", entry.needsVerification)
        }
    }

    @Test
    fun everyLocalServerIsKeylessAndEveryOtherProviderIsNot() {
        for (entry in ProviderCatalog.all) {
            val local = entry.category == ProviderCategory.Local
            assertEquals("${entry.id}: local providers need no key", !local, entry.needsKey)
        }
    }

    @Test
    fun aFullyCustomProviderCarriesTheFieldsTheOwnerSupplies() {
        // tt: name, protocol, address, key (may be empty), whether it sees a picture, and models fetched or typed.
        val custom = ProviderCatalog.custom
        assertEquals(ProviderCategory.Custom, custom.category)
        assertEquals("a pasted OpenAI address belongs to OpenAI, not to the escape hatch", "openai",
            ProviderCatalog.forHost("https://api.openai.com/v1/chat/completions")?.id)
        assertNull("and the escape hatch has no address of its own", ProviderCatalog.forHost("https://nothing.example"))
        val account = ProviderAccount(
            id = "mine",
            providerId = custom.id,
            name = "My proxy",
            flavor = ApiFlavor.Anthropic,
            baseUrl = "https://proxy.example/v1",
            visionDeclared = true,
        )
        assertEquals("the owner picks the protocol", ApiFlavor.Anthropic, account.flavor)
        assertEquals("and the declaration wins over the catalogue's default", true, account.seesImages)
        assertEquals("an Anthropic-shaped custom account borrows that adapter", Providers.ANTHROPIC, account.wireId)
        assertTrue("a custom endpoint may have no key at all", account.needsKey)
    }

    @Test
    fun aTypedHostIsMatchedByItsMostSpecificPath() {
        // Two entries can share a host: the more specific path is the one the owner meant.
        assertEquals("openrouter", ProviderCatalog.forHost("https://openrouter.ai/api/v1/models")?.id)
        assertEquals("deepseek", ProviderCatalog.forHost("https://api.deepseek.com/v1/chat/completions")?.id)
        assertNull(ProviderCatalog.forHost("https://unknown.example/v1"))
        assertEquals("deepseek", ProviderCatalog.forBaseUrl("https://api.deepseek.com")?.id)
        assertNull(ProviderCatalog.forBaseUrl(""))
    }

    @Test
    fun everyKeyPrefixNamesAProviderThatDeclaresIt() {
        // The paste hint is derived from these, so a prefix with no owner would be a hint pointing nowhere.
        val prefixes = ProviderCatalog.all.flatMap { entry -> entry.keyPrefixes.map { it to entry.id } }
        assertTrue("someone must declare a prefix", prefixes.isNotEmpty())
        assertEquals("anthropic", prefixes.first { it.first == "sk-ant-" }.second)
        for ((prefix, id) in prefixes) {
            assertNotNull("$prefix is declared by a provider that exists", ProviderCatalog.byId(id))
            assertTrue("$prefix is not blank", prefix.isNotBlank())
        }
    }

    @Test
    fun theDefaultAddressAndModelComeFromTheEntryNotFromACopy() {
        assertEquals("https://api.deepseek.com", ProviderCatalog.defaultBaseUrl("deepseek"))
        assertEquals("deepseek-chat", ProviderCatalog.defaultModel("deepseek"))
        assertEquals("https://amr-link.open-design.ai/v1", ProviderCatalog.defaultBaseUrl("open-design"))
        assertEquals("", ProviderCatalog.defaultBaseUrl("command-code"))
        assertEquals("an unknown provider needs a key: refusing is the safe way", true, ProviderCatalog.needsKey("nope"))
        assertFalse("and is assumed not to see a picture", ProviderCatalog.declaresVision("nope"))
    }
}
