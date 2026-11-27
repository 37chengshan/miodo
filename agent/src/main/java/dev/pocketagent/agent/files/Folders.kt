/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the granted-folder file rules.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/FolderFiles.kt
 *             core/src/main/kotlin/com/wangzan101/mika/core/workspace/SandboxPaths.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * What is kept: the opaque `/folders/…` identifier space (never a Linux or host path), the per-segment name rule,
 * the 1 MiB text limit, the SHA-256 revision rule for updates, and the 200-entry listing cap.
 * What changed, and why:
 *   - this app has no Linux sandbox, so there is no `/workspace` and no skills directory: the only paths the model
 *     can name are the folders the owner granted, and the root is `/folders`;
 *   - a symbolic link is not a case here: SAF grants carry no host paths, and the one way a provider can point outside
 *     the granted tree is answered by [Documents.isInside] rather than by resolving a link.
 */
package dev.pocketagent.agent.files

import java.security.MessageDigest

/** One row of a granted folder, in the shape the model reads it. */
data class FolderEntry(
    /** The path to pass back to the file tools. */
    val path: String,
    val name: String,
    val directory: Boolean,
    val writable: Boolean,
    val size: Long? = null,
)

/** A listing: [truncated] means there were more rows than [FolderFiles.LIST_LIMIT]. */
data class FolderPage(val entries: List<FolderEntry>, val truncated: Boolean = false)

/**
 * One folder the owner granted through the system picker.
 *
 * [uri] is the grant's identity, not a path the model may use; [path] is what the model names.
 */
data class FolderGrant(
    val path: String,
    val name: String,
    val writable: Boolean,
    /** False when the folder the grant points at is gone or is not a directory any more. */
    val available: Boolean,
    val uri: String,
)

/**
 * A refusal the model is told about, by code.
 *
 * Codes rather than sentences for the same reason [dev.pocketagent.sysintent.SystemIntentResult] uses them: the
 * sentence belongs to the app's copy table, the code is what a report can quote.
 */
class FolderError(val code: String, message: String) : Exception(message)

/**
 * The file operations of the sandbox, as a seam.
 *
 * A SAF-backed implementation lives in the app; a directory implementation exists so the rules between "the model
 * named this path" and "the provider was touched" can be tested on a real filesystem.
 */
interface FolderFiles {
    fun list(path: String?): FolderPage
    fun read(path: String): ByteArray

    /**
     * Replace or append [content].
     *
     * A null [expectedHash] creates only: an existing file requires the hash [read] returned, so a file the model
     * has not read cannot be silently replaced. Returns the whole file after the write.
     */
    fun write(path: String, content: ByteArray, expectedHash: String?, append: Boolean): ByteArray

    companion object {
        /** One text file, one megabyte. The cap is Mika's measured value and applies to reads and writes alike. */
        const val MAX_BYTES = 1_048_576

        /** How many rows one listing may return before it says so. */
        const val LIST_LIMIT = 200

        /** Longest path the model may name: the same bound upstream uses for its identifier space. */
        const val MAX_PATH = 4096

        fun owns(path: String): Boolean = path == SandboxPaths.ROOT || path.startsWith(SandboxPaths.ROOT + "/")

        fun hash(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

/**
 * The folders the owner granted, and the two things the settings page does to them.
 *
 * Strings rather than [android.net.Uri] so the rules and their tests are plain JVM: the Android implementation is the
 * only thing that parses one.
 */
interface FolderGrants {
    fun grants(): List<FolderGrant>

    /** Takes a persisted read-write grant for [uri]; throws [FolderError] when the folder cannot be one. */
    fun authorize(uri: String)

    /** Releases the grant for [uri]. The next operation on it is refused, in the same process, at once. */
    fun revoke(uri: String)
}

/**
 * The path rules every backend shares.
 *
 * The model sees `/folders/<grant>/<segment>/…` and nothing else. A backend resolves the segments itself; the
 * authority refuses anything this file refuses before a backend is asked, which is what makes "no path outside the
 * granted folders" a property of the sandbox rather than of one provider.
 */
object SandboxPaths {
    const val ROOT = "/folders"

    /** A whole path in the model's own identifier space, split into segments; throws [FolderError] otherwise. */
    fun parts(path: String): List<String> {
        val segments = path.removePrefix("$ROOT/").split('/')
        val invalid = !path.startsWith("$ROOT/") || path.length > FolderFiles.MAX_PATH || segments.any {
            it.isEmpty() || it == "." || it == ".." || it.length > 255 || it.codePoints().anyMatch { cp -> hiddenChar(cp) } || '\\' in it
        }
        if (invalid) {
            throw FolderError(
                "invalid_folder_path",
                "Use a path returned by list_folder_files, without traversal segments.",
            )
        }
        return segments
    }

    /** One name: no separators, no control or format characters, not a dot name. */
    fun plainName(name: String): Boolean =
        name.isNotEmpty() && '/' !in name && '\\' !in name && name != "." && name != ".." &&
            name.codePoints().noneMatch { hiddenChar(it) }

    /**
     * Control characters, format characters (bidi overrides, zero width) and the line/paragraph separators.
     *
     * A name carrying one of these can display as something other than what it is, which is how a file the owner did
     * not choose to write gets written.
     */
    fun hiddenChar(cp: Int): Boolean =
        Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT.toInt() || cp == 0x2028 || cp == 0x2029

}
