package io.github.brianm998.keylapse.project

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Brings a project file's JSON up to [ProjectFile.CURRENT_VERSION], one version at a time. */
object Migration {
    private val steps: Map<Int, (JsonObject) -> JsonObject> = mapOf(
        1 to ::v1ToV2, 2 to ::v2ToV3,
        // New analysis fields have defaults. Existing rectangles remain in engine pixels.
        3 to { JsonObject(it + ("schemaVersion" to JsonPrimitive(4))) },
        4 to ::v4ToV5,
        // Version 6 adds the remembered export photo format, which is optional: older files simply have none.
        5 to { JsonObject(it + ("schemaVersion" to JsonPrimitive(6))) },
        // Version 7 adds the frames of each engine that are not reviewed yet; older files have none.
        6 to { JsonObject(it + ("schemaVersion" to JsonPrimitive(7))) },
        // Version 8 lets an analysis have no window (smoothing Auto). Every older analysis has a fixed window, which
        // stays as it is, with its result; nothing is marked stale.
        7 to { JsonObject(it + ("schemaVersion" to JsonPrimitive(8))) },
        // Version 9 adds the remembered program for the finals, which is optional: older files simply have none.
        8 to { JsonObject(it + ("schemaVersion" to JsonPrimitive(9))) },
    )

    /**
     * Version 4 shared `layers.base`, `layers.deflicker` and `analysis` between engines and stored keyframes per
     * engine. Version 5 has one record per engine under `engines`. The shared values go to the engine that was
     * active; the other engines keep their keyframes, with unknown version, no deflicker and default base.
     */
    private fun v4ToV5(old: JsonObject): JsonObject {
        val engine = old["engine"] as? JsonObject
            ?: throw ProjectFormatException("Version 4 project file has no engine.")
        val activeId = engine["id"]?.jsonPrimitive?.contentOrNull
            ?: throw ProjectFormatException("Version 4 project file has no engine id.")
        val layers = old["layers"] as? JsonObject ?: JsonObject(emptyMap())
        val keyframes = layers["keyframes"] as? JsonObject ?: JsonObject(emptyMap())
        val records = LinkedHashMap<String, JsonElement>()
        for ((id, list) in keyframes) records[id] = JsonObject(mapOf("keyframes" to list))
        val active = LinkedHashMap<String, JsonElement>((records[activeId] as? JsonObject) ?: emptyMap())
        active["version"] = engine["version"] ?: JsonNull
        layers["base"]?.let { active["base"] = it }
        layers["deflicker"]?.let { active["deflicker"] = it }
        old["analysis"]?.takeIf { it !is JsonNull }?.let { active["analysis"] = it }
        records[activeId] = JsonObject(active.filterValues { it !is JsonNull })
        val out = LinkedHashMap<String, JsonElement>()
        for ((k, v) in old) if (k != "layers" && k != "analysis") out[k] = v
        out["schemaVersion"] = JsonPrimitive(5)
        out["engines"] = JsonObject(records)
        return JsonObject(out)
    }

    // Older offsets have no measured target to establish that they are current.
    private fun v2ToV3(old: JsonObject): JsonObject {
        val offsets = (old["layers"] as? JsonObject)?.get("deflicker") as? JsonObject
        val analysis = if (offsets.isNullOrEmpty()) JsonNull else JsonObject(
            mapOf(
                "target" to JsonObject(emptyMap()), "window" to JsonPrimitive(15),
                "area" to JsonNull, "state" to JsonPrimitive("STALE"),
            ),
        )
        return JsonObject(old + mapOf("schemaVersion" to JsonPrimitive(3), "analysis" to analysis))
    }

    fun migrate(root: JsonObject): JsonObject {
        val version = (root["schemaVersion"] as? JsonPrimitive)?.intOrNull
            ?: throw ProjectFormatException("The project file has no schema version.")
        if (version > ProjectFile.CURRENT_VERSION) {
            throw ProjectFormatException(
                "This project was saved by a newer Keylapse (schema version $version; " +
                    "this version reads up to ${ProjectFile.CURRENT_VERSION}). Update Keylapse to open it.",
            )
        }
        if (version < 1) throw ProjectFormatException("Unknown project schema version $version.")
        var current = root
        for (v in version until ProjectFile.CURRENT_VERSION) {
            val step = steps[v] ?: throw ProjectFormatException("No migration from schema version $v.")
            current = step(current)
        }
        return current
    }

    /**
     * Version 1 had a flat `engineId` and `engineVersion`, a single `keyframes` list that
     * belonged to that engine, and `layers.base`/`layers.deflicker` at the top level.
     * Version 2 nests the engine, and stores keyframes per engine under `layers`.
     */
    private fun v1ToV2(old: JsonObject): JsonObject {
        val engineId = old["engineId"]?.jsonPrimitive?.contentOrNull
            ?: throw ProjectFormatException("Version 1 project file has no engineId.")
        val engineVersion = old["engineVersion"]?.jsonPrimitive?.contentOrNull ?: ""
        val keyframes: JsonElement = old["keyframes"] ?: JsonArray(emptyList())
        val layers = JsonObject(
            mapOf(
                "base" to (old["base"] ?: JsonObject(emptyMap())),
                "keyframes" to JsonObject(mapOf(engineId to keyframes)),
                "deflicker" to (old["deflicker"] ?: JsonObject(emptyMap())),
            ),
        )
        val dropped = setOf("engineId", "engineVersion", "keyframes", "base", "deflicker", "schemaVersion")
        val out = LinkedHashMap<String, JsonElement>()
        out["schemaVersion"] = JsonPrimitive(2)
        for ((k, v) in old) if (k !in dropped && v !is JsonNull) out[k] = v
        out["engine"] = JsonObject(mapOf("id" to JsonPrimitive(engineId), "version" to JsonPrimitive(engineVersion)))
        out["layers"] = layers
        return JsonObject(out)
    }
}
