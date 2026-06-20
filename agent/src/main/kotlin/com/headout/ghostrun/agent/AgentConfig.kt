package com.headout.ghostrun.agent

import com.headout.ghostrun.store.TraceStore

/**
 * Parsed `-javaagent` argument string. The agent is entirely config-driven: a target service attaches
 * the jar with `key=value` pairs (semicolon- or comma-separated) and the agent captures traces from the
 * configured packages, correlating them by an MDC key, and ships them to Mongo. Zero business-code change.
 *
 * Example:
 *   -javaagent:ghostrun-agent.jar=packages=com.headout;mdcKey=requestId;repo=wall-street;sha=abc123
 *
 * `packages` is the only effectively-required field (without it nothing is instrumented). Configure the
 * broadest application-owned prefixes that should appear in traces, e.g. `packages=com.wallstreet` for a
 * multi-module repo, or `packages=com.wallstreet,tourlandish` when app control flow crosses roots.
 * Use `excludePackages` to denylist value-carrier/generated roots inside those packages (models, DTOs,
 * enums, JOOQ output) so broad capture does not become storage-heavy noise. [mongoUri] falls back to env
 * `GHOSTRUN_MONGO_URI`; when still null the agent runs with a no-op sink.
 */
data class AgentConfig(
    val packages: List<String>,
    val mdcKey: String = "requestId",
    val mongoUri: String? = null,
    val repo: String = "unknown-repo",
    val sha: String = "unknown-sha",
    /** Value serialization tuning — kept here so a noisy target can be dialed down via agent args. */
    val maxDepth: Int = 2,
    val maxCollectionSize: Int = 5,
    val maxStringLength: Int = 120,
    val excludePackages: List<String> = emptyList(),
) {
    /** Packages always excluded from instrumentation to avoid recursion / JDK churn. */
    val excludedPrefixes: List<String> = DEFAULT_EXCLUDES + excludePackages

    fun matchesPackage(typeName: String): Boolean {
        if (excludedPrefixes.any { typeName.startsWith(it) }) return false
        return packages.any { typeName.startsWith(it) }
    }

    companion object {
        private val DEFAULT_EXCLUDES = listOf(
            "com.headout.ghostrun.agent",
            "com.headout.ghostrun.api",
            "net.bytebuddy.",
            "kotlin.",
            "kotlinx.",
            "java.",
            "javax.",
            "jdk.",
            "sun.",
            "com.sun.",
            "org.slf4j.",
            "org.bson.",
            "com.mongodb.",
        )

        /**
         * Parse the agent argument string. Tolerant: unknown keys are ignored, blanks are skipped, and a
         * null/blank arg yields an empty allowlist (the agent then instruments nothing — safe by default).
         */
        fun parse(agentArgs: String?): AgentConfig {
            val kv: Map<String, String> = splitAssignments(agentArgs ?: "")
                .mapNotNull { token ->
                    val t = token.trim()
                    if (t.isEmpty()) return@mapNotNull null
                    val idx = t.indexOf('=')
                    if (idx <= 0) return@mapNotNull null
                    t.substring(0, idx).trim() to t.substring(idx + 1).trim()
                }
                .toMap()

            val packages = (kv["packages"] ?: kv["rootPackages"] ?: "")
                .split('|', ',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val excludePackages = (kv["excludePackages"] ?: kv["excludes"] ?: "")
                .split('|', ',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            return AgentConfig(
                packages = packages,
                mdcKey = kv["mdcKey"]?.takeIf { it.isNotEmpty() } ?: "requestId",
                mongoUri = kv["mongoUri"]?.takeIf { it.isNotEmpty() }
                    ?: System.getenv(TraceStore.MONGO_URI_ENV),
                repo = kv["repo"]?.takeIf { it.isNotEmpty() } ?: "unknown-repo",
                sha = kv["sha"]?.takeIf { it.isNotEmpty() } ?: "unknown-sha",
                maxDepth = kv["maxDepth"]?.toIntOrNull() ?: 2,
                maxCollectionSize = kv["maxCollectionSize"]?.toIntOrNull() ?: 5,
                maxStringLength = kv["maxStringLength"]?.toIntOrNull() ?: 120,
                excludePackages = excludePackages,
            )
        }

        /**
         * Split `key=value` assignments. Semicolon is always a separator. Comma is a separator only when
         * the next non-blank characters look like another `key=`, so `packages=a,b;repo=x` and the older
         * `packages=a,repo=x` form both work.
         */
        private fun splitAssignments(input: String): List<String> {
            if (input.isBlank()) return emptyList()
            val out = ArrayList<String>()
            var start = 0
            var i = 0
            while (i < input.length) {
                val ch = input[i]
                val separator = ch == ';' || (ch == ',' && nextLooksLikeAssignment(input, i + 1))
                if (separator) {
                    out.add(input.substring(start, i))
                    start = i + 1
                }
                i++
            }
            out.add(input.substring(start))
            return out
        }

        private fun nextLooksLikeAssignment(input: String, from: Int): Boolean {
            var i = from
            while (i < input.length && input[i].isWhitespace()) i++
            if (i >= input.length || !input[i].isLetter()) return false
            while (i < input.length) {
                val ch = input[i]
                when {
                    ch == '=' -> return true
                    ch == ';' || ch == ',' || ch.isWhitespace() -> return false
                    ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.' -> i++
                    else -> return false
                }
            }
            return false
        }
    }
}
