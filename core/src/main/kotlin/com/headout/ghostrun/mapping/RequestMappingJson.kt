package com.headout.ghostrun.mapping

import kotlinx.serialization.json.Json

object RequestMappingJson {
    val compact: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    fun encode(mapping: RequestMapping): String =
        compact.encodeToString(RequestMapping.serializer(), mapping)

    fun decode(jsonText: String): RequestMapping =
        compact.decodeFromString(RequestMapping.serializer(), jsonText)
}
