/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the granted-folder tool rules.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxTools.kt
 *             docs/granted-folders.md (the four tools and their limits)
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * The four tools are Mika's, with her limits: a listing of at most 200 rows, byte-exact reads that report the whole
 * file's sha256, an update that must carry the hash it read, and a save that refuses to replace anything.
 *
 * What changed:
 *   - the answers are written for this loop's prompt style (one `name: result` line, then the rows), because the
 *     model here is asked for one call per turn and a tool result is read where the screen would be;
 *   - `save_to_folder` takes the text to save. Mika's `share_file` copies a file out of her own Linux workspace,
 *     which this app does not have, so the content travels in the call and the secret check happens before the
 *     owner is asked;
 *   - what a read may return to the model is capped. A 1 MiB file is legal to *own* and impossible to put in a
 *     prompt: the answer carries the beginning and says how much was left out, rather than being truncated silently.
 */
package dev.pocketagent.agent.files

import dev.pocketagent.llm.ToolSpec
import org.json.JSONObject

/**
 * The file tools as the model sees them.
 *
 * Two shapes of call, deliberately: reading is a fact about a folder the owner already granted, and writing is the
 * owner's decision — so the read tools answer inside the turn, and a write goes through [FileWriteApproval] before
 * anything is touched.
 */
class FileTools(
    private val sandbox: FileSandbox,
    /** The owner's card, for this run. A write is the only thing it is asked about. */
    private val approval: FileWriteApproval = FileWriteApproval.REFUSE,
) {

    /**
     * Whether the owner has granted a folder right now.
     *
     * Asked on every request, because the answer changes while the app runs: a folder revoked in Settings must stop
     * the tools being offered immediately, and one added must make them available without restarting.
     */
    fun hasGrants(): Boolean = runCatching { sandbox.grants().isNotEmpty() }.getOrDefault(false)

    /**
     * The answer one file call owes the model, or null when [name] is not a file tool.
     *
     * Never throws for a bad call: a path outside the grants, a missing argument and a refused approval are all
     * answers, because a thrown exception would end the run instead of telling the model what to do next.
     */
    suspend fun answer(name: String, argumentsJson: String): String? {
        if (name !in NAMES) return null
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        return when (name) {
            "list_folder_files" -> list(args.optString("path").takeIf { it.isNotBlank() })
            "read_file" -> read(args.optString("path"))
            "write_file" -> write(args)
            "save_to_folder" -> save(args)
            else -> null
        }
    }

    private fun list(path: String?): String = when (val outcome = sandbox.list(path)) {
        is FileOutcome.Listed -> buildString {
            val rows = outcome.page.entries
            append("list_folder_files")
            if (path == null) append(": the owner's granted folders") else append(" ").append(path)
            append(" (").append(rows.size).append(if (rows.size == 1) " entry" else " entries")
            append(if (outcome.page.truncated) ", more than shown" else "").append("):\n")
            if (rows.isEmpty()) {
                append("nothing here")
            } else {
                append(rows.joinToString("\n") { row ->
                    row.path + (if (row.directory) "/" else "") + (if (row.writable) "" else " [read-only]")
                })
            }
            append("\nRead a file with read_file and its exact path.")
        }
        is FileOutcome.Refused -> refusal("list_folder_files", outcome)
        else -> refusal("list_folder_files", FileOutcome.Refused("unexpected", "The listing did not come back."))
    }

    private fun read(path: String): String {
        if (path.isBlank()) return "read_file: no path given. Use a path from list_folder_files."
        return when (val outcome = sandbox.read(path)) {
            is FileOutcome.Read -> {
                val text = String(outcome.bytes, Charsets.UTF_8)
                val shown = if (text.length <= MAX_PROMPT_CHARS) text
                else text.take(MAX_PROMPT_CHARS) + "\n… (" + (text.length - MAX_PROMPT_CHARS) + " more characters)"
                "read_file $path (sha256=" + outcome.sha256 + ", " + outcome.bytes.size + " bytes):\n" + shown +
                    "\nTo change this file, pass expectedSha256=\"" + outcome.sha256 + "\" to write_file."
            }
            is FileOutcome.Refused -> refusal("read_file", outcome)
            else -> refusal("read_file", FileOutcome.Refused("unexpected", "The read did not come back."))
        }
    }

    private suspend fun write(args: JSONObject): String {
        val path = args.optString("path")
        if (path.isBlank()) return "write_file: no path given. Use a path from list_folder_files."
        val content = args.optString("content")
        val append = args.optBoolean("append", false)
        if (content.isEmpty()) return "write_file: content is empty, so nothing was written."
        val expected = args.optString("expectedSha256").takeIf { it.isNotBlank() }
        return when (
            val outcome = sandbox.write(path, content.toByteArray(Charsets.UTF_8), expected, append, approval)
        ) {
            is FileOutcome.Written ->
                "write_file $path: saved (" + FolderFiles.hash(outcome.bytes) + ", " + outcome.bytes.size + " bytes)."
            is FileOutcome.Refused -> refusal("write_file", outcome)
            else -> refusal("write_file", FileOutcome.Refused("unexpected", "The write did not come back."))
        }
    }

    private suspend fun save(args: JSONObject): String {
        val path = args.optString("path")
        val content = args.optString("content")
        if (path.isBlank()) return "save_to_folder: no path given. Use a path from list_folder_files."
        if (content.isEmpty()) return "save_to_folder: content is empty, so nothing was written."
        return when (val outcome = sandbox.export(path, content.toByteArray(Charsets.UTF_8), approval)) {
            is FileOutcome.Written ->
                "save_to_folder $path: saved (" + FolderFiles.hash(outcome.bytes) + ", " + outcome.bytes.size + " bytes)."
            is FileOutcome.Refused -> refusal("save_to_folder", outcome)
            else -> refusal("save_to_folder", FileOutcome.Refused("unexpected", "The save did not come back."))
        }
    }

    /**
     * A refusal, in the words the next turn needs: what did not happen, and whether trying again could help.
     *
     * A model told only "refused" retries the same call; one told "the owner declined, do not ask again" moves on.
     */
    private fun refusal(name: String, outcome: FileOutcome.Refused): String =
        "$name: ${outcome.code} — ${outcome.message}"

    companion object {
        /** How much of a file's text one answer may carry. A prompt is not a file browser. */
        const val MAX_PROMPT_CHARS = 16_384

        val NAMES: Set<String> = setOf("list_folder_files", "read_file", "write_file", "save_to_folder")

        /**
         * The tools, as the model is told about them.
         *
         * Each description says who may be asked and what is refused, because a model that believes `write_file` is
         * free will spend a turn on a call the owner then declines.
         */
        val SPECS: List<ToolSpec> = listOf(
            ToolSpec(
                "list_folder_files",
                "List the folders the owner granted, or one folder's files. Omit path for the folders themselves. " +
                    "Only paths returned by this tool can be read or written; there is no other part of the phone here.",
                """{"type":"object","properties":{"path":{"type":"string"}}}""",
            ),
            ToolSpec(
                "read_file",
                "Read a text file in a granted folder. Returns the whole file's sha256, which write_file needs.",
                """{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}""",
            ),
            ToolSpec(
                "write_file",
                "Create or change a text file in a granted folder. The owner is asked before anything is written. " +
                    "A file that already exists must be read first and its sha256 passed as expectedSha256.",
                """{"type":"object","properties":{"path":{"type":"string"},"content":{"type":"string"},""" +
                    """"expectedSha256":{"type":"string"},"append":{"type":"boolean"}},"required":["path","content"]}""",
            ),
            ToolSpec(
                "save_to_folder",
                "Save text as a new file in a granted folder, for the owner to keep. The owner is asked first, and " +
                    "text that looks like a key, password or one-time code is refused. Never replaces an existing file.",
                """{"type":"object","properties":{"path":{"type":"string"},"content":{"type":"string"}},""" +
                    """"required":["path","content"]}""",
            ),
        )
    }
}
