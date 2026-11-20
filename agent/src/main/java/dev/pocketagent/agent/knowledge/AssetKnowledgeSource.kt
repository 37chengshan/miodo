package dev.pocketagent.agent.knowledge

import android.content.res.AssetManager
import android.util.Log

/**
 * Reads the bundled knowledge out of `assets/knowledge`.
 *
 * Assets are listed rather than indexed: `AssetManager.list` returns directory contents, which is the one thing
 * a JAR's resources cannot do. That is why this app does not need Mika's build-time `index.json` generator or the
 * catalogue code that reads it — a generator exists there to work around a limitation that does not apply here.
 *
 * Every read is best-effort. A missing or malformed file costs one app's knowledge; it must never stop the agent
 * from running, because the alternative is an app that will not open because one markdown file is wrong.
 */
class AssetKnowledgeSource(private val assets: AssetManager) : ReferenceSource {

    override fun appIds(): List<String> =
        runCatching { assets.list(ROOT)?.toList().orEmpty().filterNot { it.endsWith(".md") } }
            .onFailure { Log.w(TAG, "knowledge/apps not listable: ${it.javaClass.simpleName}") }
            .getOrDefault(emptyList())

    override fun readAppMd(id: String): String? = read("$ROOT/$id/$APP_MD")

    override fun referenceNames(id: String): List<String> =
        runCatching {
            assets.list("$ROOT/$id/$REFERENCES")?.toList().orEmpty()
                .filter { it.endsWith(".md") }
                .map { it.removeSuffix(".md") }
        }.getOrDefault(emptyList())

    override fun readReference(id: String, name: String): String? =
        read("$ROOT/$id/$REFERENCES/$name.md")

    override fun siteIds(): List<String> =
        runCatching { assets.list(SITES)?.toList().orEmpty().filterNot { it.endsWith(".md") } }
            .onFailure { Log.w(TAG, "knowledge/sites not listable: ${it.javaClass.simpleName}") }
            .getOrDefault(emptyList())

    override fun readSiteMd(id: String): String? = read("$SITES/$id/$SITE_MD")

    private fun read(path: String): String? =
        runCatching { assets.open(path).bufferedReader().use { it.readText() } }
            .onFailure { Log.w(TAG, "knowledge read failed: $path (${it.javaClass.simpleName})") }
            .getOrNull()

    private companion object {
        const val TAG = "PA-KNOWLEDGE"
        const val ROOT = "knowledge/apps"
        const val SITES = "knowledge/sites"
        const val SITE_MD = "SITE.md"
        const val APP_MD = "APP.md"
        const val REFERENCES = "references"
    }
}
