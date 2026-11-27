/*
 * F8-FILE: the one place the app's sandbox host is built and held.
 *
 * A holder rather than a parameter because two surfaces need the same instance and neither is in a position to
 * construct it: the settings page (which takes grants from the system picker) and the agent session (which reads and
 * writes through them). Building two would mean two grant stores reading one ContentResolver — harmless today, and
 * exactly the kind of duplicate that stops being harmless when one of them grows a cache.
 *
 * The session's [FolderSandboxHost] is installed at startup by [install]; until then, and in a build with no
 * files app, this is null and the file tools are simply not offered.
 */
package dev.pocketagent.appui.folders

import android.content.Context
import dev.pocketagent.agent.files.AndroidFolders
import dev.pocketagent.agent.files.FolderGrants
import dev.pocketagent.agent.files.FolderSandboxHost

object FolderHolder {

    @Volatile
    private var host: FolderSandboxHost? = null

    /** The grants the settings page manages, or null before [install]. */
    val grants: FolderGrants?
        get() = host?.grants

    /** Builds the host for [context] once. Safe to call on every start; a second call changes nothing. */
    fun install(context: Context): FolderSandboxHost {
        host?.let { return it }
        val built = synchronized(this) {
            host ?: AndroidFolders.host(context.applicationContext.contentResolver).also { host = it }
        }
        return built
    }

    /** A test or a wiped install starts over. */
    fun reset() {
        synchronized(this) { host = null; testGrants = null }
    }

    /** UI-gate tests: the page reads grants without a platform. */
    @Volatile
    private var testGrants: FolderGrants? = null

    internal fun installForTest(grants: FolderGrants) {
        synchronized(this) { testGrants = grants }
    }

    /** The grant store the page shows: a test's when one is installed, the platform's otherwise. */
    internal val pageGrants: FolderGrants?
        get() = testGrants ?: grants
}
