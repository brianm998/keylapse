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
    )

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
