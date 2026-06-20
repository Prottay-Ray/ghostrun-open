package com.headout.ghostrun.store

import com.headout.ghostrun.mapping.RequestMapping
import com.headout.ghostrun.mapping.RequestMappingJson
import com.mongodb.client.model.Filters
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.Updates
import com.mongodb.kotlin.client.MongoClient
import org.bson.Document
import org.bson.json.JsonMode
import org.bson.json.JsonWriterSettings

/**
 * Mongo-backed request identifier mapping store. One document per requestId, `_id == requestId`.
 */
class RequestMappingStore(
    uri: String = requireUri(),
    dbName: String = System.getenv("GHOSTRUN_MONGO_DB") ?: "ghostrun",
    collectionName: String = "request_mappings",
) : AutoCloseable {

    private val client = MongoClient.create(uri)
    private val collection = client.getDatabase(dbName).getCollection<Document>(collectionName)

    fun save(mapping: RequestMapping) {
        val setFields = Updates.combine(
            Updates.set("requestId", mapping.requestId),
            Updates.set("repo", mapping.repo),
            Updates.set("sourceCommitSha", mapping.sourceCommitSha),
            Updates.set("updatedAt", mapping.updatedAt),
            Updates.min("startedAt", mapping.startedAt),
        )

        val identifierUpdates = mapping.identifiers
            .filterKeys { RequestMapping.isValidKey(it) }
            .mapValues { (_, values) -> values.filter { it.isNotBlank() }.distinct() }
            .filterValues { it.isNotEmpty() }
            .map { (key, values) ->
                Updates.addEachToSet("identifiers.$key", values)
            }

        val updates = if (identifierUpdates.isEmpty()) {
            setFields
        } else {
            Updates.combine(listOf(setFields) + identifierUpdates)
        }

        collection.updateOne(
            Filters.eq("_id", mapping.requestId),
            updates,
            UpdateOptions().upsert(true),
        )
    }

    fun load(requestId: String): RequestMapping? {
        val doc = collection.find(Filters.eq("_id", requestId)).firstOrNull() ?: return null
        return RequestMappingJson.decode(doc.toJson(RELAXED))
    }

    fun findByIdentifier(key: String, value: String, limit: Int = 50): List<RequestMapping> {
        require(RequestMapping.isValidKey(key)) { "Invalid identifier key: $key" }
        if (value.isBlank()) return emptyList()
        return collection
            .find(Filters.eq("identifiers.$key", value))
            .limit(limit)
            .map { RequestMappingJson.decode(it.toJson(RELAXED)) }
            .toList()
    }

    fun findByAnyIdentifier(value: String, keys: List<String>, limit: Int = 50): List<RequestMapping> {
        if (value.isBlank() || keys.isEmpty()) return emptyList()
        val validKeys = keys.filter { RequestMapping.isValidKey(it) }
        if (validKeys.isEmpty()) return emptyList()
        val filter = Filters.or(validKeys.map { Filters.eq("identifiers.$it", value) })
        return collection
            .find(filter)
            .limit(limit)
            .map { RequestMappingJson.decode(it.toJson(RELAXED)) }
            .toList()
    }

    override fun close() = client.close()

    companion object {
        private val RELAXED: JsonWriterSettings =
            JsonWriterSettings.builder().outputMode(JsonMode.RELAXED).build()

        private fun requireUri(): String =
            System.getenv(TraceStore.MONGO_URI_ENV)
                ?: error("${TraceStore.MONGO_URI_ENV} is not set; provide a cloud Mongo/Atlas connection string")
    }
}
