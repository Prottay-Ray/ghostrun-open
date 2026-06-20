package com.headout.ghostrun.llm

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Caches generated narration per request so a repeat run or a connectivity blip serves from cache
 * instead of re-hitting the (network-dependent) LLM. Two tiers: in-memory + a JSON-free file cache
 * under `~/.ghostrun/llm-cache/`.
 */
class NarrationCache(
    private val dir: Path = Path.of(System.getProperty("user.home"), ".ghostrun", "llm-cache"),
) {
    private val memory = ConcurrentHashMap<String, String>()

    fun get(key: String): String? {
        memory[key]?.let { return it }
        val file = dir.resolve(fileName(key))
        return if (Files.isRegularFile(file)) Files.readString(file).also { memory[key] = it } else null
    }

    fun put(key: String, value: String) {
        memory[key] = value
        runCatching {
            Files.createDirectories(dir)
            Files.writeString(dir.resolve(fileName(key)), value)
        }
    }

    private fun fileName(key: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(32)
        return "$hash.txt"
    }
}
