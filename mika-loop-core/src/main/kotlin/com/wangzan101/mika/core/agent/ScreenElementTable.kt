package com.wangzan101.mika.core.agent

import kotlinx.serialization.json.*

/** A model-facing view only; evidence, recordings and the diff source keep the tool's original result. */
internal object ScreenElementTable {
    const val KEY = "elementTables"

    fun hasRows(screen: JsonObject) = screen["elements"] is JsonArray || screen[KEY] is JsonArray

    fun text(result: JsonObject, enabled: Boolean, compact: Boolean = false): String {
        val raw = result.toString()
        if (!enabled || raw.length !in 180..2_000_000 || result["ok"] == JsonPrimitive(false)) return raw
        val nested = result["screen"] as? JsonObject
        val screen = nested ?: result
        if (KEY in screen || "base" in screen || screen["full"] == JsonPrimitive(false) ||
            ("snapshotId" !in screen && "currentApp" !in screen)) return raw
        val elements = screen["elements"] as? JsonArray ?: return raw
        if (elements.size < 3) return raw

        val tables = if (compact) {
            compactSingleTable(elements) ?: return raw
        } else {
            // Keep consecutive groups separate: a missing field is different from JSON null.
            val out = mutableListOf<JsonElement>()
            var start = 0
            while (start < elements.size) {
                val keys = (elements[start] as? JsonObject)?.keys?.toList() ?: return raw
                var end = start + 1
                while (end < elements.size && (elements[end] as? JsonObject)?.keys?.toList() == keys) end++
                out += buildJsonObject {
                    put("columns", JsonArray(keys.map(::JsonPrimitive)))
                    put("rows", JsonArray((start until end).map { JsonArray(elements[it].jsonObject.values.toList()) }))
                }
                start = end
            }
            out
        }
        val view = JsonObject(screen - "elements" + (KEY to JsonArray(tables)))
        val packed = (if (nested == null) view else JsonObject(result + ("screen" to view))).toString()
        val threshold = if (compact) 0.99 else 0.94
        return if (packed.length <= raw.length * threshold && TokenEstimate.of(packed) < TokenEstimate.of(raw)) packed else raw
    }

    /** 紧凑单表：把 center {"x":a,"y":b} 压成 [a,b]，省略全空列，避免属性差异导致表碎片化。 */
    private fun compactSingleTable(elements: JsonArray): List<JsonElement>? {
        val objs = elements.map { it as? JsonObject ?: return null }
        val hasId = objs.any { "resourceId" in it }
        val hasStates = objs.any { "states" in it }
        val hasHint = objs.any { "hint" in it }
        val cols = buildList {
            add("ref"); add("role"); add("name"); add("xy")
            if (objs.any { "size" in it }) add("wh")
            if (hasId) add("id")
            if (hasStates) add("states")
            if (hasHint) add("hint")
        }
        val rows = objs.map { o ->
            val xy = (o["center"] as? JsonObject)?.let { c ->
                val x = c["x"]; val y = c["y"]
                if (x != null && y != null) JsonArray(listOf(x, y)) else c
            } ?: JsonNull
            buildJsonArray {
                for (col in cols) {
                    when (col) {
                        "ref" -> add(o["ref"] ?: JsonNull)
                        "role" -> add(o["role"] ?: JsonNull)
                        "name" -> add(o["name"] ?: JsonNull)
                        "xy" -> add(xy)
                        "wh" -> add(o["size"] ?: JsonNull)
                        "id" -> add(o["resourceId"] ?: JsonNull)
                        "states" -> add(o["states"] ?: JsonNull)
                        "hint" -> add(o["hint"] ?: JsonNull)
                    }
                }
            }
        }
        return listOf(buildJsonObject {
            put("columns", JsonArray(cols.map(::JsonPrimitive)))
            put("rows", JsonArray(rows))
        })
    }
}
