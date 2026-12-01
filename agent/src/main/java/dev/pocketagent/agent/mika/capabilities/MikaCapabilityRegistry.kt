package dev.pocketagent.agent.mika.capabilities

import com.wangzan101.mika.core.tool.ToolIndex

/**
 * Lane C5: the capability names this lane installs, and the tools each one must actually provide.
 *
 * The registry is deliberately data, not a second dispatcher: the M0 assembly point can assert against the live
 * [ToolIndex] before advertising a capability, and a prompt section that names a tool nothing registered fails here
 * rather than at the model's first call. `promptOnly` entries have no tool by design (attachments and routines are
 * injected into the run/prompt, not selected by a tool name).
 */
data class MikaCapability(val id: String, val tools: Set<String>, val promptOnly: Boolean = false)

class MikaCapabilityRegistry(private val capabilities: List<MikaCapability>) {

    /** `capability:tool` for every claimed tool the dispatcher does not know. */
    fun missingTools(index: ToolIndex): List<String> =
        capabilities.flatMap { c -> c.tools.filter { index[it] == null }.map { "${c.id}:$it" } }

    /** A capability whose tool list resolved completely; a prompt-only entry is complete by definition. */
    fun isBacked(capability: MikaCapability, index: ToolIndex): Boolean =
        capability.promptOnly || capability.tools.all { index[it] != null }

    val entries: List<MikaCapability> get() = capabilities.toList()

    companion object {
        val SYSTEM = MikaCapability(
            "system",
            setOf("phone_set_alarm", "phone_set_timer", "phone_show_alarms", "phone_add_calendar_event"),
        )
        val FOLDERS = MikaCapability("folders", setOf("list_folder_files", "read_file", "write_file"))
        val BROWSER = MikaCapability("browser", setOf("phone_open_link", "phone_share_text"))
        val WEB_SEARCH = MikaCapability("web_search", setOf("web_search"))
        val ATTACHMENTS = MikaCapability("attachments", emptySet(), promptOnly = true)
        val ROUTINES = MikaCapability("routines", emptySet(), promptOnly = true)

        val STANDARD = MikaCapabilityRegistry(listOf(SYSTEM, FOLDERS, BROWSER, ATTACHMENTS, ROUTINES))
    }
}
