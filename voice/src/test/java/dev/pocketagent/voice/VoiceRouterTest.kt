package dev.pocketagent.voice

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The decision table in [VoiceRouter]'s KDoc, row by row, plus what "transient" means. */
class VoiceRouterTest {

    private class Fake(
        private val kind: AsrEngineKind,
        private val outcome: () -> AsrResult,
    ) : AsrEngine {
        var calls = 0

        override suspend fun transcribe(pcm: ShortArray): AsrResult {
            calls++
            return outcome()
        }
    }

    private fun ok(kind: AsrEngineKind, text: String = "hello") = Fake(kind) {
        AsrResult(text, kind, 5)
    }

    private fun failing(kind: AsrEngineKind, error: AsrError) = Fake(kind) { throw error }

    private suspend fun failure(block: suspend () -> AsrResult): AsrError {
        try {
            block()
        } catch (e: AsrError) {
            return e
        }
        throw AssertionError("expected an AsrError")
    }

    private suspend fun run(
        mode: VoiceMode,
        cloud: AsrEngine? = null,
        offline: AsrEngine? = null,
        online: Boolean = true,
    ): AsrResult = VoiceRouter(mode, cloud, offline) { online }.transcribe(ShortArray(1_600))

    private val offlineEngine get() = ok(AsrEngineKind.Offline, "offline text")
    private val cloudEngine get() = ok(AsrEngineKind.Cloud(AsrProviders.OPENAI), "cloud text")

    @Test
    fun onDeviceNeverTouchesTheCloud() = runBlocking {
        val cloud = cloudEngine
        val result = run(VoiceMode.OnDevice, cloud = cloud, offline = offlineEngine, online = true)
        assertEquals("offline text", result.text)
        assertEquals(AsrEngineKind.Offline, result.engine)
        assertEquals(0, cloud.calls)
    }

    @Test
    fun onDeviceWithoutAModelIsModelMissing() = runBlocking {
        assertEquals(AsrError.ModelMissing, failure { run(VoiceMode.OnDevice, cloud = cloudEngine, offline = null) })
    }

    @Test
    fun cloudOnlyUsesTheCloud() = runBlocking {
        val cloud = cloudEngine
        val result = run(VoiceMode.Cloud, cloud = cloud, offline = offlineEngine)
        assertEquals("cloud text", result.text)
        assertEquals(AsrEngineKind.Cloud(AsrProviders.OPENAI), result.engine)
        assertEquals(1, cloud.calls)
    }

    @Test
    fun cloudOnlyWithoutAProviderIsNotConfigured() = runBlocking {
        assertEquals(AsrError.NotConfigured, failure { run(VoiceMode.Cloud, cloud = null, offline = offlineEngine) })
    }

    @Test
    fun autoPrefersTheCloud() = runBlocking {
        val cloud = cloudEngine
        val offline = offlineEngine
        assertEquals("cloud text", run(VoiceMode.Auto, cloud, offline, online = true).text)
        assertEquals(1, cloud.calls)
        assertEquals(0, offline.calls)
    }

    @Test
    fun autoFallsBackToOfflineOnTransientFailures() = runBlocking {
        for (error in listOf(AsrError.Network, AsrError.Timeout, AsrError.Unexpected(500), AsrError.Unexpected(503))) {
            val cloud = failing(AsrEngineKind.Cloud(AsrProviders.OPENAI), error)
            val result = run(VoiceMode.Auto, cloud, offlineEngine, online = true)
            assertEquals("offline text", result.text)
            assertEquals(AsrEngineKind.Offline, result.engine)
            assertEquals(1, cloud.calls)
        }
    }

    @Test
    fun autoDoesNotHideAConfigurationError() = runBlocking {
        for (error in listOf(AsrError.BadKey, AsrError.TooLong, AsrError.Unexpected(400), AsrError.NotConfigured)) {
            val cloud = failing(AsrEngineKind.Cloud(AsrProviders.OPENAI), error)
            val offline = offlineEngine
            assertEquals(error, failure { run(VoiceMode.Auto, cloud, offline, online = true) })
            assertEquals("the offline model must not cover a setup problem", 0, offline.calls)
        }
    }

    @Test
    fun autoWithATransientCloudFailureAndNoModelReportsTheCloudError() = runBlocking {
        val cloud = failing(AsrEngineKind.Cloud(AsrProviders.OPENAI), AsrError.Timeout)
        assertEquals(AsrError.Timeout, failure { run(VoiceMode.Auto, cloud, offline = null, online = true) })
    }

    @Test
    fun autoWithoutACloudProviderUsesOffline() = runBlocking {
        assertEquals("offline text", run(VoiceMode.Auto, cloud = null, offline = offlineEngine).text)
    }

    @Test
    fun autoWithNeitherIsNotConfigured() = runBlocking {
        assertEquals(AsrError.NotConfigured, failure { run(VoiceMode.Auto, cloud = null, offline = null) })
    }

    @Test
    fun autoWithoutANetworkSkipsTheCloud() = runBlocking {
        val cloud = cloudEngine
        val result = run(VoiceMode.Auto, cloud, offlineEngine, online = false)
        assertEquals("offline text", result.text)
        assertEquals("no pointless 15 s round trip", 0, cloud.calls)
    }

    @Test
    fun autoWithoutANetworkAndNoModelStillReportsTheCloudError() = runBlocking {
        val cloud = failing(AsrEngineKind.Cloud(AsrProviders.OPENAI), AsrError.Network)
        assertEquals(AsrError.Network, failure { run(VoiceMode.Auto, cloud, offline = null, online = false) })
        assertTrue("it tried, and reported the truth", cloud.calls == 1)
    }
}
