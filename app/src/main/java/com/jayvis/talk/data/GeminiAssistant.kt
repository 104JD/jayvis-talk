package com.jayvis.talk.data

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.TextPart
import com.jayvis.talk.core.AiReply
import com.jayvis.talk.core.AiTurn
import com.jayvis.talk.core.AssistantMode
import com.jayvis.talk.core.BoundedCall
import com.jayvis.talk.core.HybridRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArraySet

object GeminiAssistant {
    private const val COOLDOWN_MS = 60_000L
    private const val CLOUD_MODEL = "gemini-3.5-flash-lite"
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = CopyOnWriteArraySet<(AssistantMode) -> Unit>()

    @Volatile private var nanoReady = false
    @Volatile private var checked = false
    @Volatile private var nanoBlockedUntil = 0L
    @Volatile private var cloudBlockedUntil = 0L
    private var checking = false
    private var downloadJob: Job? = null
    private var app: Context? = null

    fun addListener(c: Context, l: (AssistantMode) -> Unit) {
        app = c.applicationContext
        listeners.add(l)
        l(mode(c))
    }
    fun removeListener(l: (AssistantMode) -> Unit) { listeners.remove(l) }

    private fun nanoUsable() = nanoReady && SystemClock.elapsedRealtime() >= nanoBlockedUntil
    private fun cloudUsable(c: Context) =
        CloudKeyStore.hasKey(c) && SystemClock.elapsedRealtime() >= cloudBlockedUntil

    fun mode(c: Context): AssistantMode = when {
        nanoUsable() -> AssistantMode.ON_DEVICE
        cloudUsable(c) -> AssistantMode.CLOUD
        else -> AssistantMode.OFFLINE
    }

    private fun publish() {
        val c = app ?: return
        main.post {
            val m = try { mode(c) } catch (_: Throwable) { AssistantMode.OFFLINE }
            listeners.forEach { it(m) }
        }
    }

    fun cloudChanged(c: Context) {
        app = c.applicationContext
        cloudBlockedUntil = 0L
        clearHistory()
        publish()
    }

    /** Refresh without blocking the UI. Downloads run separately and never hold up a command. */
    fun refresh(c: Context, foreground: Boolean = false) {
        app = c.applicationContext
        if (foreground && nanoBlockedUntil != 0L) {
            nanoBlockedUntil = 0L
        }
        synchronized(this) {
            if (checking) {
                publish()
                return
            }
            checking = true
        }
        scope.launch {
            try { checkNow() } finally {
                synchronized(this@GeminiAssistant) { checking = false }
                checked = true
                publish()
            }
        }
    }

    private fun checkNow() {
        if (Build.VERSION.SDK_INT < 26) {
            nanoReady = false
            return
        }
        try {
            val status = BoundedCall.run(3_000L) { runCancellable { NanoApi.status() } }
            nanoReady = status == FeatureStatus.AVAILABLE
            if (status == FeatureStatus.DOWNLOADABLE || status == FeatureStatus.DOWNLOADING) {
                startDownload(status == FeatureStatus.DOWNLOADABLE)
            }
        } catch (_: Throwable) {
            nanoReady = false
        }
    }

    @RequiresApi(26)
    @Synchronized
    private fun startDownload(downloadable: Boolean) {
        if (downloadJob?.isActive == true) return
        downloadJob = scope.launch {
            try {
                withTimeout(30 * 60_000L) {
                    if (downloadable) {
                        NanoApi.model().download().collect { s ->
                            if (s is DownloadStatus.DownloadFailed) throw s.e
                        }
                    }
                    var tries = 0
                    while (tries++ < 360) {
                        val status = BoundedCall.run(3_000L) { runCancellable { NanoApi.status() } }
                        nanoReady = status == FeatureStatus.AVAILABLE
                        publish()
                        if (status != FeatureStatus.DOWNLOADING) break
                        kotlinx.coroutines.delay(5_000L)
                    }
                }
            } catch (_: Throwable) {
                // Stay on the current fallback; the next refresh checks again.
            } finally {
                publish()
            }
        }
    }

    private val history = mutableListOf<AiTurn>()
    private var historyAt = 0L

    fun clearHistory() = synchronized(history) { history.clear() }

    @Volatile private var lastBackgroundRefresh = 0L

    fun available(c: Context): Boolean {
        app = c.applicationContext
        val now = SystemClock.elapsedRealtime()
        if (checked && !nanoReady && now - lastBackgroundRefresh > 60_000L) {
            lastBackgroundRefresh = now
            refresh(c)
        }
        if (!checked) {
            try {
                checkNow()
            } finally {
                checked = true
                publish()
            }
        }
        return mode(c) != AssistantMode.OFFLINE
    }

