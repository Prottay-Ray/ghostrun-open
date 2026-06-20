package com.headout.ghostrun.plugin.data

import com.headout.ghostrun.llm.GeminiClient
import com.headout.ghostrun.llm.LlmClient
import com.headout.ghostrun.llm.OllamaCloudClient
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

/**
 * Runtime config for the plugin. A GUI IDE launched from Finder inherits no shell env, so we resolve
 * keys from the environment first, then from a local `~/.ghostrun/config.properties` (never in git —
 * it lives in the user's home, like an rc file). Lets Mongo + the LLM work in the installed IDE.
 */
object PluginConfig {

    private val homeConfig: Properties by lazy {
        Properties().apply {
            val file = Path.of(System.getProperty("user.home"), ".ghostrun", "config.properties")
            if (Files.isRegularFile(file)) Files.newInputStream(file).use { load(it) }
        }
    }

    fun get(key: String): String? =
        System.getenv(key)?.takeIf { it.isNotBlank() } ?: homeConfig.getProperty(key)?.takeIf { it.isNotBlank() }

    /** Build the configured LLM client, or null (callers fall back to a factual summary). */
    fun llmOrNull(): LlmClient? = when (get("GHOSTRUN_LLM")?.lowercase()) {
        "gemini" -> get(GeminiClient.API_KEY_ENV)?.let { GeminiClient(it) }
        else -> get(OllamaCloudClient.API_KEY_ENV)?.let { key ->
            OllamaCloudClient(
                apiKey = key,
                baseUrl = get(OllamaCloudClient.URL_ENV) ?: "https://ollama.com",
                model = get(OllamaCloudClient.MODEL_ENV) ?: "gpt-oss:120b",
            )
        }
    }
}
