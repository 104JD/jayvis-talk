package com.jayvis.talk.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class ChatTurn(
    val role: String, // "user" or "model"
    val text: String
)

sealed class GeminiResult {
    data class Success(val reply: String) : GeminiResult()
    data class Failure(val friendlyMessage: String, val detail: String = "") : GeminiResult()
}

class GeminiClient {
    fun generateReply(
        apiKey: String,
        model: String,
        systemPrompt: String,
        history: List<ChatTurn>,
        userMessage: String
    ): GeminiResult {
        if (apiKey.isBlank()) {
            return GeminiResult.Failure(
                friendlyMessage = "Jaya, please paste your free Gemini key in Settings first so I can answer you.",
                detail = "Missing API key"
            )
        }

        val primary = callModel(apiKey, model, systemPrompt, history, userMessage)
        if (primary is GeminiResult.Failure && primary.detail.contains("404") && model != SecurePrefs.FALLBACK_MODEL) {
            return callModel(apiKey, SecurePrefs.FALLBACK_MODEL, systemPrompt, history, userMessage)
        }
        return primary
    }

    private fun callModel(
        apiKey: String,
        model: String,
        systemPrompt: String,
        history: List<ChatTurn>,
        userMessage: String
    ): GeminiResult {
        var conn: HttpURLConnection? = null
        return try {
            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 25_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }

            val contents = JSONArray()
            for (turn in history.takeLast(18)) {
                contents.put(
                    JSONObject().apply {
                        put("role", turn.role)
                        put("parts", JSONArray().put(JSONObject().put("text", turn.text)))
                    }
                )
            }
            contents.put(
                JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", userMessage)))
                }
            )

            val isStoryRequest = userMessage.contains("story", ignoreCase = true) ||
                userMessage.contains("kahani", ignoreCase = true) ||
                userMessage.contains("कहानी", ignoreCase = true)

            val body = JSONObject().apply {
                put(
                    "system_instruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", systemPrompt))
                    )
                )
                put("contents", contents)
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("temperature", 0.75)
                        put("maxOutputTokens", if (isStoryRequest) 800 else 320)
                    }
                )
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(body.toString())
                writer.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val responseText = if (stream != null) {
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            } else ""

            if (code !in 200..299) {
                val friendly = when (code) {
                    400, 401, 403 -> "Jaya, your Gemini API key looks invalid or restricted. Please check it in Settings."
                    429 -> "I hit the free-tier pace limit for a moment, Jaya. Ask me again in a few seconds."
                    else -> "I could not reach Gemini right now, Jaya. Please check your internet connection."
                }
                return GeminiResult.Failure(friendly, "HTTP $code: ${responseText.take(200)}")
            }

            val json = JSONObject(responseText)
            val candidates = json.optJSONArray("candidates")
            val text = candidates
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text", "")
                ?.trim()
                .orEmpty()

            if (text.isEmpty()) {
                GeminiResult.Failure(
                    friendlyMessage = "I heard you, Jaya, but I did not get a clear reply back. Try saying that once more.",
                    detail = "Empty candidate text"
                )
            } else {
                GeminiResult.Success(text)
            }
        } catch (e: Exception) {
            GeminiResult.Failure(
                friendlyMessage = "I am having trouble connecting right now, Jaya. Let us try again in a moment.",
                detail = e.message ?: e.javaClass.simpleName
            )
        } finally {
            conn?.disconnect()
        }
    }
}
