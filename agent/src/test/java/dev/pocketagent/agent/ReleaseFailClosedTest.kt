package dev.pocketagent.agent

import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseFailClosedTest {
    @Test fun releaseSourceHasNoCrossPackageBroadcastWithoutGuard() {
        val src = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val fallback = src.substringAfter("val local = dev.pocketagent.m0c.M0cService.instance")
        val guardAt = fallback.indexOf("if (!BuildConfig.DEBUG)")
        val broadcastAt = fallback.indexOf("context.sendBroadcast(intent)")
        assertTrue("missing release guard", guardAt >= 0)
        assertTrue("broadcast must come after the release guard", broadcastAt > guardAt)
    }
}
