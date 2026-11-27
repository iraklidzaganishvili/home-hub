package com.ikohub

import org.json.JSONArray
import org.json.JSONObject

// Lenient JSON readers shared by the API parsers: blank strings and wrong types read as null.

internal fun JSONObject.string(field: String): String? = when (val value = opt(field)) {
    is String -> value.takeIf(String::isNotBlank)
    is Number, is Boolean -> value.toString()
    else -> null
}
internal fun JSONObject.integer(field: String): Long? = string(field)?.toLongOrNull()
internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull(::optJSONObject)
