package top.wkbin.taixu.harness.gemini

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 将标准 JSON Schema 投影为 Google Gemini `functionDeclarations.parameters` 接受的受限 OpenAPI 子集：
 * - 剥离 `$schema`、`$id`、`$comment`、`additionalProperties`、`default`；
 * - 展平可空联合类型（`"type": ["string", "null"]` 或 `anyOf` / `oneOf` 含 `null`）为目标类型 + `nullable: true`；
 * - 合并 `allOf` 节点中的 `properties` 与 `required`。
 */
internal object GeminiToolSchemaProjector {
    private val STRIPPED_KEYS = setOf(
        "\$schema",
        "\$id",
        "\$comment",
        "additionalProperties",
        "default",
        "title",
    )

    fun project(schema: JsonObject): JsonObject = projectObject(schema)

    private fun projectObject(obj: JsonObject): JsonObject {
        val merged = linkedMapOf<String, JsonElement>()
        var nullable = (obj["nullable"] as? JsonPrimitive)?.contentOrNull == "true"

        // 1. 合并 allOf（常用于组合多个对象字段约束）
        val allOfProps = linkedMapOf<String, JsonElement>()
        val allOfRequired = linkedSetOf<String>()
        (obj["allOf"] as? JsonArray)?.forEach { item ->
            val sub = (item as? JsonObject)?.let(::projectObject) ?: return@forEach
            (sub["properties"] as? JsonObject)?.let { allOfProps.putAll(it) }
            (sub["required"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.let { allOfRequired.addAll(it) }
        }

        // 2. 规约 anyOf / oneOf（提取首个非 null 变体，若含 null 标记 nullable=true）
        val union = (obj["anyOf"] as? JsonArray) ?: (obj["oneOf"] as? JsonArray)
        var unionChoice: JsonObject? = null
        if (union != null) {
            val nonNull = mutableListOf<JsonObject>()
            union.forEach { el ->
                val sub = el as? JsonObject ?: return@forEach
                val typeStr = (sub["type"] as? JsonPrimitive)?.contentOrNull?.lowercase()
                if (typeStr == "null") {
                    nullable = true
                } else {
                    nonNull += sub
                }
            }
            if (nonNull.isNotEmpty()) {
                val chosen = projectObject(nonNull.first())
                val mergedProps = linkedMapOf<String, JsonElement>()
                val mergedReq = linkedSetOf<String>()
                nonNull.forEach { variant ->
                    val proj = projectObject(variant)
                    (proj["properties"] as? JsonObject)?.let { mergedProps.putAll(it) }
                    (proj["required"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.let { mergedReq.addAll(it) }
                }
                unionChoice = if (mergedProps.isNotEmpty() && (chosen["type"] as? JsonPrimitive)?.contentOrNull == "object") {
                    buildJsonObject {
                        chosen.forEach { (k, v) -> if (k != "properties" && k != "required") put(k, v) }
                        put("properties", JsonObject(mergedProps))
                        // 多分支属性并集不再强制要求仅属于单分支的 required，避免 400
                        if (nonNull.size == 1 && mergedReq.isNotEmpty()) {
                            put("required", JsonArray(mergedReq.map(::JsonPrimitive)))
                        }
                    }
                } else {
                    chosen
                }
            }
        }

        obj.forEach { (key, value) ->
            if (key in STRIPPED_KEYS || key == "anyOf" || key == "oneOf" || key == "allOf") return@forEach
            when (key) {
                "type" -> {
                    when (value) {
                        is JsonArray -> {
                            val types = value.mapNotNull { it.jsonPrimitive.contentOrNull?.lowercase() }
                            if ("null" in types) nullable = true
                            val primary = types.firstOrNull { it != "null" } ?: "string"
                            merged["type"] = JsonPrimitive(primary)
                        }
                        else -> merged["type"] = value
                    }
                }
                "properties" -> {
                    val map = linkedMapOf<String, JsonElement>()
                    (value as? JsonObject)?.forEach { (propName, propVal) ->
                        map[propName] = (propVal as? JsonObject)?.let(::projectObject) ?: propVal
                    }
                    merged["properties"] = JsonObject(map)
                }
                "items" -> {
                    merged["items"] = when (value) {
                        is JsonObject -> projectObject(value)
                        is JsonArray -> value.firstOrNull()?.let { first ->
                            (first as? JsonObject)?.let(::projectObject) ?: first
                        } ?: buildJsonObject { put("type", "string") }
                        else -> value
                    }
                }
                else -> merged[key] = value
            }
        }

        if (unionChoice != null) {
            unionChoice.forEach { (k, v) ->
                if (!merged.containsKey(k)) merged[k] = v
            }
        }
        if (allOfProps.isNotEmpty()) {
            val combined = linkedMapOf<String, JsonElement>()
            (merged["properties"] as? JsonObject)?.let { combined.putAll(it) }
            combined.putAll(allOfProps)
            merged["properties"] = JsonObject(combined)
            if (!merged.containsKey("type")) merged["type"] = JsonPrimitive("object")
        }
        if (allOfRequired.isNotEmpty()) {
            val combinedReq = linkedSetOf<String>()
            (merged["required"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.let { combinedReq.addAll(it) }
            combinedReq.addAll(allOfRequired)
            merged["required"] = JsonArray(combinedReq.map(::JsonPrimitive))
        }
        if (nullable && merged.containsKey("type")) {
            merged["nullable"] = JsonPrimitive(true)
        }
        if (merged["type"]?.jsonPrimitive?.contentOrNull == "object" && !merged.containsKey("properties")) {
            merged["properties"] = buildJsonObject {}
        }
        return JsonObject(merged)
    }
}
