package dev.pocketagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProvidersTest {

    @Test
    fun blankUrlsFallBackToTheProviderDefault() {
        assertEquals("https://api.deepseek.com/v1", Providers.normalize("deepseek", ""))
        assertEquals("https://api.deepseek.com/v1", Providers.normalize("deepseek", "   "))
        assertEquals("https://api.deepseek.com/v1", Providers.normalize("deepseek", null))
        assertEquals("https://api.openai.com/v1", Providers.normalize("openai", ""))
        assertEquals("https://openrouter.ai/api/v1", Providers.normalize("openrouter", ""))
        assertEquals("https://api.siliconflow.cn/v1", Providers.normalize("siliconflow", ""))
        assertEquals("https://api.anthropic.com", Providers.normalize("anthropic", ""))
        assertEquals("https://generativelanguage.googleapis.com", Providers.normalize("gemini", ""))
    }

    @Test
    fun fillsInTheVersionSegment() {
        assertEquals("https://api.deepseek.com/v1", Providers.normalize("deepseek", "https://api.deepseek.com"))
        assertEquals("https://api.deepseek.com/v1", Providers.normalize("deepseek", "https://api.deepseek.com/"))
        assertEquals("https://api.deepseek.com/v1", Providers.normalize("deepseek", "https://api.deepseek.com//"))
        assertEquals("https://api.deepseek.com/v1", Providers.normalize("deepseek", "api.deepseek.com"))
        assertEquals("https://api.deepseek.com/v1", Providers.normalize("deepseek", "API.DEEPSEEK.COM"))
    }

    @Test
    fun keepsExactlyOneVersionSegment() {
        assertEquals("https://api.deepseek.com/v1", Providers.normalize("deepseek", "https://api.deepseek.com/v1"))
        assertEquals("https://api.deepseek.com/v1", Providers.normalize("deepseek", "https://api.deepseek.com/v1/"))
        assertEquals("https://api.deepseek.com/v1", Providers.normalize("deepseek", "https://api.deepseek.com//v1//"))
        assertEquals("https://host.example/v2", Providers.normalize("custom", "https://host.example/v2"))
        assertEquals("https://host.example/v1beta", Providers.normalize("custom", "https://host.example/v1beta"))
    }

    @Test
    fun stripsAPastedEndpoint() {
        assertEquals(
            "https://api.deepseek.com/v1",
            Providers.normalize("deepseek", "https://api.deepseek.com/chat/completions"),
        )
        assertEquals(
            "https://api.deepseek.com/v1",
            Providers.normalize("deepseek", "https://api.deepseek.com/v1/chat/completions"),
        )
        assertEquals(
            "https://api.deepseek.com/v1",
            Providers.normalize("deepseek", "https://api.deepseek.com/v1/chat/completions/"),
        )
        assertEquals("https://host.example/v1", Providers.normalize("custom", "https://host.example/v1/models"))
        assertEquals(
            "https://api.anthropic.com",
            Providers.normalize("anthropic", "https://api.anthropic.com/v1/messages"),
        )
        assertEquals(
            "https://api.anthropic.com",
            Providers.normalize("anthropic", "https://api.anthropic.com/v1"),
        )
    }

    @Test
    fun stripsAGeminiModelEndpoint() {
        assertEquals(
            "https://generativelanguage.googleapis.com",
            Providers.normalize("gemini", "https://generativelanguage.googleapis.com/v1beta"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com",
            Providers.normalize(
                "gemini",
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent",
            ),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com",
            Providers.normalize(
                "gemini",
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent",
            ),
        )
    }

    @Test
    fun toleratesSpacesCaseAndQueryTails() {
        assertEquals(
            "https://api.deepseek.com/v1",
            Providers.normalize("deepseek", "  https://api.deepseek.com/v1  "),
        )
        assertEquals(
            "https://api.deepseek.com/v1",
            Providers.normalize("deepseek", "https://api.deepseek.com/v1?foo=bar#frag"),
        )
        assertEquals(
            "https://api.deepseek.com/V1",
            Providers.normalize("deepseek", "HTTPS://API.DEEPSEEK.COM/V1"),
        )
    }

    @Test
    fun keepsHttpForLanAndLoopback() {
        assertEquals("http://192.168.1.5:8080/v1", Providers.normalize("custom", "192.168.1.5:8080"))
        assertEquals("http://localhost:11434/v1", Providers.normalize("custom", "localhost:11434"))
        assertEquals("http://127.0.0.1:8080/v1", Providers.normalize("custom", "127.0.0.1:8080"))
        assertEquals("http://10.0.0.7/v1", Providers.normalize("custom", "http://10.0.0.7"))
        assertEquals("https://api.example.com/v1", Providers.normalize("custom", "api.example.com"))
    }

    @Test
    fun keepsAProxyPath() {
        assertEquals("https://proxy.example.com/openai/v1", Providers.normalize("custom", "https://proxy.example.com/openai/v1"))
        assertEquals("https://proxy.example.com/anthropic", Providers.normalize("anthropic", "https://proxy.example.com/anthropic/v1"))
    }

    @Test
    fun dropsCredentialsAndNonHttpSchemes() {
        assertEquals("https://api.deepseek.com/v1", Providers.normalize("deepseek", "ftp://api.deepseek.com/v1"))
        assertEquals("https://host.example/v1", Providers.normalize("custom", "https://user:pass@host.example/v1"))
    }

    @Test
    fun unknownProviderUsesTheDefault() {
        assertEquals(Providers.default.id, Providers.spec("does-not-exist").id)
        assertEquals("https://api.deepseek.com/v1", Providers.normalize("does-not-exist", ""))
    }

    @Test
    fun previewShowsTheExactRequestUrl() {
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            Providers.preview("deepseek", "https://api.deepseek.com", "deepseek-chat"),
        )
        assertEquals(
            "https://api.anthropic.com/v1/messages",
            Providers.preview("anthropic", "https://api.anthropic.com/v1", "claude-sonnet-4-5"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent",
            Providers.preview("gemini", "https://generativelanguage.googleapis.com", "models/gemini-2.5-flash"),
        )
        assertEquals(
            "http://localhost:11434/v1/chat/completions",
            Providers.preview("custom", "localhost:11434", "llama3"),
        )
        // Blank model -> the provider default.
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            Providers.preview("deepseek", "", ""),
        )
    }

    @Test
    fun detectsTheProviderFromACopiedUrl() {
        assertEquals("deepseek", Providers.detect("https://api.deepseek.com").id)
        assertEquals("deepseek", Providers.detect("https://api.deepseek.com/v1/").id)
        assertEquals("openai", Providers.detect("api.openai.com/v1").id)
        assertEquals("anthropic", Providers.detect("https://api.anthropic.com/v1").id)
        assertEquals("gemini", Providers.detect("https://generativelanguage.googleapis.com/v1beta").id)
        assertEquals("custom", Providers.detect("http://localhost:11434").id)
        assertEquals("custom", Providers.detect("").id)
        assertEquals("custom", Providers.detect(null).id)
    }

    @Test
    fun aKnownHostSwitchesTheProviderAndAnUnknownHostDoesNot() {
        assertEquals("anthropic", Providers.providerFor("https://api.anthropic.com", "deepseek"))
        assertEquals("gemini", Providers.providerFor("https://generativelanguage.googleapis.com/v1beta", "deepseek"))
        assertEquals("deepseek", Providers.providerFor("https://api.deepseek.com/v1", "deepseek"))
        assertEquals("anthropic", Providers.providerFor("https://my-proxy.example/anthropic", "anthropic"))
        assertEquals("deepseek", Providers.providerFor("", "deepseek"))
        assertEquals("custom", Providers.providerFor("http://localhost:11434", "custom"))
    }

    @Test
    fun modelIdsAreTrimmedAndGeminiPrefixDropped() {
        assertEquals("gemini-2.5-flash", Providers.normalizeModel(Providers.gemini, " models/gemini-2.5-flash "))
        assertEquals("gpt-4o-mini", Providers.normalizeModel(Providers.openAi, " gpt-4o-mini "))
        assertEquals(Providers.gemini.defaultModel, Providers.normalizeModel(Providers.gemini, "  "))
        assertEquals("openai/gpt-4o-mini", Providers.normalizeModel(Providers.openRouter, "openai/gpt-4o-mini"))
    }

    @Test
    fun everyTableEntryIsUsable() {
        assertEquals(listOf("deepseek", "openai", "anthropic", "gemini", "openrouter", "siliconflow", "custom"), Providers.all.map { it.id })
        for (spec in Providers.all) {
            val base = Providers.normalize(spec, spec.defaultBaseUrl)
            assertTrue("${spec.id} base must not end with /", !base.endsWith("/"))
            assertTrue("${spec.id} base must have a scheme", base.startsWith("http"))
            val preview = Providers.preview(spec.id, spec.defaultBaseUrl, spec.defaultModel)
            assertTrue("${spec.id} preview keeps the base", preview.startsWith(base + "/"))
            assertTrue("${spec.id} preview has no double slash", !preview.substring(8).contains("//"))
            assertTrue("${spec.id} has a label", spec.label.isNotBlank())
        }
    }
}
