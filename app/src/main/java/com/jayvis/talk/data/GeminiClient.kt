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
        userMessage: String,
        wav: ByteArray? = null,
        wakeCheck: Boolean = false
    ): GeminiResult {
        if (apiKey.isBlank()) {
            return GeminiResult.Failure(
                friendlyMessage = "Jaya, please paste your free Gemini key in Settings first so I can answer you.",
                detail = "Missing API key"
            )
        }

        // Try the configured model first, then current flash models if it is missing/retired.
        val candidates = (listOf(model.trim().removePrefix("models/")) + SecurePrefs.MODEL_FALLBACKS)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        var last: GeminiResult = GeminiResult.Failure("Sorry Jaya, I couldn't reach Gemini.", "no model tried")
        for (m in candidates) {
            val r = callModel(apiKey, m, systemPrompt, history, userMessage, wav, wakeCheck)
            if (r is GeminiResult.Success) return r
            last = r
            val d = (r as GeminiResult.Failure).detail
            val modelProblem = d.startsWith("HTTP 404") ||
                (d.startsWith("HTTP 400") && (d.contains("model", ignoreCase = true) || d.contains("not found", ignoreCase = true)))
            if (!modelProblem) return r
        }
        return last
    }

    private fun callModel(
        apiKey: String,
        model: String,
        systemPrompt: String,
        history: List<ChatTurn>,
        userMessage: String,
        wav: ByteArray? = null,
        wakeCheck: Boolean = false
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
            val userParts = JSONArray().put(JSONObject().put("text", userMessage))
            if (wav != null) {
                userParts.put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", "audio/wav")
                            .put("data", android.util.Base64.encodeToString(wav, android.util.Base64.NO_WRAP))
                    )
                )
            }
            contents.put(
                JSONObject().apply {
                    put("role", "user")
                    put("parts", userParts)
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
                        JSONArray().put(JSONObject().put("text", if (wav != null) listOfNotNull(systemPrompt, com.jayvis.talk.core.AudioPrompt.FORMAT, if (wakeCheck) com.jayvis.talk.core.AudioPrompt.WAKE else null).joinToString(System.lineSeparator()) else systemPrompt))
                    )
                )
                put("contents", contents)
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("temperature", 0.75)
                        if (wav != null) {
                            put("maxOutputTokens", 2048)
                            put("responseMimeType", "application/json")
                        } else {
                            put("maxOutputTokens", if (isStoryRequest) 800 else 320)
                        }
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
            val parts = candidates
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
            val sb = StringBuilder()
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (part.optBoolean("thought", false)) continue
                    val t = part.optString("text", "")
                    if (t.isNotEmpty()) sb.append(t)
                }
            }
            val text = sb.toString().trim()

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
                friendlyMessage = "Sorry Jaya, I couldn't reach the internet. Please check your connection and say that again.",
                detail = "Network: " + (e.message ?: e.javaClass.simpleName)
            )
        } finally {
            conn?.disconnect()
        }
    }
}
