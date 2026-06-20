package com.headout.ghostrun.llm

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Minimal text-completion adapter. The default impl is [OllamaCloudClient] (Ollama Cloud API);
 * [GeminiClient] is a drop-in alternative behind the same interface. Selected by env `GHOSTRUN_LLM`.
 */
interface LlmClient {
    val name: String

    /** Send [prompt] and return the model's text. Throws on transport/HTTP errors. */
    fun complete(prompt: String): String

    companion object {
        const val PROVIDER_ENV = "GHOSTRUN_LLM"

        /** Build the configured client, or null if its key isn't set (callers fall back to facts). */
        fun fromEnvOrNull(): LlmClient? = when (System.getenv(PROVIDER_ENV)?.lowercase()) {
            "gemini" -> System.getenv(GeminiClient.API_KEY_ENV)?.let { GeminiClient(it) }
            else -> System.getenv(OllamaCloudClient.API_KEY_ENV)?.let { OllamaCloudClient(apiKey = it) }
        }

        internal val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        internal val http: HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build()
    }
}

/**
 * Ollama Cloud client. `POST {baseUrl}/api/chat` with a Bearer key; returns `message.content`.
 * Key via `GHOSTRUN_OLLAMA_API_KEY`, endpoint via `GHOSTRUN_OLLAMA_URL`, model via
 * `GHOSTRUN_OLLAMA_MODEL` (default `gpt-oss:120b`).
 */
class OllamaCloudClient(
    private val apiKey: String = System.getenv(API_KEY_ENV) ?: error("$API_KEY_ENV not set"),
    baseUrl: String = System.getenv(URL_ENV) ?: "https://ollama.com",
    private val model: String = System.getenv(MODEL_ENV) ?: "gpt-oss:120b",
    private val requestTimeout: Duration = Duration.ofSeconds(120),
) : LlmClient {

    private val baseUrl = baseUrl.trimEnd('/')
    override val name get() = "ollama:$model"

    override fun complete(prompt: String): String {
        val payload = LlmClient.json.encodeToString(
            ChatRequest.serializer(),
            ChatRequest(model = model, messages = listOf(ChatMessage("user", prompt)), stream = false),
        )
        val request = HttpRequest.newBuilder()
            .uri(URI.create("$baseUrl/api/chat"))
            .timeout(requestTimeout)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload))
            .build()

        val response = LlmClient.http.send(request, HttpResponse.BodyHandlers.ofString())
        require(response.statusCode() in 200..299) {
            "Ollama API ${response.statusCode()}: ${response.body().take(300)}"
        }
        return LlmClient.json.decodeFromString(ChatResponse.serializer(), response.body()).message.content
    }

    @Serializable
    private data class ChatRequest(val model: String, val messages: List<ChatMessage>, val stream: Boolean = false)

    @Serializable
    private data class ChatMessage(val role: String, val content: String)

    @Serializable
    private data class ChatResponse(val message: ChatMessage)

    companion object {
        const val API_KEY_ENV = "GHOSTRUN_OLLAMA_API_KEY"
        const val URL_ENV = "GHOSTRUN_OLLAMA_URL"
        const val MODEL_ENV = "GHOSTRUN_OLLAMA_MODEL"
    }
}

/**
 * Google Gemini free-tier alternative (`generativelanguage.googleapis.com`). Same interface, behind
 * `GHOSTRUN_LLM=gemini`. Provided for parity; the demo defaults to Ollama.
 */
class GeminiClient(
    private val apiKey: String = System.getenv(API_KEY_ENV) ?: error("$API_KEY_ENV not set"),
    private val model: String = System.getenv(MODEL_ENV) ?: "gemini-2.0-flash",
    private val requestTimeout: Duration = Duration.ofSeconds(120),
) : LlmClient {

    override val name get() = "gemini:$model"

    override fun complete(prompt: String): String {
        val payload = LlmClient.json.encodeToString(
            GenerateRequest.serializer(),
            GenerateRequest(listOf(Content(listOf(Part(prompt))))),
        )
        val request = HttpRequest.newBuilder()
            .uri(URI.create("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"))
            .timeout(requestTimeout)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload))
            .build()

        val response = LlmClient.http.send(request, HttpResponse.BodyHandlers.ofString())
        require(response.statusCode() in 200..299) {
            "Gemini API ${response.statusCode()}: ${response.body().take(300)}"
        }
        return LlmClient.json.decodeFromString(GenerateResponse.serializer(), response.body())
            .candidates.firstOrNull()?.content?.parts?.firstOrNull()?.text
            ?: error("Gemini returned no candidates")
    }

    @Serializable private data class GenerateRequest(val contents: List<Content>)
    @Serializable private data class Content(val parts: List<Part>)
    @Serializable private data class Part(val text: String)
    @Serializable private data class GenerateResponse(val candidates: List<Candidate> = emptyList())
    @Serializable private data class Candidate(@SerialName("content") val content: Content? = null)

    companion object {
        const val API_KEY_ENV = "GHOSTRUN_GEMINI_API_KEY"
        const val MODEL_ENV = "GHOSTRUN_GEMINI_MODEL"
    }
}
