package com.rekanbridge.app

import org.json.JSONArray
import org.json.JSONObject

/** Pure Map/List (v3 logic results) <-> JSONObject conversion. */
object JsonMaps {

    fun any(v: Any?): Any = when (v) {
        null -> JSONObject.NULL
        is Map<*, *> -> {
            val o = JSONObject()
            for ((k, value) in v) o.put(k.toString(), any(value))
            o
        }
        is List<*> -> {
            val a = JSONArray()
            for (e in v) a.put(any(e))
            a
        }
        is Boolean, is Number, is String -> v
        else -> v.toString()
    }

    fun of(map: Map<String, Any?>): JSONObject = any(map) as JSONObject

    fun arrayOf(list: List<Map<String, Any?>>): JSONArray = any(list) as JSONArray
}
