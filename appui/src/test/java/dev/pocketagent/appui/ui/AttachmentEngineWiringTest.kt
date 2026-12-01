package dev.pocketagent.appui.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.OutgoingAttachment
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.RunOptions
import dev.pocketagent.agent.queue.FollowUpQueue
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.ModelSnapshots
import dev.pocketagent.model.ModelStorage
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.Providers
import dev.pocketagent.model.ThinkingDepth
import dev.pocketagent.secrets.CipherBlob
import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.SecretCrypto
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AttachmentEngineWiringTest {
    @Test fun sendingAPhotoPassesTheOptionsAndKeepsAUserPreview() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        // A legacy document with its key, so the frozen main binding is callable and its catalogue vision is read.
        val legacy = ModelSettings(Providers.CUSTOM, "http://localhost:1", "fixture", vision = true)
        val kv = MemoryStore()
        val secrets = SecretStore(kv, PlainCrypto())
        secrets.put(SecretStore.LLM, "sk-fixture")
        val store = ProviderSettingsStore(kv, secrets)
        val snapshots = ModelSnapshots(store, secrets, legacy = { legacy })
        val captured = AtomicReference<PlanContext?>()
        val planner = object : Planner {
            override fun plan(userText: String, context: PlanContext): AgentPlan {
                captured.set(context)
                return AgentPlan("", "", "", "", "", emptyList(), reply = "fixture reply")
            }
        }
        val session = EngineSession(context, planner = planner, engineProbe = { null },
            care = { null }, memory = null, queue = FollowUpQueue(), snapshotsFactory = { snapshots },
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
        try {
            val photo = OutgoingAttachment("example.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
            session.send("看图", RunOptions(attachments = listOf(photo)))
            val until = System.nanoTime() + 4_000_000_000
            while (captured.get() == null && System.nanoTime() < until) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            // The Mika path (session default) re-decodes the image part, so compare what the planner sees, not identity.
            val seen = captured.get()?.attachments.orEmpty()
            assertEquals(listOf(photo.name to photo.mime), seen.map { it.name to it.mime })
            assertEquals(listOf(photo.bytes.toList()), seen.map { it.bytes.toList() })
            assertEquals(listOf(photo), session.state.value.rows.filterIsInstance<Row.User>().last().photos)
        } finally {
            session.close()
        }
    }

    private class MemoryStore : KeyValueStore {
        private val values = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String): Boolean { values[key] = value; return true }
        override fun putAll(values: Map<String, String>): Boolean { this.values.putAll(values); return true }
        override fun remove(key: String): Boolean = values.remove(key) != null
        override fun clear(): Boolean { values.clear(); return true }
    }

    private class PlainCrypto : SecretCrypto {
        override fun encrypt(plain: ByteArray): CipherBlob = CipherBlob(ByteArray(12), plain)
        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray = ciphertext
    }

    @Test fun ownerCanSetDeepWithoutAModelCall() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val config = ModelStorage.config(context)
        assertTrue(config.setThinkingDepth(ThinkingDepth.Fast))
        val planner = object : Planner {
            override fun plan(userText: String, context: PlanContext): AgentPlan = error("unexpected model request")
        }
        val session = EngineSession(context, planner = planner,
            engineProbe = { null }, care = { null }, memory = null, queue = FollowUpQueue(),
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
        try {
            session.send("想深一点")
            assertEquals(ThinkingDepth.Deep, config.thinkingDepth())
        } finally {
            session.close()
        }
    }
}
