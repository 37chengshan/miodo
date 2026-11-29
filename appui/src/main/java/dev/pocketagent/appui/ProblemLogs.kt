package dev.pocketagent.appui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import dev.pocketagent.agent.EngineSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** UI calls this from its scope, then presents the returned ACTION_SEND with Intent.createChooser. */
object ProblemLogs {
    suspend fun shareIntent(context: Context, session: EngineSession): Intent? = withContext(Dispatchers.IO) {
        val file = session.exportProblemLog() ?: return@withContext null
        intentForFile(context, file)
    }

    internal fun intentForFile(context: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.diagnostics", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("diagnostic", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
