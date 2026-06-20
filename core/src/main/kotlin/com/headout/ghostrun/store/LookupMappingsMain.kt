package com.headout.ghostrun.store

private val DEFAULT_KEYS = listOf(
    "bookingId",
    "paymentId",
    "userId",
    "orderId",
    "providerRef",
    "transactionId",
)

fun main(args: Array<String>) {
    val value = args.firstOrNull()
        ?: System.getenv("GHOSTRUN_IDENTIFIER")
        ?: error("Pass an identifier value: -Pidentifier=<value> or env GHOSTRUN_IDENTIFIER")
    val key = args.getOrNull(1) ?: System.getenv("GHOSTRUN_IDENTIFIER_KEY")

    RequestMappingStore().use { store ->
        val mappings = if (key.isNullOrBlank()) {
            store.findByAnyIdentifier(value, DEFAULT_KEYS)
        } else {
            store.findByIdentifier(key, value)
        }

        if (mappings.isEmpty()) {
            println("No request mappings found for ${key?.let { "$it=" } ?: ""}$value")
            return
        }

        println("Found ${mappings.size} request mapping(s):")
        mappings.forEach { mapping ->
            println("- requestId=${mapping.requestId} repo=${mapping.repo} sha=${mapping.sourceCommitSha}")
            mapping.identifiers.toSortedMap().forEach { (identifierKey, values) ->
                println("  $identifierKey=${values.joinToString(",")}")
            }
        }
    }
}
