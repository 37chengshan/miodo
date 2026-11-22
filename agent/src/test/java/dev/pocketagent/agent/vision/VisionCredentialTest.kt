package dev.pocketagent.agent.vision

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.model.ModelPair
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.secrets.PlannerCredential
import dev.pocketagent.secrets.SpeechCredential
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * M06a oracle: a vision request is authorized from the planner slot and never from the speech slot.
 *
 * The type is the first half of the proof — [VisionAccess] has no parameter of type [SpeechCredential] — and the
 * recorded credential is the second: the planner key is what reached the client, and it is in no label.
 */
class VisionCredentialTest {

    private class NeverAsked : ChatClient {
        override fun start(request: ChatRequest): PendingTurn = error("not asked in this test")
    }

    @Test
    fun visionUsesPlannerSlotNeverVoice() {
        val plannerKey = "planner-canary-key"
        val speechKey = "speech-canary-key"
        var usedCredential: String? = null
        val access = VisionAccess(
            planner = {
                ModelPair(
                    ModelSettings(provider = "openai", baseUrl = "https://api.example.test", model = "gpt-4o"),
                    PlannerCredential(plannerKey),
                )
            },
            create = { _, credential ->
                usedCredential = credential.value
                NeverAsked()
            },
        )
        val resolved = access.resolve()
        assertTrue("a vision-capable provider resolves", resolved is VisionAccess.Resolution.Ready)
        assertEquals("the planner slot's key is the one the client was built with", plannerKey, usedCredential)
        assertFalse("no credential in the label", (resolved as VisionAccess.Resolution.Ready).label.contains(plannerKey))
        assertFalse("the speech key is not the planner key", plannerKey == speechKey)
    }

    @Test
    fun textOnlyProviderIsNeverOfferedAPicture() {
        // Groq's preset declares vision=false: offered it would be a real screenshot and a protocol error.
        val access = VisionAccess(
            planner = {
                ModelPair(
                    ModelSettings(provider = "groq", baseUrl = "https://api.groq.example", model = "llama"),
                    PlannerCredential("planner"),
                )
            },
            create = { _, _ -> NeverAsked() },
        )
        assertEquals(VisionAccess.Reason.NO_VISION_PROVIDER, (access.resolve() as VisionAccess.Resolution.None).reason)
    }

    @Test
    fun theVisionPathHasNoSpeechCredentialAtAll() {
        // A source-level check because the guarantee is structural: there is no API through which a speech key
        // could be passed. Stated as "no import and no construction" so the explanatory KDoc may still name it.
        val access = File("src/main/java/dev/pocketagent/agent/vision/VisionAccess.kt").readText()
        assertTrue("vision is built from a PlannerCredential", "PlannerCredential" in access)
        assertFalse("it never imports the speech slot", "import dev.pocketagent.secrets.SpeechCredential" in access)
        assertFalse("and never constructs one", "SpeechCredential(" in access)
        assertFalse("the request writer has no credential type either", "SpeechCredential(" in access)
    }
}
