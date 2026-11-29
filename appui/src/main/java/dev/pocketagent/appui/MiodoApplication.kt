package dev.pocketagent.appui

import android.app.Application
import dev.pocketagent.agent.AgentRunService
import dev.pocketagent.agent.EngineChoice
import dev.pocketagent.agent.trigger.ColdDispatch
import dev.pocketagent.agent.trigger.TriggerRuntime
import dev.pocketagent.appui.ui.PrefsPlanner

/** Installs the cold-task bootstrap before any service or receiver runs; it opens no Activity. */
class MiodoApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AgentRunService.ensureRuntime = { app ->
            if (TriggerRuntime.host == null && ColdDispatch.peek(app).isNotEmpty()) {
                SessionHolder.get(app) {
                    engineSession(app, PrefsPlanner(app), engineChoice = EngineChoice.Mika,
                        runLedger = dev.pocketagent.agent.runui.TaskRunHold.getOrCreate())
                }
            }
        }
    }
}
