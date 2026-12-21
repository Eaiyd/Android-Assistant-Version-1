package com.pika.agent

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class ChatCompletionResult(
    val content: String,
    val toolCallsJson: String? = null,
    val usedSlotIndex: Int,
    val usedModel: String
)

class ApiClient(private val storage: PikaStorage) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val wavMediaType = "audio/wav".toMediaType()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
        .retryOnConnectionFailure(true)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private fun normalizeBaseUrl(raw: String): String =
        raw.trim().trimEnd('/')

    suspend fun fetchModels(baseUrl: String, apiKey: String): Result<List<String>> =
        withContext(Dispatchers.IO) {
            val cleanBase = normalizeBaseUrl(baseUrl)
            if (cleanBase.isEmpty() || apiKey.isBlank()) {
                return@withContext Result.failure(IllegalArgumentException("Base URL and API key are required."))
            }
            val url = "$cleanBase/models"
            val request = Request.Builder()
                .url(url)
                .get()
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .header("Accept", "application/json")
                .build()
            try {
                httpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            IOException("HTTP ${response.code}: ${body.take(200)}")
                        )
                    }
                    val root = json.parseToJsonElement(body).jsonObject
                    val data = root["data"]?.jsonArray ?: JsonArray(emptyList())
                    val models = data.mapNotNull { elem ->
                        elem.jsonObject["id"]?.jsonPrimitive?.contentOrNull
                    }.sorted()
                    if (models.isEmpty()) {
                        Result.failure(IOException("No models returned by endpoint."))
                    } else {
                        Result.success(models)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "fetchModels failed", e)
                Result.failure(e)
            }
        }

    suspend fun testConnection(baseUrl: String, apiKey: String, model: String): Result<String> =
        withContext(Dispatchers.IO) {
            val cleanBase = normalizeBaseUrl(baseUrl)
            if (cleanBase.isEmpty() || apiKey.isBlank() || model.isBlank()) {
                return@withContext Result.failure(IllegalArgumentException("Base URL, API key, and model are required."))
            }
            val payload = buildJsonObject {
                put("model", model.trim())
                put("max_tokens", 16)
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", "Reply with OK only.")
                    })
                })
            }.toString()

            val request = Request.Builder()
                .url("$cleanBase/chat/completions")
                .post(payload.toRequestBody(jsonMediaType))
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .header("Content-Type", "application/json")
                .build()

            try {
                httpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            IOException("HTTP ${response.code}: ${body.take(200)}")
                        )
                    }
                    val root = json.parseToJsonElement(body).jsonObject
                    val reply = root["choices"]?.jsonArray?.firstOrNull()
                        ?.jsonObject?.get("message")?.jsonObject?.get("content")
                        ?.jsonPrimitive?.contentOrNull.orEmpty()
                    Result.success(reply.ifBlank { "Connected" })
                }
            } catch (e: Exception) {
                Log.e(TAG, "testConnection failed", e)
                Result.failure(e)
            }
        }

    suspend fun testWhisperConnection(baseUrl: String, apiKey: String, model: String): Result<String> =
        withContext(Dispatchers.IO) {
            val modelsRes = fetchModels(baseUrl, apiKey)
            if (modelsRes.isFailure) {
                return@withContext Result.failure(modelsRes.exceptionOrNull() ?: IOException("Whisper check failed"))
            }
            val list = modelsRes.getOrThrow()
            val target = model.trim()
            if (list.any { it.equals(target, ignoreCase = true) }) {
                Result.success("Whisper OK ($target ready)")
            } else {
                Result.success("Key OK (${list.size} models found; verify '$target')")
            }
        }

    suspend fun transcribeAudio(audioFile: File, languageHint: String? = null): Result<String> =
        withContext(Dispatchers.IO) {
            if (!storage.isWhisperReady()) {
                return@withContext Result.failure(IllegalStateException("Whisper STT not configured."))
            }
            if (!audioFile.exists() || audioFile.length() < 1024L) {
                return@withContext Result.failure(IllegalArgumentException("Audio clip too short."))
            }
            val cleanBase = normalizeBaseUrl(storage.whisperBaseUrl)
            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    audioFile.name,
                    audioFile.asRequestBody(wavMediaType)
                )
                .addFormDataPart("model", storage.whisperModel.trim())
                .addFormDataPart("response_format", "json")
                .apply {
                    if (!languageHint.isNullOrBlank() && languageHint != "auto") {
                        addFormDataPart("language", languageHint.trim())
                    }
                }
                .build()

            val request = Request.Builder()
                .url("$cleanBase/audio/transcriptions")
                .post(multipart)
                .header("Authorization", "Bearer ${storage.whisperApiKey.trim()}")
                .build()

            try {
                httpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            IOException("Whisper HTTP ${response.code}: ${body.take(200)}")
                        )
                    }
                    val root = json.parseToJsonElement(body).jsonObject
                    val text = root["text"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    if (text.isEmpty()) {
                        Result.failure(IOException("Whisper returned empty text."))
                    } else {
                        Log.d(TAG, "Whisper transcribed (${audioFile.length()} bytes): $text")
                        Result.success(text)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "transcribeAudio failed", e)
                Result.failure(e)
            }
        }

    suspend fun chatComplete(
        systemPrompt: String,
        userPrompt: String,
        imageBase64: String? = null,
        toolsJson: JsonArray? = null,
        forceJsonOutput: Boolean = true,
        maxTokens: Int = 220
    ): Result<ChatCompletionResult> = withContext(Dispatchers.IO) {
        if (!storage.canSpendApiCall()) {
            return@withContext Result.failure(
                IllegalStateException("Daily API budget cap reached (${storage.dailyBudgetCap}).")
            )
        }

        val candidates = storage.getAllApiSlots().filter {
            it.enabled && it.baseUrl.isNotBlank() && it.apiKey.isNotBlank() && it.model.isNotBlank()
        }
        if (candidates.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException("No configured API slot. Add one in API tab.")
            )
        }

        var lastError: Throwable = IOException("All API slots failed.")
        for (slot in candidates) {
            val result = executeSlotCompletion(
                slot = slot,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                imageBase64 = imageBase64,
                toolsJson = toolsJson,
                forceJsonOutput = forceJsonOutput,
                maxTokens = maxTokens
            )
            if (result.isSuccess) {
                storage.incrementDailyApiUsage()
                return@withContext result
            }
            val err = result.exceptionOrNull()
            lastError = err ?: lastError
            val msg = err?.message.orEmpty()
            val shouldFailover = msg.contains("HTTP 429") ||
                msg.contains("HTTP 401") ||
                msg.contains("HTTP 403") ||
                msg.contains("HTTP 5") ||
                err is IOException
            Log.d(TAG, "Slot ${slot.index + 1} failed (failover=$shouldFailover): $msg")
            if (!shouldFailover) {
                return@withContext Result.failure(lastError)
            }
        }
        Result.failure(lastError)
    }

    private fun executeSlotCompletion(
        slot: ApiSlot,
        systemPrompt: String,
        userPrompt: String,
        imageBase64: String?,
        toolsJson: JsonArray?,
        forceJsonOutput: Boolean,
        maxTokens: Int
    ): Result<ChatCompletionResult> {
        val cleanBase = normalizeBaseUrl(slot.baseUrl)
        val userContentElement = if (imageBase64.isNullOrBlank()) {
            buildJsonObject {
                put("role", "user")
                put("content", userPrompt)
            }
        } else {
            buildJsonObject {
                put("role", "user")
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", userPrompt)
                    })
                    add(buildJsonObject {
                        put("type", "image_url")
                        put("image_url", buildJsonObject {
                            put("url", "data:image/jpeg;base64,$imageBase64")
                        })
                    })
                })
            }
        }

        val payload = buildJsonObject {
            put("model", slot.model)
            put("temperature", if (maxTokens > 300) 0.35 else 0.1)
            put("max_tokens", maxTokens.coerceIn(64, 1024))
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                })
                add(userContentElement)
            })
            if (forceJsonOutput && toolsJson == null) {
                put("response_format", buildJsonObject { put("type", "json_object") })
            }
            if (toolsJson != null && toolsJson.isNotEmpty()) {
                put("tools", toolsJson)
            }
        }.toString()

        val request = Request.Builder()
            .url("$cleanBase/chat/completions")
            .post(payload.toRequestBody(jsonMediaType))
            .header("Authorization", "Bearer ${slot.apiKey}")
            .header("Content-Type", "application/json")
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return Result.failure(IOException("HTTP ${response.code}: ${body.take(240)}"))
                }
                val root = json.parseToJsonElement(body).jsonObject
                val message: JsonObject? = root["choices"]?.jsonArray?.firstOrNull()
                    ?.jsonObject?.get("message")?.jsonObject
                val content = message?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
                val toolCalls = message?.get("tool_calls")?.toString()
                Result.success(
                    ChatCompletionResult(
                        content = content,
                        toolCallsJson = toolCalls,
                        usedSlotIndex = slot.index,
                        usedModel = slot.model
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        private const val TAG = "ApiClient"
    }
}
