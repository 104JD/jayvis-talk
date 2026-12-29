package com.jayvis.talk.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import com.jayvis.talk.core.AudioPrompt
import com.jayvis.talk.core.GeminiModelInfo
import com.jayvis.talk.core.GeminiSupport
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class ChatTurn(
    val role: String, // "user" or "model"
    val text: String
)

sealed class GeminiResult {
    data class Success(
        val reply: String,
        val model: String = "",
        val httpCode: Int = 200
    ) : GeminiResult()

    data class Failure(
        val friendlyMessage: String,
        val detail: String = "",
        val httpCode: Int = 0,
        val model: String = ""
    ) : GeminiResult()
}

class GeminiClient(context: Context) {
    private val app = context.applicationContext
    private val cache = app.getSharedPreferences("jayvis_gemini_models", Context.MODE_PRIVATE)
    private data class Http(val code: Int, val body: String)
    private data class Discovery(val models: List<String> = emptyList(), val failure: GeminiResult.Failure? = null)

    private fun cachedModels(): List<String> =
        cache.getString("models", "").orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }

    private fun saveModels(models: List<String>) {
        cache.edit().putString("models", models.joinToString(",")).apply()
    }

    private fun connected(): Boolean? = try {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val n = cm.activeNetwork
        if (n == null) false
        else cm.getNetworkCapabilities(n)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: false
    } catch (_: Exception) {
        null
    }

    private val activeCalls = java.util.Collections.synchronizedSet(mutableSetOf<com.jayvis.talk.core.BoundedCall.Handle>())

    fun cancelActive() {
        val calls = synchronized(activeCalls) { activeCalls.toList().also { activeCalls.clear() } }
        calls.forEach { it.cancel() }
    }

    fun generateReply(
        apiKey: String,
        model: String,
        systemPrompt: String,
        history: List<ChatTurn>,
        userMessage: String,
        wav: ByteArray? = null,
        wakeCheck: Boolean = false,
        refreshModels: Boolean = false
    ): GeminiResult {
        var own: com.jayvis.talk.core.BoundedCall.Handle? = null
        return try {
            com.jayvis.talk.core.BoundedCall.run(
                timeoutMs = TIMEOUT_MS,
                onStart = { handle ->
                    own = handle
                    activeCalls.add(handle)
                },
                block = {
                    generateReplyInternal(apiKey, model, systemPrompt, history, userMessage, wav, wakeCheck, refreshModels)
                }
            )
        } catch (e: com.jayvis.talk.core.BoundedCall.DeadlineException) {
            GeminiResult.Failure(
                "Gemini took too long to answer. Please try again.",
                "Gemini timeout: no answer within 30 seconds"
            )
        } catch (e: com.jayvis.talk.core.BoundedCall.CancelledException) {
            GeminiResult.Failure("The Gemini request was cancelled.", "Gemini request cancelled")
        } catch (e: Exception) {
            val err = GeminiSupport.exception(e, connected(), GeminiSupport.cleanKey(apiKey))
            GeminiResult.Failure(err.spoken, err.detail)
        } finally {
            own?.let { activeCalls.remove(it) }
        }
    }

    private fun generateReplyInternal(
        apiKey: String,
        model: String,
        systemPrompt: String,
        history: List<ChatTurn>,
        userMessage: String,
        wav: ByteArray?,
        wakeCheck: Boolean,
        refreshModels: Boolean
    ): GeminiResult {
        val key = GeminiSupport.cleanKey(apiKey)
        if (key.isBlank()) {
            return GeminiResult.Failure(
                "Jaya, please paste your free Gemini key in Settings first so I can answer you.",
                "Missing API key"
            )
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return GeminiResult.Failure("Jayvis could not send the request.", "App error: Gemini request attempted on main thread")
        }
        try {
            val audio = wav?.let { GeminiSupport.normalizeWav(it) }
            var available = if (refreshModels) emptyList() else cachedModels()
            var refreshed = false
            if (available.isEmpty()) {
                val d = discover(key)
                if (d.failure != null) return d.failure
                available = d.models
                refreshed = true
            }
            val configured = model.trim().removePrefix("models/")
            val custom = configured.isNotEmpty() && configured != SecurePrefs.DEFAULT_MODEL
            var queue = (if (custom && configured in available)
                listOf(configured) + available.filter { it != configured }
            else available).toMutableList()

            val tried = mutableSetOf<String>()
            var last: GeminiResult = GeminiResult.Failure("No Gemini model was available.", "No model tried")
            while (tried.size < 4) {
                if (queue.isEmpty()) break
                val m = queue.removeAt(0)
                if (!tried.add(m)) continue
                var r = callModel(key, m, systemPrompt, history, userMessage, audio, wakeCheck, audio != null)

                // If a model rejects JSON output mode, retry and rely on the prompt to request JSON.
                if (audio != null && r is GeminiResult.Failure && r.httpCode == 400 &&
                    (r.detail.contains("mime", true) || r.detail.contains("response_format", true))
                ) {
                    r = callModel(key, m, systemPrompt, history, userMessage, audio, wakeCheck, false)
                }
                if (r is GeminiResult.Success) {
                    if (m != available.firstOrNull() && !(custom && m == configured)) {
                        saveModels(listOf(m) + available.filter { it != m })
                    }
                    return r
                }
                last = r
                val f = r as GeminiResult.Failure
                val retired = f.httpCode == 400 && (
                    f.detail.contains("no longer available", true) ||
                    f.detail.contains("model is not supported", true) ||
                    f.detail.contains("model not found", true))
                when {
                    f.httpCode == 404 || retired -> {
                        if (!refreshed) {
                            saveModels(emptyList())
                            val d = discover(key)
                            refreshed = true
                            if (d.failure != null) return d.failure
                            available = d.models
                        }
                        available = available.filter { it != m }
                        saveModels(available)
                        queue = available.filter { it !in tried }.toMutableList()
                    }
                    f.httpCode == 429 || f.httpCode in 500..599 -> {}
                    else -> return f
                }
            }
            return last
        } catch (e: IllegalArgumentException) {
            val detail = GeminiSupport.redact(e.message ?: "Invalid request", key).take(120)
            return GeminiResult.Failure("Jayvis could not prepare the audio or request for Gemini.", "App error: $detail")
        } catch (e: Exception) {
            val err = GeminiSupport.exception(e, connected(), key)
            return GeminiResult.Failure(err.spoken, err.detail)
        }
    }

    fun testText(apiKey: String, model: String): GeminiResult = generateReply(
        apiKey = apiKey,
        model = model,
        systemPrompt = "Reply with a short greeting.",
        history = emptyList(),
        userMessage = "Say hi",
        refreshModels = true
    )

    private fun discover(key: String): Discovery {
        val all = mutableListOf<GeminiModelInfo>()
        var page = ""
        try {
            for (i in 0 until 5) {
                var url = "$BASE/models?key=" + URLEncoder.encode(key, "UTF-8") + "&pageSize=1000"
                if (page.isNotEmpty()) url += "&pageToken=" + URLEncoder.encode(page, "UTF-8")
                val h = request(url, key, null)
                if (h.code !in 200..299) return Discovery(failure = httpFailure(h, key))
                val json = JSONObject(h.body)
                val arr = json.optJSONArray("models") ?: JSONArray()
                for (j in 0 until arr.length()) {
                    val o = arr.optJSONObject(j) ?: continue
                    val methods = o.optJSONArray("supportedGenerationMethods") ?: JSONArray()
                    all.add(GeminiModelInfo(
                        o.optString("name"),
                        (0 until methods.length()).map { methods.optString(it) }
                    ))
                }
                page = json.optString("nextPageToken", "")
                if (page.isBlank()) break
            }
            val ranked = GeminiSupport.rank(all)
            if (ranked.isEmpty()) {
                return Discovery(failure = GeminiResult.Failure(
                    "Your Gemini key has no available model that can understand audio.",
                    "HTTP 200: No compatible Gemini audio models listed"
                ))
            }
            saveModels(ranked)
            return Discovery(models = ranked)
        } catch (e: Exception) {
            val err = GeminiSupport.exception(e, connected(), key)
            return Discovery(failure = GeminiResult.Failure(err.spoken, err.detail))
        }
    }

    private fun httpFailure(h: Http, key: String, model: String = ""): GeminiResult.Failure {
        val message = try {
            val err = JSONObject(h.body).optJSONObject("error")
            err?.optString("message", "")?.takeIf { it.isNotBlank() } ?: h.body
        } catch (_: Exception) {
            h.body
        }
        val e = GeminiSupport.httpError(h.code, message, key)
        return GeminiResult.Failure(e.spoken, e.detail, h.code, model)
    }

    private fun callModel(
        key: String,
        model: String,
        systemPrompt: String,
        history: List<ChatTurn>,
        userMessage: String,
        wav: ByteArray?,
        wakeCheck: Boolean,
        jsonMode: Boolean
    ): GeminiResult {
        return try {
            val contents = JSONArray()
            for (turn in history.takeLast(18)) {
                contents.put(JSONObject().apply {
                    put("role", turn.role)
                    put("parts", JSONArray().put(JSONObject().put("text", turn.text)))
                })
            }
            val userParts = JSONArray().put(JSONObject().put("text", userMessage))
            if (wav != null) {
                userParts.put(JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "audio/wav")
                        .put("data", android.util.Base64.encodeToString(wav, android.util.Base64.NO_WRAP))
                ))
            }
            contents.put(JSONObject().apply {
                put("role", "user")
                put("parts", userParts)
            })

            val prompt = if (wav != null) listOfNotNull(
                systemPrompt,
                AudioPrompt.FORMAT,
                if (wakeCheck) AudioPrompt.WAKE else null
            ).joinToString("\n\n") else systemPrompt

            val body = JSONObject().apply {
                put("system_instruction", JSONObject().put(
                    "parts", JSONArray().put(JSONObject().put("text", prompt))
                ))
                put("contents", contents)
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.75)
                    put("maxOutputTokens", if (wav != null) 2048 else 1024)
                    if (jsonMode) put("responseMimeType", "application/json")
                })
            }

            val h = request("$BASE/models/$model:generateContent", key, body.toString())
            if (h.code !in 200..299) return httpFailure(h, key, model)

            val json = JSONObject(h.body)
            val candidate = json.optJSONArray("candidates")?.optJSONObject(0)
            val parts = candidate?.optJSONObject("content")?.optJSONArray("parts")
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
                val reason = candidate?.optString("finishReason", "").orEmpty()
                    .ifBlank { json.optJSONObject("promptFeedback")?.optString("blockReason", "").orEmpty() }
                    .ifBlank { "empty response" }
                GeminiResult.Failure(
                    "Gemini connected, but sent back an empty reply. Try saying that once more.",
                    "HTTP ${h.code}: " + GeminiSupport.redact(reason, key).take(120),
                    h.code,
                    model
                )
            } else {
                GeminiResult.Success(text, model, h.code)
            }
        } catch (e: Exception) {
            val err = GeminiSupport.exception(e, connected(), key)
            GeminiResult.Failure(err.spoken, err.detail, model = model)
        }
    }

    private fun request(url: String, key: String, body: String?): Http {
        com.jayvis.talk.core.BoundedCall.check()
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 25_000
            useCaches = false
            setRequestProperty("x-goog-api-key", key)
            setRequestProperty("Accept", "application/json")
        }
        try {
            com.jayvis.talk.core.BoundedCall.current()?.onCancel { conn.disconnect() }
            com.jayvis.talk.core.BoundedCall.check()
            if (body == null) {
                conn.requestMethod = "GET"
            } else {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val bytes = body.toByteArray(Charsets.UTF_8)
                                try {
                    conn.outputStream.use { it.write(bytes) }
                } catch (writeError: java.io.IOException) {
                    // The server may reject a request before reading the whole upload.
                    val code = try { conn.responseCode } catch (_: Exception) { -1 }
                    if (code < 400) throw writeError
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return Http(code, text)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val TIMEOUT_MS = 30_000L
        private const val BASE = "https://generativelanguage.googleapis.com/v1beta"

        fun clearCache(context: Context) {
            context.applicationContext.getSharedPreferences("jayvis_gemini_models", Context.MODE_PRIVATE)
                .edit().clear().apply()
        }
    }
}
