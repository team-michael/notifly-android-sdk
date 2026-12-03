package tech.notifly.inapp

import org.json.JSONArray
import org.json.JSONObject

internal fun JSONObject.toSegmentRecord(): Map<String, Any?> = keys().asSequence().associateWith { opt(it).toSegmentValue() }

internal fun Map<String, Any?>.toSegmentRecord(): Map<String, Any?> = mapValues { (_, value) -> value.toSegmentValue() }

internal fun Any?.toSegmentValue(): Any? {
    if (this === JSONObject.NULL) return null
    return when (this) {
        is JSONObject -> toSegmentRecord()
        is JSONArray -> List(length()) { opt(it).toSegmentValue() }
        is Map<*, *> -> mapValues { (_, value) -> value.toSegmentValue() }
        is List<*> -> map { it.toSegmentValue() }
        is Array<*> -> map { it.toSegmentValue() }
        else -> this
    }
}
