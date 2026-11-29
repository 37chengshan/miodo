package dev.pocketagent.appui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProblemLogsTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun theShareGrantsReadAccessToTheSanitizedFileThroughContentUri() {
        val file = context.getExternalFilesDir(null)!!.resolve("diagnostics/summary-test.json")
        file.parentFile!!.mkdirs()
        file.writeText("{\"schema\":\"miodo.run-summary/1\"}")
        val intent = ProblemLogs.intentForFile(context, file)
        val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
        assertEquals("content", uri.scheme)
        assertEquals("application/json", intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(uri, intent.clipData!!.getItemAt(0).uri)
        assertEquals(file.readText(), context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
    }

    @Test fun privateAppFilesAreOutsideTheExportProvider() {
        val unrelated = context.filesDir.resolve("unrelated.txt").apply { writeText("private") }
        assertThrows(IllegalArgumentException::class.java) { ProblemLogs.intentForFile(context, unrelated) }
    }
}
