package dev.pocketagent.agent.mika.capabilities

import com.wangzan101.mika.core.knowledge.GuideCatalog
import com.wangzan101.mika.core.knowledge.IndexEntry
import com.wangzan101.mika.core.knowledge.KnowledgeEntry
import com.wangzan101.mika.core.knowledge.KnowledgeIndex
import com.wangzan101.mika.core.knowledge.Surface

/**
 * Host-supplied app knowledge merged into Mika's [com.wangzan101.mika.core.knowledge.KnowledgeStore]
 * without modifying upstream `mika-loop-core` bundled resources or golden prompt snapshots.
 */
internal object MikaExtraKnowledge {
    private const val RAILWAY_12306_RESOURCE = "/mika_extra_knowledge/railway_12306.md"

    fun withHostEntries(bundled: List<KnowledgeEntry>): List<KnowledgeEntry> {
        val existing = bundled.mapTo(HashSet()) { it.name }
        val extras = buildList {
            if ("railway-12306" !in existing) {
                add(railway12306Entry())
            }
        }
        return if (extras.isEmpty()) bundled else bundled + extras
    }

    fun withHostCatalog(bundled: GuideCatalog): GuideCatalog {
        val entry = railway12306Entry()
        val body = entry.body ?: return bundled
        val row = IndexEntry(
            kind = KnowledgeIndex.APP,
            name = entry.name,
            display = entry.display,
            description = entry.description,
            packages = entry.packages,
            domains = entry.domains,
            aliases = entry.aliases,
            open = entry.open,
        )
        return GuideCatalog.withExtraEntries(
            bundled = bundled,
            extraRows = listOf(row),
            extraBodies = mapOf("${KnowledgeIndex.APP}:${entry.name}" to body),
        )
    }

    private fun railway12306Entry(): KnowledgeEntry {
        val body = runCatching {
            MikaExtraKnowledge::class.java.getResourceAsStream(RAILWAY_12306_RESOURCE)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
                ?.trim()
        }.getOrNull()
        return KnowledgeEntry(
            name = "railway-12306",
            display = "铁路12306", // i18n-allow: official app proper name for knowledge matching
            surface = Surface.Android,
            packages = listOf("com.MobileTicket"),
            domains = listOf("12306.cn"),
            aliases = listOf(
                "12306",
                "铁路12306", // i18n-allow: official app alias for knowledge matching
                "高铁", // i18n-allow: rail keyword for 12306 knowledge matching
                "动车", // i18n-allow: rail keyword for 12306 knowledge matching
                "火车票", // i18n-allow: rail keyword for 12306 knowledge matching
                "Railway 12306",
            ),
            open = "铁路12306", // i18n-allow: official app proper name for knowledge matching
            description = "China Railway 12306 train schedule, seat availability, and ticket price lookup",
            body = body,
        )
    }
}
