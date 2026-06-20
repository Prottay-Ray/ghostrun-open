package com.headout.ghostrun.agent

import com.headout.ghostrun.trace.JsonValue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.IdentityHashMap

/**
 * Reflective object -> [JsonValue] converter for captured locals / I/O payloads.
 *
 * Hard guarantees (instrumented code must never break because of us):
 *  - never throws — any failure degrades to `JsonPrimitive("<unserializable: ...>")`,
 *  - bounded by [AgentConfig.maxDepth], [AgentConfig.maxCollectionSize], [AgentConfig.maxStringLength],
 *  - cycle-safe via an [IdentityHashMap] seen-set.
 *
 * It deliberately uses plain JVM reflection (getters / public fields) rather than kotlin-reflect so the
 * agent stays dependency-light and works against any target on the classpath.
 */
class ValueSerializer(
    private val maxDepth: Int = 3,
    private val maxCollectionSize: Int = 10,
    private val maxStringLength: Int = 200,
) {

    fun serialize(value: Any?): JsonValue = convert(value, 0, IdentityHashMap())

    private fun convert(value: Any?, depth: Int, seen: IdentityHashMap<Any, Boolean>): JsonValue {
        return try {
            when (value) {
                null -> JsonNull
                is CharSequence -> JsonPrimitive(cap(value.toString()))
                is Char -> JsonPrimitive(value.toString())
                is Boolean -> JsonPrimitive(value)
                is Number -> JsonPrimitive(value)
                is Enum<*> -> JsonPrimitive(value.name)
                else -> convertComplex(value, depth, seen)
            }
        } catch (t: Throwable) {
            unserializable(t)
        }
    }

    private fun convertComplex(value: Any, depth: Int, seen: IdentityHashMap<Any, Boolean>): JsonValue {
        // Cycle / re-entrancy guard.
        if (seen.containsKey(value)) return JsonPrimitive("<cycle>")
        if (depth >= maxDepth) return JsonPrimitive(cap(safeToString(value)))

        return when (value) {
            is Map<*, *> -> {
                seen[value] = true
                try {
                    JsonObject(
                        value.entries.take(maxCollectionSize).associate { (k, v) ->
                            k.toString() to convert(v, depth + 1, seen)
                        },
                    )
                } finally {
                    seen.remove(value)
                }
            }

            is Collection<*> -> {
                seen[value] = true
                try {
                    JsonArray(value.take(maxCollectionSize).map { convert(it, depth + 1, seen) })
                } finally {
                    seen.remove(value)
                }
            }

            is Array<*> -> {
                seen[value] = true
                try {
                    JsonArray(value.take(maxCollectionSize).map { convert(it, depth + 1, seen) })
                } finally {
                    seen.remove(value)
                }
            }

            is ByteArray -> JsonPrimitive("<byte[${value.size}]>")
            is IntArray -> JsonArray(value.take(maxCollectionSize).map { JsonPrimitive(it) })
            is LongArray -> JsonArray(value.take(maxCollectionSize).map { JsonPrimitive(it) })
            is DoubleArray -> JsonArray(value.take(maxCollectionSize).map { JsonPrimitive(it) })
            is BooleanArray -> JsonArray(value.take(maxCollectionSize).map { JsonPrimitive(it) })

            else -> convertBean(value, depth, seen)
        }
    }

    /** Treat an arbitrary object as a bean: read its no-arg getters / public fields into a JsonObject. */
    private fun convertBean(value: Any, depth: Int, seen: IdentityHashMap<Any, Boolean>): JsonValue {
        seen[value] = true
        try {
            val props = LinkedHashMap<String, JsonValue>()
            val cls = value.javaClass

            for (m in cls.methods) {
                if (m.parameterCount != 0) continue
                if (m.declaringClass == Any::class.java) continue
                val name = m.name
                val prop = when {
                    name.startsWith("get") && name.length > 3 ->
                        name[3].lowercaseChar() + name.substring(4)
                    name.startsWith("is") && name.length > 2 && m.returnType == Boolean::class.javaPrimitiveType ->
                        name[2].lowercaseChar() + name.substring(3)
                    else -> null
                } ?: continue
                if (prop == "class") continue
                if (props.containsKey(prop)) continue
                props[prop] = try {
                    m.isAccessible = true
                    convert(m.invoke(value), depth + 1, seen)
                } catch (t: Throwable) {
                    unserializable(t)
                }
            }

            // Fall back to public fields for plain POJOs without getters.
            if (props.isEmpty()) {
                for (f in cls.fields) {
                    if (props.size >= maxCollectionSize) break
                    props[f.name] = try {
                        convert(f.get(value), depth + 1, seen)
                    } catch (t: Throwable) {
                        unserializable(t)
                    }
                }
            }

            return if (props.isEmpty()) JsonPrimitive(cap(safeToString(value))) else JsonObject(props)
        } catch (t: Throwable) {
            return unserializable(t)
        } finally {
            seen.remove(value)
        }
    }

    private fun cap(s: String): String =
        if (s.length <= maxStringLength) s else s.substring(0, maxStringLength) + "...(${s.length})"

    private fun safeToString(value: Any): String =
        try {
            value.toString()
        } catch (t: Throwable) {
            "<toString failed: ${t.javaClass.simpleName}>"
        }

    private fun unserializable(t: Throwable): JsonValue =
        JsonPrimitive("<unserializable: ${t.javaClass.simpleName}: ${t.message}>")
}
