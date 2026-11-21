package dev.pocketagent.agent.settings

import org.json.JSONArray
import org.json.JSONObject

/**
 * M04: the planner's `settings` object, read with this app's own rules instead of the model's.
 *
 * The shape is the one described in the planner prompt:
 *
 *   `{"settings":{"action":"set","id":"persona.agentName","value":"Chengshan"}}`
 *   `{"settings":{"action":"get","ids":["live.fps"]}}`
 *   `{"settings":{"action":"open","page":"model"}}`
 *
 * Every branch here answers a [SettingsRequest]; a request the runtime cannot justify becomes
 * [SettingsRequest.Clarify], which the session turns into one question. There is no code path that invents a
 * value, defaults an id, or applies a batch: one proposal, one id.
 */
object SettingsJson {
    private const val MAX_GET_IDS = 12

    fun parse(settings: JSONObject): SettingsRequest {
        val action = (settings.opt("action") as? String)?.trim()?.lowercase()
            ?: return SettingsRequest.Clarify(SettingProblem.BadShape)
        return when (action) {
            "set" -> parseSet(settings)
            "get" -> parseGet(settings)
            "open" -> parseOpen(settings)
            else -> SettingsRequest.Clarify(SettingProblem.BadShape)
        }
    }

    private fun parseSet(json: JSONObject): SettingsRequest {
        val id = SettingId.ofWire((json.opt("id") as? String)?.trim())
            ?: return SettingsRequest.Clarify(SettingProblem.UnknownSetting)
        val raw = json.opt("value") as? String
            ?: return SettingsRequest.Clarify(SettingProblem.MissingValue)
        val normalized = id.normalize(raw)
            ?: return SettingsRequest.Clarify(SettingProblem.InvalidValue)
        return SettingsRequest.Set(SettingChange(id, normalized))
    }

    private fun parseGet(json: JSONObject): SettingsRequest {
        val array: JSONArray = json.optJSONArray("ids")
            ?: return SettingsRequest.Clarify(SettingProblem.BadShape)
        if (array.length() == 0) return SettingsRequest.Clarify(SettingProblem.MissingValue)
        if (array.length() > MAX_GET_IDS) return SettingsRequest.Clarify(SettingProblem.TooManyIds)
        val ids = LinkedHashSet<SettingId>(array.length())
        for (i in 0 until array.length()) {
            val wire = array.opt(i) as? String
                ?: return SettingsRequest.Clarify(SettingProblem.BadShape)
            val id = SettingId.ofWire(wire.trim())
                ?: return SettingsRequest.Clarify(SettingProblem.UnknownSetting)
            ids += id
        }
        return SettingsRequest.Get(ids)
    }

    private fun parseOpen(json: JSONObject): SettingsRequest {
        val page = SettingsPage.ofWire((json.opt("page") as? String)?.trim())
            ?: return SettingsRequest.Clarify(SettingProblem.UnknownPage)
        return SettingsRequest.Open(page)
    }
}
