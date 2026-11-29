package dev.pocketagent.agent.mika.capabilities

import com.wangzan101.mika.core.cap.sandbox.FolderEntry as MikaFolderEntry
import com.wangzan101.mika.core.cap.sandbox.FolderFiles as MikaFolderFilesPort
import com.wangzan101.mika.core.cap.sandbox.FolderPage as MikaFolderPage
import com.wangzan101.mika.core.workspace.SandboxError
import dev.pocketagent.agent.files.FileOutcome
import dev.pocketagent.agent.files.FileSandbox
import dev.pocketagent.agent.files.FileWriteApproval
import dev.pocketagent.agent.files.FolderEntry as AgentFolderEntry
import dev.pocketagent.agent.files.FolderPage as AgentFolderPage
import kotlinx.coroutines.runBlocking

/**
 * Lane C2: the old granted-folder [FileSandbox] exposed as Mika's `FolderFiles` port.
 *
 * Mika's sandbox tools (`list_folder_files`, `read_file`, `write_file`) already exist and already call this exact
 * interface through `SandboxPort.folderFiles`; what was missing is the adapter. It does not reimplement paths,
 * grants, size or approval rules — every operation goes through [FileSandbox], so a grant revoked in Settings is
 * refused on the next call and a write still needs the owner's word.
 *
 * [approval] must be the run's own owner card. [FileWriteApproval.REFUSE] is the default because an adapter with
 * no gate is not an adapter that may write: the old loop's approval seam is deliberately not duplicated here, and
 * a production wiring that forgets to pass one fails closed.
 *
 * The tool dispatcher already performs the action-level gate before [write] is called; this approval is the
 * file-specific card the old `FileTools` also had (it shows the file path, mode and preview).
 */
class MikaFolderFiles(
    private val sandbox: FileSandbox,
    private val approval: FileWriteApproval = FileWriteApproval.REFUSE,
) : MikaFolderFilesPort {

    override fun list(path: String?): MikaFolderPage = when (val outcome = sandbox.list(path)) {
        is FileOutcome.Listed -> outcome.page.toMika()
        is FileOutcome.Refused -> refusal(outcome)
        else -> throw SandboxError("folder_outcome", "The folder listing did not answer.", true)
    }

    override fun read(path: String): ByteArray = when (val outcome = sandbox.read(path)) {
        is FileOutcome.Read -> outcome.bytes
        is FileOutcome.Refused -> refusal(outcome)
        else -> throw SandboxError("folder_outcome", "The file read did not answer.", true)
    }

    /**
     * The `FolderFiles` contract is blocking, while the owner card is suspending; this is the one bridge between
     * them. The sandbox tools call file operations on `Dispatchers.IO`, so the blocked thread is not the main one.
     */
    override fun write(path: String, content: ByteArray, expectedHash: String?, append: Boolean): ByteArray =
        when (
            val outcome = runBlocking {
                sandbox.write(
                    path = path,
                    content = content,
                    expectedHash = expectedHash,
                    append = append,
                    approval = approval,
                )
            }
        ) {
            is FileOutcome.Written -> outcome.bytes
            is FileOutcome.Refused -> refusal(outcome)
            else -> throw SandboxError("folder_outcome", "The file write did not answer.", true)
        }

    /** A refusal keeps its code: the tool turns the code into the model's next step, not a claim of success. */
    private fun refusal(outcome: FileOutcome.Refused): Nothing =
        throw SandboxError(outcome.code, outcome.message, recoverable = true)

    private fun AgentFolderPage.toMika(): MikaFolderPage = MikaFolderPage(
        entries = entries.map { it.toMika() },
        truncated = truncated,
    )

    private fun AgentFolderEntry.toMika(): MikaFolderEntry = MikaFolderEntry(
        path = path,
        name = name,
        directory = directory,
        writable = writable,
        size = size,
    )
}