    fun generate(c: Context, text: String, cancelled: () -> Boolean, onStart: (BoundedCall.Handle) -> Unit = {}): AiReply? {
        app = c.applicationContext
        val previous = synchronized(history) {
            if (SystemClock.elapsedRealtime() - historyAt > 5 * 60_000L) history.clear()
            history.toList()
        }
        val input = HybridRouter.prompt(previous, text)
        val nano: (() -> String)? =
            if (Build.VERSION.SDK_INT >= 26 && nanoUsable()) ({ NanoApi.generate(input) }) else null
        val key = if (cloudUsable(c)) CloudKeyStore.load(c) else ""
        val cloud: (() -> String)? = if (key.isNotBlank()) ({ cloud(key, previous, text) }) else null

        val result = HybridRouter.reply(text, nano, cloud, onFailure = { failed ->
            var delay = COOLDOWN_MS
            if (failed == AssistantMode.ON_DEVICE) {
                if (Build.VERSION.SDK_INT >= 26) delay = maxOf(delay, NanoApi.consumeRetryDelay())
                nanoBlockedUntil = SystemClock.elapsedRealtime() + delay
            } else cloudBlockedUntil = SystemClock.elapsedRealtime() + delay
            publish()
            main.postDelayed({ publish() }, minOf(delay, 60 * 60_000L) + 100L)
        }, cancelled = cancelled, onStart = onStart)

        if (result != null && !cancelled()) {
            synchronized(history) {
                history.add(AiTurn(text, result.text))
                while (history.size > 2) history.removeAt(0)
                historyAt = SystemClock.elapsedRealtime()
            }
        }
        publish()
        return result
    }

    private fun cloud(key: String, previous: List<AiTurn>, text: String): String {
        val contents = JSONArray()
        fun turn(role: String, value: String) {
            contents.put(JSONObject().put("role", role)
                .put("parts", JSONArray().put(JSONObject().put("text", value))))
        }
        previous.forEach { turn("user", it.user); turn("model", it.reply) }
        turn("user", text)
        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts",
                JSONArray().put(JSONObject().put("text", HybridRouter.SYSTEM_PROMPT))))
            .put("contents", contents)
            .put("generationConfig", JSONObject().put("maxOutputTokens", 512))
            .toString().toByteArray(Charsets.UTF_8)

        val conn = URL("https://generativelanguage.googleapis.com/v1beta/models/$CLOUD_MODEL:generateContent")
            .openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = HybridRouter.TIMEOUT_MS.toInt()
            conn.readTimeout = HybridRouter.TIMEOUT_MS.toInt()
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(body.size)
            conn.setRequestProperty("x-goog-api-key", key)
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            BoundedCall.current()?.onCancel { conn.disconnect() }
            BoundedCall.check()
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) throw java.io.IOException("Cloud request failed")
            val raw = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > 256_000) throw java.io.IOException("Cloud response too large")
                }
                out.toString("UTF-8")
            }
            val parts = JSONObject(raw).optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts") ?: return ""
            val answer = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                if (!p.optBoolean("thought", false)) answer.append(p.optString("text", ""))
            }
            return answer.toString()
        } finally {
            conn.disconnect()
        }
    }

    internal fun <T> runCancellable(block: suspend () -> T): T = runBlocking {
        val job = coroutineContext[Job]
        BoundedCall.current()?.onCancel { job?.cancel() }
        block()
    }

    @RequiresApi(26)
    private object NanoApi {
        private var client: GenerativeModel? = null
        @Volatile private var retryDelay = 0L

        @Synchronized
        fun model(): GenerativeModel = client ?: Generation.getClient().also { client = it }

        suspend fun status(): Int = model().checkStatus()

        fun generate(input: String): String = try {
            runCancellable {
                val m = model()
                val request = GenerateContentRequest.Builder(
                    TextPart(HybridRouter.SYSTEM_PROMPT + "\n\n" + input)
                ).apply { maxOutputTokens = 200 }.build()
                m.generateContent(request).candidates.firstOrNull()?.text.orEmpty()
            }
        } catch (e: GenAiException) {
            try {
                val d = e.retryDelay
                if (d != null && !d.isNegative && !d.isZero) retryDelay = minOf(d.toMillis(), 60 * 60_000L)
            } catch (_: Throwable) {}
            throw e
        }

        fun consumeRetryDelay(): Long = retryDelay.also { retryDelay = 0L }
    }
}
