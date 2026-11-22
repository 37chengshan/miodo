package dev.pocketagent.voice

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M09: the three input modes' error branches, at the wiring the recorder actually uses.
 *
 * The decision table is [VoiceRouter]'s; what this file adds is that the engines are chosen the way `VoiceInput`
 * chooses them ([VoicePlan]) — a cloud engine is never even constructed in on-device mode, and a missing local
 * model is a named failure rather than an empty transcript.
 */
class VoiceInputModeTest {

    private class Engine(private val kind: AsrEngineKind, private val outcome: () -> AsrResult) : AsrEngine {
        var calls = 0
        override suspend fun transcribe(pcm: ShortArray): AsrResult {
            calls++
            return outcome()
        }
    }

    private fun cloudFailing(error: AsrError) = Engine(AsrEngineKind.Cloud(AsrProviders.OPENAI)) { throw error }
    private fun offlineOk() = Engine(AsrEngineKind.Offline) { AsrResult("local words", AsrEngineKind.Offline, 7) }

    private suspend fun failure(block: suspend () -> AsrResult): AsrError {
        try {
            block()
        } catch (e: AsrError) {
            return e
        }
        throw AssertionError("expected an AsrError")
    }

    private fun pcm() = ShortArray(1_600)

    @Test
    fun cloudOnlyUnreachableReportsInsteadOfFallingBack() = runBlocking {
        // Cloud mode is the owner saying "only the service": a local transcript would be a different answer from
        // the person they asked, so the network error is reported and the on-device engine is never called.
        val cloud = cloudFailing(AsrError.Network)
        val offline = offlineOk()
        val plan = VoicePlan(VoiceMode.Cloud, cloudConfigured = true, modelInstalled = true, online = true)
        assertTrue("cloud mode builds the cloud engine", plan.withCloud)

        val error = failure { VoiceRouter(plan.mode, cloud, offline) { plan.online }.transcribe(pcm()) }

        assertEquals(AsrError.Network, error)
        assertEquals("the local engine must not be a fallback here", 0, offline.calls)
    }

    @Test
    fun autoFallsBackToLocal() = runBlocking {
        // Auto is "whichever works": a transient cloud failure (not a bad key, not a rejected size) is retried
        // locally, and the result says it was the on-device one so the panel can show 离线识别.
        val cloud = cloudFailing(AsrError.Timeout)
        val offline = offlineOk()
        val plan = VoicePlan(VoiceMode.Auto, cloudConfigured = true, modelInstalled = true, online = true)

        val result = VoiceRouter(plan.mode, cloud, offline) { plan.online }.transcribe(pcm())

        assertEquals("local words", result.text)
        assertEquals(AsrEngineKind.Offline, result.engine)
        assertEquals(1, cloud.calls)
        assertEquals(1, offline.calls)
    }

    @Test
    fun missingLocalModelSaysSo() = runBlocking {
        // On-device with no model downloaded: the plan builds no offline engine, and the router says *which*
        // failure it is. Silence here is the bug this test exists for — the owner pressed the microphone and an
        // empty transcript would look like "I heard nothing".
        val plan = VoicePlan(VoiceMode.OnDevice, cloudConfigured = true, modelInstalled = false, online = false)
        assertFalse("on-device mode never builds a cloud engine", plan.withCloud)
        assertFalse("and there is no local model to build", plan.withOffline)

        val error = failure { VoiceRouter(plan.mode, cloud = null, offline = null) { plan.online }.transcribe(pcm()) }
        assertEquals(AsrError.ModelMissing, error)
    }

    @Test
    fun autoWithNoModelAndNoCloudIsNotConfigured() = runBlocking {
        // The fourth corner: nothing is configured at all. Distinct from ModelMissing, because the fix is
        // different (configure a provider rather than download the model).
        val plan = VoicePlan(VoiceMode.Auto, cloudConfigured = false, modelInstalled = false, online = true)
        val error = failure { VoiceRouter(plan.mode, cloud = null, offline = null) { plan.online }.transcribe(pcm()) }
        assertEquals(AsrError.NotConfigured, error)
    }
}
