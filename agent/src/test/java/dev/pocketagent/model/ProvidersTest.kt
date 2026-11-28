package dev.pocketagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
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
    fun aModelEndpointWithATrailingSlashStillStripsToTheBase() {
        assertEquals(
            "https://generativelanguage.googleapis.com",
            Providers.normalize(
                "gemini",
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent/",
            ),
        )
        assertEquals(
            "https://api.deepseek.com/v1",
            Providers.normalize("deepseek", "https://api.deepseek.com/v1/chat/completions//"),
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
    fun dropsCredentialsFromTheAuthority() {
        assertEquals("https://host.example/v1", Providers.normalize("custom", "https://user:pass@host.example/v1"))
    }

    @Test
    fun anAtSignInThePathCannotChangeTheHost() {
        // The regression: a hand-rolled substringAfterLast('@') moved the host to other.example and
        // would have sent the key there.
        assertEquals(
            "https://proxy.example/team@other.example/v1",
            Providers.normalize("custom", "https://proxy.example/team@other.example/"),
        )
        assertEquals(
            "https://proxy.example/a@b/c@d/v1",
            Providers.normalize("custom", "https://proxy.example/a@b/c@d/v1"),
        )
        assertEquals(
            "https://proxy.example/team@other.example/v1/chat/completions",
            Providers.preview("custom", "https://proxy.example/team@other.example", "m"),
        )
        assertEquals("custom", Providers.detect("https://proxy.example/team@other.example/").id)
    }

    @Test
    fun aNonHttpSchemeIsRejectedInsteadOfFallingBackToTheDefault() {
        val error = assertThrows(ProviderUrlException::class.java) {
            Providers.normalize("deepseek", "ftp://api.deepseek.com/v1")
        }
        assertTrue(error.message!!.isNotBlank())
        assertFalse("the message must not echo credentials", error.message!!.contains("@"))
        assertThrows(ProviderUrlException::class.java) { Providers.normalize("deepseek", "file:///etc/passwd") }
        assertThrows(ProviderUrlException::class.java) { Providers.normalize("deepseek", "https://") }
        assertThrows(ProviderUrlException::class.java) { Providers.normalize("deepseek", "https://") }
        // OkHttp validates the port for us: a non-numeric port is not an address.
        assertThrows(ProviderUrlException::class.java) { Providers.normalize("deepseek", "https://api.example.com:abc/v1") }
        assertThrows(ProviderUrlException::class.java) { Providers.normalize("deepseek", "https://api.example.com:99999/v1") }
        // Only an empty address means "use the provider default".
        assertEquals("https://api.deepseek.com/v1", Providers.normalize("deepseek", "   "))
    }

    @Test
    fun aDnsNameThatLooksLikeAPrivateAddressKeepsHttps() {
        assertEquals("https://10.example.com/v1", Providers.normalize("custom", "10.example.com"))
        assertEquals("https://192.168.1.5.example.com/v1", Providers.normalize("custom", "192.168.1.5.example.com"))
        assertEquals("https://172.16.example.com/v1", Providers.normalize("custom", "172.16.example.com"))
        assertEquals("https://1.2.3.4/v1", Providers.normalize("custom", "1.2.3.4"))
        // Real literals in private ranges still get http.
        assertEquals("http://10.1.2.3/v1", Providers.normalize("custom", "10.1.2.3"))
        assertEquals("http://172.16.5.4/v1", Providers.normalize("custom", "172.16.5.4"))
        assertEquals("http://172.31.255.254/v1", Providers.normalize("custom", "172.31.255.254"))
        assertEquals("https://172.32.5.4/v1", Providers.normalize("custom", "172.32.5.4"))
        assertEquals("https://256.1.1.1/v1", Providers.normalize("custom", "256.1.1.1"))
    }

    @Test
    fun usableMirrorsTheParser() {
        assertTrue(Providers.isUsable(""))
        assertTrue(Providers.isUsable("api.deepseek.com"))
        assertTrue(Providers.isUsable("http://127.0.0.1:8080/v1"))
        assertFalse(Providers.isUsable("ftp://nope"))
        assertFalse(Providers.isUsable("https://"))
        assertFalse(Providers.isUsable("https://"))
        assertFalse(Providers.isUsable("https://api.example.com:abc/v1"))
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
        // M1: every advertised provider has an adapter, in the catalogue's own order, and custom is last.
        assertEquals(ProviderCatalog.all.map { it.id }, Providers.all.map { it.id })
        assertEquals("custom", Providers.all.last().id)
        assertEquals(
            listOf("deepseek", "openai", "anthropic", "gemini", "openrouter", "siliconflow"),
            Providers.all.filter { !it.custom && it.id in setOf("deepseek", "openai", "anthropic", "gemini", "openrouter", "siliconflow") }
                .map { it.id },
        )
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

    @Test
    fun queryAndUserinfoCannotMakeAPublicHostLookPrivate() {
        // The scheme must come from the parsed host, never from text after '?' or '@'.
        assertEquals("https://api.example.com/v1", Providers.normalize("custom", "api.example.com?next=@10.0.0.1"))
        assertEquals("https://api.example.com/v1", Providers.normalize("custom", "user:pass@api.example.com"))
        // An '@' after a '/' is path text: the host stays api.example.com and the path is kept.
        assertEquals(
            "https://api.example.com/path@10.0.0.1/v1",
            Providers.normalize("custom", "api.example.com/path@10.0.0.1"),
        )
        // A real private literal still gets http.
        assertEquals("http://10.0.0.1/v1", Providers.normalize("custom", "10.0.0.1"))
    }

    @Test
    fun nonAsciiDigitsAreNotAnIpv4Literal() {
        // Arabic-Indic digits pass Char.isDigit(); HttpUrl treats them as an IDNA hostname, so the
        // host is public and must stay https.
        // HttpUrl IDNA-encodes the labels, so it is a DNS name and keeps https.
        assertEquals(
            "https://xn--8hbb.xn--8hb.xn--8hb.xn--9hb/v1",
            Providers.normalize("custom", "\u0661\u0660.\u0660.\u0660.\u0661"),
        )
    }

    @Test
    fun aHalfTypedAddressHasNoPreviewInsteadOfThrowing() {
        for (partial in listOf("h", "ht", "https:/", "https://", "ftp://x", "https://exa mple")) {
            Providers.previewOrNull("custom", partial, "m") // must not throw
        }
        assertEquals(null, Providers.previewOrNull("custom", "ftp://x", "m"))
        assertEquals("https://api.deepseek.com/v1/chat/completions", Providers.previewOrNull("deepseek", "", ""))
    }

    @Test
    fun sameOriginComparesSchemeHostPortAndPath() {
        // A path is a route, not decoration: a shared gateway can send /team-a and /team-b to different upstreams
        // (review risk route B), so a path edit is a credential move.
        assertTrue(Providers.sameOrigin("https://api.openai.com/v1", "https://api.openai.com:443/v1/"))
        assertFalse(Providers.sameOrigin("https://api.openai.com/v1", "https://api.openai.com/v2"))
        assertFalse(Providers.sameOrigin("https://api.openai.com/team-a/v1", "https://api.openai.com/team-b/v1"))
        assertFalse(Providers.sameOrigin("https://api.openai.com", "http://api.openai.com"))
        assertFalse(Providers.sameOrigin("https://api.openai.com", "https://api.openai.com.evil.example"))
        assertFalse(Providers.sameOrigin("https://a.example", "not a url"))
    }

    @Test
    fun aCredentialMayOnlyRidePlainHttpOnTheOwnersOwnNetwork() {
        for (url in listOf(
            "http://127.0.0.1:11434/v1",
            "http://localhost:1234/v1",
            "http://[::1]:8080",
            "http://10.0.2.2:8080",
            "http://192.168.1.20/v1",
            "http://172.16.0.9/v1",
            "http://172.31.255.1/v1",
        )) {
            assertTrue("local transport: $url", Providers.isCredentialSafe(url))
        }
        for (url in listOf(
            "http://api.example.com/v1",
            // A DNS name that merely starts with a private prefix is not a literal address.
            "http://10.evil.com/v1",
            "http://192.168.evil.com/v1",
            "http://172.16.evil.com/v1",
            "http://ollama.local/v1",
            "http://172.32.0.1/v1",
            "http://8.8.8.8/v1",
            "ftp://127.0.0.1",
            "not a url",
        )) {
            assertFalse("not local transport: $url", Providers.isCredentialSafe(url))
        }
        assertTrue("https is always allowed", Providers.isCredentialSafe("https://api.example.com/v1"))
    }

    @Test
    fun anEndpointMustStayUnderTheBasePath() {
        val base = "https://gateway.example/team-a"
        assertTrue(Providers.endpointWithinBase(base, "$base/v1beta/models/gemini-2.5:generateContent"))
        assertTrue(Providers.endpointWithinBase(base, base))
        assertTrue(Providers.endpointWithinBase(base, "$base/"))
        assertFalse(Providers.endpointWithinBase(base, "https://gateway.example/team-b/v1beta/models/x"))
        assertFalse(Providers.endpointWithinBase(base, "https://gateway.example/team-aa/v1beta"))
        assertFalse(Providers.endpointWithinBase(base, "https://other.example/team-a/v1beta"))
        assertTrue("an origin-bound base accepts any path", Providers.endpointWithinBase("https://gateway.example", "https://gateway.example/x"))
    }
}
