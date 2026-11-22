package dev.pocketagent.agent.vision

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.model.ModelPair
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.secrets.PlannerCredential
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * M06b oracle: a preset that does not declare vision makes the fallback unavailable — it never falls back to the
 * speech slot or probes a text-only model with a real screenshot.
 */
class VisionAccessTest {

    private class NeverAsked : ChatClient {
        override fun start(request: ChatRequest): PendingTurn = error("a text-only provider must not be called")
    }

    @Test
    fun presetWithoutVisionIsUnavailableNotVoiceFallback() {
        var built = false
        val access = VisionAccess(
            planner = {
                ModelPair(
                    ModelSettings(provider = "groq", baseUrl = "https://api.groq.example", model = "llama"),
                    PlannerCredential("planner-key"),
                )
            },
            create = { _, _ ->
                built = true
                NeverAsked()
            },
        )
        val resolution = access.resolve()
        assertTrue(resolution is VisionAccess.Resolution.None)
        assertEquals(
            VisionAccess.Reason.NO_VISION_PROVIDER,
            (resolution as VisionAccess.Resolution.None).reason,
        )
        assertFalse("no client was built for a text-only provider", built)
    }

    @Test
    fun theAccessHasNoSpeechCredentialPath() {
        val source = File("src/main/java/dev/pocketagent/agent/vision/VisionAccess.kt").readText()
        assertTrue("vision is authorized from the planner pair", "PlannerCredential" in source)
        assertFalse("and there is no speech import", "import dev.pocketagent.secrets.SpeechCredential" in source)
        assertFalse("and no speech construction", "SpeechCredential(" in source)
    }
}
