/*
 * F8-FILE: what a host must supply so the model's file tools can exist.
 *
 * The grants and the file backend are two views of one platform surface (the ContentResolver), which is why they
 * arrive together: a sandbox that could list folders but not read them, or the reverse, would be a state no host is
 * ever in.
 */
package dev.pocketagent.agent.files

class FolderSandboxHost(
    val grants: FolderGrants,
    /** Internal so the Mika adapter reads it directly; reflection by name broke under R8 in release (11-30). */
    internal val files: FolderFiles,
) {
    /**
     * The tools for one run, with *that run's* approval seam.
     *
     * Per run rather than shared: the seam carries the run it belongs to (its owner-wait, its Stop), and a sandbox
     * built once at startup would have no run to ask.
     */
    fun tools(approval: FileWriteApproval): FileTools = FileTools(FileSandbox(grants, files), approval)
}
