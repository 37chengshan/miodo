package dev.pocketagent.appui.f2

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.wangzan101.mika.core.replay.Route
import dev.pocketagent.appui.SharedIn
import dev.pocketagent.appui.mascot.MascotCharacter
import dev.pocketagent.appui.mascot.MascotLook
import dev.pocketagent.appui.mascot.MascotState
import dev.pocketagent.appui.mascot.StackedAlpha
import dev.pocketagent.appui.mascot.mascotDir
import dev.pocketagent.appui.ui.PlanEditorPage
import dev.pocketagent.appui.ui.ReasoningDisplayMode
import dev.pocketagent.appui.ui.RunTimelineExport
import dev.pocketagent.appui.ui.isRouteStale
import dev.pocketagent.engine.RunRecord
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class F2MascotAndPagesTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        SharedIn.pending.value = null
        SharedIn.consumeAttachments()
    }

    @Test
    fun slimmedMascotAssetsKeepOnlyMiodoAndFallbackSafely() {
        val assetRoot = File("src/main/assets/mascot")
        if (assetRoot.isDirectory) {
            val dirs = assetRoot.listFiles()?.filter { it.isDirectory }?.map { it.name }.orEmpty()
            assertEquals(listOf("miodo"), dirs)
        }

        val miodoOnly = setOf("mascot/miodo/idle.mp4", "mascot/miodo/wave.mp4")
        assertEquals("mascot/miodo/idle.mp4", mascotDir(MascotCharacter.Maple, MascotState.Idle) { it in miodoOnly })
        assertEquals("mascot/miodo/wave.mp4", mascotDir(MascotCharacter.Cocoa, MascotState.Success) { it in miodoOnly })
        assertEquals("mascot/miodo/idle.mp4", mascotDir(MascotCharacter.Berry, MascotState.Waiting) { it in miodoOnly })
        assertEquals(MascotCharacter.Momo, MascotCharacter.of("kitsu_removed"))

        // Even if legacy prefs stored "kitsu", MascotLook.available only lists Miodo when assets are slimmed.
        ctx.getSharedPreferences("pocket_agent_look", Context.MODE_PRIVATE)
            .edit().putString("character", "kitsu").commit()
        val avail = MascotLook.available(ctx)
        assertTrue(avail.all { it == MascotCharacter.Momo })
    }

    @Test
    fun stackedAlphaShaderAndPremultipliedPixelConversionAreIntact() {
        assertTrue(StackedAlpha.AGSL_SHADER.contains("topRatio"))
        assertTrue(StackedAlpha.AGSL_SHADER.contains("alphaOffset"))
        val out = IntArray(4)
        // 2x2 frame: luma=255, alpha=128, neutral chroma(128,128) => RGB clamped to <=128
        val y = byteArrayOf(
            -1, -1,
            -1, -1,
            -128, -128,
            -128, -128,
        )
        val uv = byteArrayOf(-128)
        StackedAlpha.toPremultipliedRgba(y, 2, uv, uv, 1, 1, side = 2, alphaTop = 2, out = out)
        val alpha = (out[0] ushr 24) and 0xFF
        val red = out[0] and 0xFF
        assertEquals(128, alpha)
        assertTrue("Premultiplied channel ($red) must not exceed alpha ($alpha)", red <= alpha)
    }

    @Test
    fun reasoningDisplayModePersistsUnderMiodoUiPrefs() {
        ReasoningDisplayMode.write(ctx, ReasoningDisplayMode.Expanded)
        assertEquals(ReasoningDisplayMode.Expanded, ReasoningDisplayMode.read(ctx))
        val raw = ctx.getSharedPreferences(ReasoningDisplayMode.PREFS, Context.MODE_PRIVATE)
            .getString(ReasoningDisplayMode.KEY, null)
        assertEquals("expanded", raw)

        ReasoningDisplayMode.write(ctx, ReasoningDisplayMode.Compact)
        assertEquals(ReasoningDisplayMode.Compact, ReasoningDisplayMode.read(ctx))
    }

    @Test
    fun sharedInExtractsImageAndPdfAttachments() {
        val imgUri = Uri.parse("content://media/external/images/42")
        val pdfUri = Uri.parse("content://downloads/public/report.pdf")

        val singleImg = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, imgUri)
            putExtra(Intent.EXTRA_TEXT, "Look at this")
        }
        SharedIn.offer(singleImg)
        assertEquals("Look at this", SharedIn.pending.value)
        val first = SharedIn.consumeAttachments()
        assertEquals(1, first.size)
        assertEquals(imgUri, first[0].uri)
        assertEquals("image/png", first[0].mimeType)
        assertFalse(SharedIn.consumeAttachments().isNotEmpty())

        val multiPdf = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "application/pdf"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(pdfUri, imgUri))
        }
        val parsed = SharedIn.attachmentsOf(multiPdf)
        assertEquals(2, parsed.size)
        assertEquals(pdfUri, parsed[0].uri)
    }

    @Test
    fun planEditorResolvesDateInDraftTimezone() {
        // 2026-12-01T01:30:00Z is Dec 1 in Tokyo (+9) but Nov 30 in New York (-5).
        val epochMs = 1796088600_000L
        val ny = PlanEditorPage.resolveTriggerDate(epochMs, ZoneId.of("America/New_York"))
        val tokyo = PlanEditorPage.resolveTriggerDate(epochMs, ZoneId.of("Asia/Tokyo"))
        assertEquals(30, ny.dayOfMonth)
        assertEquals(1, tokyo.dayOfMonth)
    }

    @Test
    fun timelineExportRedactsCredentialsAndStaleRouteThresholdMatches() {
        val redacted = RunTimelineExport.redactSecrets(
            "Authorization: Bearer tok_secret_123456\napi_key=sk-abcdef123456789",
        )
        assertFalse(redacted.contains("tok_secret_123456"))
        assertFalse(redacted.contains("sk-abcdef123456789"))
        assertTrue(redacted.contains("[redacted]"))

        val record = RunRecord()
        assertNotNull(RunTimelineExport.formatSummary(record))

        val baseRoute = Route(
            id = "r1",
            template = "Open settings",
            slots = 0,
            packages = listOf("com.android.settings"),
            appVersions = emptyMap(),
            steps = emptyList(),
            successes = 3,
            consecutiveMisses = 1,
            disabled = false,
            lastUsedMs = 100L,
        )
        assertFalse(isRouteStale(baseRoute))
        assertTrue(isRouteStale(baseRoute.copy(consecutiveMisses = 2)))
        assertTrue(isRouteStale(baseRoute.copy(disabled = true)))
    }
}
