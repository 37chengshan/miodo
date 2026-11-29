package dev.pocketagent.appui

import android.content.Context
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.display.DisplayPlanner
import dev.pocketagent.agent.display.RunRecordStore
import dev.pocketagent.appui.settings.AppSettings
import dev.pocketagent.appui.settings.AppSettingsPort
import dev.pocketagent.appui.ui.RunModePref

/** The app's one real session, with every setting the engine asks its host for. */
internal fun engineSession(
    app: Context,
    planner: Planner,
    loopPlanner: DisplayPlanner? = null,
    replayPlan: AgentPlan? = null,
    /** F5-B: which loop this launch uses; the caller has already decided debug vs release. */
    engineChoice: dev.pocketagent.agent.EngineChoice = dev.pocketagent.agent.EngineChoice.Old,
    /** F5-B: the card's ledger. Installed process-wide so a run can publish without the session knowing the UI. */
    runLedger: dev.pocketagent.agent.runui.TaskRunLedger? = null,
    foregroundStart: (suspend () -> dev.pocketagent.agent.AgentRunService.ForegroundAwait)? = null,
): EngineSession = EngineSession(
    app,
    planner,
    foregroundStart = foregroundStart ?: { dev.pocketagent.agent.AgentRunService.startAndAwait(app) },
    // Auto / virtual only / foreground. Left out, the engine defaults to Auto and the switch changes nothing.
    runModePreference = { RunModePref.get(app) },
    // Run records (W3b): one file per run, newest 50 kept, in the app's own storage.
    recordStore = RunRecordStore(java.io.File(app.filesDir, "runs")),
    loopPlanner = loopPlanner,
    replayPlan = replayPlan,
    // M04: one settings port for the process. The host wires navigation later by setting its
    // `openPage`; until then an open request fails honestly instead of pretending.
    settingsPort = AppSettings.port ?: AppSettingsPort(app).also { AppSettings.port = it },
    // F8-FILE: the granted folders, built once per process (see FolderHolder). A null here would be a build with no
    // documents provider: the four file tools are then not offered, and nothing in the loop can reach a provider.
    folders = runCatching { dev.pocketagent.appui.folders.FolderHolder.install(app) }.getOrNull(),
    // F5-B: the loop frozen per run. A release build passes a reader that always answers Old, so no setting, Intent or
    // property can reach Mika there.
    enginePreference = { engineChoice },
).also { session ->
    if (runLedger != null) dev.pocketagent.agent.runui.TaskRunHold.install(runLedger)
    session
}
