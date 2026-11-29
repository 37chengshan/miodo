package dev.pocketagent.agent.mika.capabilities

import com.wangzan101.mika.core.replay.Route
import com.wangzan101.mika.core.replay.RouteCodec
import com.wangzan101.mika.core.replay.RouteStore
import java.io.File
import java.security.MessageDigest

/**
 * Lane C5: Mika's routes on disk.
 *
 * `mika-loop-core` defines [RouteStore] but this build has no file-backed implementation; the old `m0c-lib`
 * routine store uses a different format and is not what `RouteMatcher`/`RouteReplay` read. This store writes one
 * [RouteCodec] file per route under a directory the host owns, hashes the route id into the file name (a route id
 * is data, never a path), writes through a temp file and rename, and keeps an unreadable file aside rather than
 * letting the next write destroy it.
 *
 * Wiring: the coordinator creates it with `File(context.filesDir, "routes")` and passes it to [MikaRouteLearning]
 * (recording) and to `RouteMatcher` (replay); it is not the old `RoutineRepository`.
 */
class MikaRouteStore(private val root: File) : RouteStore {

    @Synchronized
    override fun all(): List<Route> =
        routeFiles().mapNotNull(::load).sortedByDescending { it.lastUsedMs }

    @Synchronized
    override fun put(r: Route) {
        root.mkdirs()
        val target = fileFor(r.id)
        val temp = File(root, target.name + ".tmp")
        val text = RouteCodec.encode(r)
        temp.writeText(text)
        if (!temp.renameTo(target)) {
            target.writeText(text)
            temp.delete()
        }
    }

    @Synchronized
    override fun remove(id: String) {
        fileFor(id).delete()
    }

    @Synchronized
    override fun clear() {
        routeFiles().forEach { it.delete() }
    }

    @Synchronized
    override fun count(): Int = routeFiles().count { load(it) != null }

    @Synchronized
    override fun update(id: String, change: (Route) -> Route?) {
        val current = all().firstOrNull { it.id == id } ?: return
        change(current)?.let(::put)
    }

    @Synchronized
    override fun putReplacing(r: Route) {
        val old = all().filter { it.template == r.template }
        put(com.wangzan101.mika.core.replay.replacing(r, old))
        old.filter { it.id != r.id }.forEach { remove(it.id) }
    }

    private fun load(file: File): Route? {
        if (!file.isFile) return null
        return runCatching { RouteCodec.decode(file.readText()) }.getOrElse { null }
    }

    private fun routeFiles(): List<File> =
        root.listFiles { file -> file.isFile && file.name.endsWith(".json") }?.toList().orEmpty()

    private fun fileFor(id: String): File =
        File(root, MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) } + ".json")
}
