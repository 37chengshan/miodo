package dev.pocketagent.appui.f2

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.appui.SharedIn
import dev.pocketagent.appui.mascot.MascotCharacter
import dev.pocketagent.appui.mascot.MascotClip
import dev.pocketagent.appui.mascot.MascotLook
import dev.pocketagent.appui.mascot.MascotState
import dev.pocketagent.appui.ui.PlanEditorPage
import dev.pocketagent.appui.ui.ReasoningDisplayMode
import dev.pocketagent.appui.ui.RunTimelineExport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class F2SettingsAndMascotTest {

    @After
    fun clearShared() {
        SharedIn.pending.value = null
        SharedIn.consumeAttachments()
    }

    @Test
    fun mascotAssetsSlimmedToMiodoWithSafeFallback() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(MascotCharacter.Maple, MascotCharacter.of("kitsu"))
        assertEquals(MascotCharacter.Momo, MascotCharacter.of("unknown-id"))

        val available = MascotLook.available(ctx)
        assertTrue("Primary miodo character must remain bundled", MascotCharacter.Momo in available)
        assertFalse("Redundant kitsu assets must be removed", MascotCharacter.Maple in available)
        assertFalse("Redundant kuma assets must be removed", MascotCharacter.Cocoa in available)
        assertFalse("Redundant usagi assets must be removed", MascotCharacter.Berry in available)

        assertTrue(MascotClip.usesHardwareSurface())
        // Verify miodo asset files remain loadable on every state via fallback chain
        assertTrue(ctx.assets.list(MascotCharacter.Momo.root)?.contains("${MascotState.Idle.asset}.mp4") == true)
    }

    @Test
    fun planEditorUsesDraftTimezoneInsteadOfSystemDefault() {
        val prev = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            val resolved = PlanEditorPage.resolveTriggerDate(
                epochMs = 1_732_921_200_000L, // 2024-11-30 07:00 Asia/Shanghai
                draftZone = ZoneId.of("Asia/Shanghai"),
            )
            assertEquals(30, resolved.dayOfMonth)
            assertEquals(7, resolved.hour)
        } finally {
            TimeZone.setDefault(prev)
        }
    }

    @Test
    fun sharedInExtractsImagesPdfsAndMultipleAttachments() {
        val pdfUri = Uri.parse("content://docs/report.pdf")
        val imgUri = Uri.parse("content://media/photo.png")
        val singlePdf = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, pdfUri)
            putExtra(Intent.EXTRA_TEXT, "请总结这份 PDF")
        }
        SharedIn.offer(singlePdf)
        assertTrue(SharedIn.hasPendingAttachmentOrText())
        assertEquals("请总结这份 PDF", SharedIn.pending.value)
        assertEquals(listOf(SharedIn.SharedAttachment(pdfUri, "application/pdf")), SharedIn.consumeAttachments())

        val multi = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/*"
            clipData = ClipData.newRawUri("img", imgUri)
        }
        val parsed = SharedIn.attachmentsOf(multi)
        assertEquals(listOf(SharedIn.SharedAttachment(imgUri, "image/*")), parsed)
    }

    @Test
    fun reasoningDisplayModePersistsInMiodoUiPrefsAndTimelineExportRedactsSecrets() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ReasoningDisplayMode.write(ctx, ReasoningDisplayMode.Compact)
        assertEquals(ReasoningDisplayMode.Compact, ReasoningDisplayMode.read(ctx))
        val rawPref = ctx.getSharedPreferences(ReasoningDisplayMode.PREFS, Context.MODE_PRIVATE)
            .getString(ReasoningDisplayMode.KEY, null)
        assertEquals("compact", rawPref)

        val redacted = RunTimelineExport.redactSecrets("Authorization: Bearer sk-secret-abc123456\nstep=1")
        assertFalse(redacted.contains("sk-secret-abc123456"))
        assertTrue(redacted.contains("step=1"))
    }
}
