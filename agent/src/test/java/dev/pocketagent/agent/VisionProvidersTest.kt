package dev.pocketagent.agent

import dev.pocketagent.agent.vision.VisionProviders
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.ProviderList
import dev.pocketagent.model.ProviderProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1e: a picture goes to a provider that can look at one, and "none can" is a clear answer rather than a protocol
 * error.
 *
 * Sending an image to a text-only model comes back as Malformed or a 400 with an unreadable body — the owner then
 * sees a model failure with no next step, when the real answer is "your provider cannot see screenshots".
 */
class VisionProvidersTest {

    private fun profile(id: String, vision: Boolean) = ProviderProfile(
        id = id,
        name = id,
        flavor = ApiFlavor.OpenAi,
        baseUrl = "https://$id.example",
        model = "m",
        vision = vision,
    )

    @Test
    fun theFirstProviderThatCanSeeIsChosenInTheOwnersOrder() {
        // Same order rule as failover: a list reordered for one purpose must not be silently reordered for another.
        val list = ProviderList(listOf(profile("a", false), profile("b", true), profile("c", true)))
        val choice = VisionProviders.choose(list) as VisionProviders.Choice.Use
        assertEquals("b", choice.profile.id)
    }

    @Test
    fun aListOfOnlyTextProvidersSaysSoClearly() {
        val list = ProviderList(listOf(profile("a", false), profile("b", false)))
        val choice = VisionProviders.choose(list) as VisionProviders.Choice.None
        assertEquals(VisionProviders.Unavailable.NO_VISION_PROVIDER, choice.reason)
    }

    @Test
    fun noProvidersAtAllIsADifferentAnswer() {
        val choice = VisionProviders.choose(ProviderList(emptyList())) as VisionProviders.Choice.None
        assertEquals(VisionProviders.Unavailable.NO_PROVIDER, choice.reason)
    }

    @Test
    fun anImageRequestRejectedWith400IsRecognisedAsProbablyNoVisionSupport() {
        // Only used to attribute a failure when a declared capability turns out to be wrong — never as the primary
        // check, because a genuine malformed response also arrives as 400.
        assertTrue(VisionProviders.looksLikeNoVisionSupport(dev.pocketagent.llm.LlmError.Http(400, "bad", 1)))
        assertTrue(VisionProviders.looksLikeNoVisionSupport(dev.pocketagent.llm.LlmError.Malformed("no image")))
        assertTrue(!VisionProviders.looksLikeNoVisionSupport(dev.pocketagent.llm.LlmError.Http(429, "slow", 1)))
        assertTrue(!VisionProviders.looksLikeNoVisionSupport(java.io.IOException("offline")))
    }
}
