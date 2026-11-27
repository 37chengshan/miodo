/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the granted-folder authority.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/cap/sandbox/GrantedFolderFiles.kt
 *             app/src/main/java/com/wangzan101/mika/ui/GrantedFoldersSection.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * What is kept: the persisted platform grant is the only authority; the model's `/folders/<key>` is a hash of the
 * grant's own URI so a folder keeps its name across restarts and a revoked folder's key names nothing; authorize
 * verifies read-write before the grant is kept, and revoke releases it; every operation re-reads the live grant.
 *
 * What changed:
 *   - the persistence is a seam ([GrantPersistence]) rather than the ContentResolver itself, so the ordering (grant
 *     kept before it is reported, released before it is forgotten) is a JVM test;
 *   - a grant whose folder no longer resolves is kept but marked unavailable, so the settings page can say why the
 *     folder stopped working instead of it silently disappearing.
 */
package dev.pocketagent.agent.files

/**
 * What the platform can do about persisted folder grants, as this app needs it.
 *
 * One implementation is the ContentResolver; a test implements it over a map.
 */
interface GrantPersistence {
    /** The grants the platform still holds, in the order the owner added them. */
    fun persisted(): List<PersistedGrant>

    /** Keep a read-write grant on [uri]; false when the platform would not keep it. */
    fun take(uri: String): Boolean

    fun release(uri: String): Boolean

    /** The folder's display name and whether it is still a directory, or null when it cannot be reached. */
    fun describe(uri: String): FolderDescription?

    /** Whether [uri] is a tree the platform recognises as a folder grant at all. */
    fun isTree(uri: String): Boolean
}

data class PersistedGrant(val uri: String, val readable: Boolean, val writable: Boolean)

data class FolderDescription(val name: String, val directory: Boolean, val writable: Boolean)

/**
 * The owner's granted folders.
 *
 * The key is a hash of the grant URI rather than a counter: it survives a restart, two grants of the same folder
 * collapse onto one entry, and a revoked folder's key can never be handed to a different folder later.
 */
class FolderGrantStore(private val persistence: GrantPersistence) : FolderGrants, FolderTrees {

    override fun grants(): List<FolderGrant> = persistence.persisted().filter { it.readable }.map { grant ->
        val description = persistence.describe(grant.uri)
        FolderGrant(
            path = pathFor(grant.uri),
            name = description?.name ?: grant.uri.substringAfterLast('/'),
            writable = grant.writable && description?.writable == true,
            available = description?.directory == true,
            uri = grant.uri,
        )
    }

    /**
     * Keep a grant the system picker returned.
     *
     * Read-write is required, and verified from the folder itself rather than from the grant's flags alone: a
     * provider may hand out a write flag on a folder it will still refuse to create in, and the owner would find out
     * only when a task failed.
     */
    override fun authorize(uri: String) {
        if (!persistence.isTree(uri)) {
            throw FolderError("invalid_folder", "Choose a folder with the system picker.")
        }
        if (!persistence.take(uri)) {
            throw FolderError("folder_access_denied", "The system did not keep this folder's permission.")
        }
        val description = persistence.describe(uri)
        val kept = persistence.persisted().firstOrNull { it.uri == uri }
        if (description?.directory != true || kept?.writable != true || description.writable != true) {
            persistence.release(uri)
            throw FolderError(
                "folder_access_denied",
                "This folder does not allow reading and writing. Choose another folder.",
            )
        }
    }

    override fun revoke(uri: String) {
        // Released first: the platform's grant going away is what makes the next operation fail, and forgetting the
        // entry first would leave a window in which the sandbox believes a folder it can still read is gone.
        persistence.release(uri)
    }

    override fun tree(path: String): FolderTree? {
        val grant = persistence.persisted().firstOrNull { it.readable && pathFor(it.uri) == path } ?: return null
        return FolderTree(grant.uri, grant.writable)
    }

    private fun pathFor(uri: String) =
        SandboxPaths.ROOT + "/" + FolderFiles.hash(uri.toByteArray(Charsets.UTF_8)).take(KEY_CHARS)

    private companion object {
        /**
         * 24 hex characters, as upstream: enough that two folders on one phone cannot collide, short enough that the
         * model reads it as an identifier rather than as a path.
         */
        const val KEY_CHARS = 24
    }
}
