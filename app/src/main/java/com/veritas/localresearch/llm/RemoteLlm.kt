package com.veritas.localresearch.llm

import com.veritas.localresearch.i18n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Sprachmodell fuer die Recherche: lokal ueber llama.cpp oder ueber einen Server. */
interface TextGenerator {
    /** Name fuer Anzeige und Wortlautgrenze (Modellgroesse im Namen). */
    val loadedModelName: String?

    /**
     * [gbnfGrammar]: erzwingt JSON (lokal per Grammatik, beim Server per JSON-Modus und Ausschneiden des Objekts).
     * [onToken] bekommt den Text in Stuecken, sobald er entsteht.
     */
    suspend fun generate(
        systemPrompt: String,
        userPrompt: String,
        gbnfGrammar: String? = null,
        temperature: Float = 0.05f,
        maxTokens: Int = 768,
        onToken: ((String) -> Unit)? = null
    ): String

    fun cancelGeneration()
}

/** Zugang zu einem OpenAI-kompatiblen Server (OpenAI, Ollama, LM Studio, llama.cpp-Server, vLLM, OpenRouter …). */
data class EndpointConfig(val baseUrl: String, val apiKey: String, val model: String) {
    val isComplete: Boolean get() = baseUrl.isNotBlank() && model.isNotBlank()

    /** ".../v1" oder die Wurzel des Servers; "chat/completions" haengt der Client an. */
    fun url(path: String): String {
        val raw = baseUrl.trim()
        val parsed = raw.toHttpUrlOrNull()
        if (parsed != null) {
            val basePart = raw.substringBefore('?').trimEnd('/').removeSuffix("/chat/completions")
            val queryPart = raw.substringAfter('?', "")
            return if (queryPart.isEmpty()) "$basePart/$path" else "$basePart/$path?$queryPart"
        }
        val base = raw.trimEnd('/').removeSuffix("/chat/completions")
        return "$base/$path"
    }
}

/**
 * Chat-Completions ueber HTTP mit Streaming (Server-Sent Events). Server unterscheiden sich in Kleinigkeiten:
 * lehnt einer den JSON-Modus, "max_tokens" oder die Temperatur ab, wiederholt der Client die Anfrage ohne bzw. mit
 * "max_completion_tokens" und merkt sich das. Denkbloecke (<think>…</think>) gehen weder in die Antwort noch in die
 * Live-Anzeige.
 */
class RemoteLlm(private val config: () -> EndpointConfig, baseClient: OkHttpClient) : TextGenerator {

    private val client = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val json = Json { ignoreUnknownKeys = true }

    private val capsLock = Any()
    @Volatile private var currentCall: Call? = null
    private val cancelRequested = AtomicBoolean(false)
    @Volatile private var noJsonMode = false
    @Volatile private var useCompletionTokens = false
    @Volatile private var noTemperature = false
    @Volatile private var noTemplateKwargs = false
    @Volatile private var lastTargetKey = ""

    override val loadedModelName: String? get() = config().model.takeIf { it.isNotBlank() }

    override fun cancelGeneration() {
        cancelRequested.set(true)
        currentCall?.cancel()
    }

    override suspend fun generate(
        systemPrompt: String,
        userPrompt: String,
        gbnfGrammar: String?,
        temperature: Float,
        maxTokens: Int,
        onToken: ((String) -> Unit)?
    ): String = withContext(Dispatchers.IO) {
        val cfg = config()
        if (!cfg.isComplete) error(tr("endpoint_incomplete"))
        val targetUrl = cfg.url("chat/completions")
        val httpUrl = targetUrl.toHttpUrlOrNull()
            ?: throw IOException("Invalid endpoint URL")
        require(httpUrl.scheme == "http" || httpUrl.scheme == "https") { "Unsupported URL scheme" }
        cancelRequested.set(false)
        val targetKey = "${cfg.baseUrl.trim()}|${cfg.model.trim()}"
        synchronized(capsLock) {
            if (targetKey != lastTargetKey) {
                lastTargetKey = targetKey
                noJsonMode = false
                useCompletionTokens = false
                noTemperature = false
                noTemplateKwargs = false
            }
        }
        val wantJson = gbnfGrammar != null
        val sys = if (wantJson) "$systemPrompt\n\nReply with one JSON object only, no other text. Use exactly the keys and " +
            "structure that this GBNF grammar describes:\n$gbnfGrammar" else systemPrompt
        var attempt = 0
        while (true) {
            coroutineContext.ensureActive()
            if (cancelRequested.get()) throw CancellationException("cancelled")
            attempt++
            val body = buildJsonObject {
                put("model", cfg.model)
                put("stream", true)
                put("messages", buildJsonArray {
                    add(buildJsonObject { put("role", "system"); put("content", sys) })
                    add(buildJsonObject { put("role", "user"); put("content", userPrompt) })
                })
                if (!noTemperature) put("temperature", temperature.toDouble())
                put(if (useCompletionTokens) "max_completion_tokens" else "max_tokens", (maxTokens * 2).coerceAtMost(16_000))
                if (wantJson && !noJsonMode) put("response_format", buildJsonObject { put("type", "json_object") })
                if (!noTemplateKwargs) put("chat_template_kwargs", buildJsonObject { put("enable_thinking", false) })
            }
            val cleanKey = cfg.apiKey.trim().replace(Regex("[\\r\\n]"), "")
            val req = Request.Builder()
                .url(httpUrl)
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .header("Accept", "text/event-stream")
                .apply { if (cleanKey.isNotBlank()) header("Authorization", "Bearer $cleanKey") }
                .build()
            val result = runCatching { stream(req, if (wantJson) null else onToken) }
            val err = result.exceptionOrNull()
            if (err is CancellationException) throw err
            if (err is HttpError && err.code in 400..422 && attempt <= 5) {
                val m = err.body.lowercase()
                val adjusted = synchronized(capsLock) {
                    when {
                        !noTemplateKwargs && ("chat_template_kwargs" in m || "unrecognized" in m || "extra_forbidden" in m || "unknown field" in m || "unknown parameter" in m) -> {
                            noTemplateKwargs = true; true
                        }
                        wantJson && !noJsonMode && ("response_format" in m || "json_object" in m || "json mode" in m) -> {
                            noJsonMode = true; true
                        }
                        !useCompletionTokens && "max_completion_tokens" in m -> {
                            useCompletionTokens = true; true
                        }
                        !noTemperature && "temperature" in m -> {
                            noTemperature = true; true
                        }
                        else -> false
                    }
                }
                if (adjusted) continue
            }
            if (err != null) {
                runCatching { android.util.Log.w("VeritasRemote", err.javaClass.simpleName + ": HTTP error") }
            }
            val text = result.getOrThrow()
            return@withContext if (wantJson) extractJson(text) else text.trim()
        }
        @Suppress("UNREACHABLE_CODE") ""
    }

    private class HttpError(val code: Int, val body: String) : IOException("HTTP $code: ${body.take(300)}")

    /** Liest die Antwort als Stream; sichtbarer Text ohne Denkblock geht an [onToken]. */
    private suspend fun stream(req: Request, onToken: ((String) -> Unit)?): String = suspendCancellableCoroutine { cont ->
        val call = client.newCall(req)
        currentCall = call
        if (cancelRequested.get()) {
            call.cancel()
        }
        cont.invokeOnCancellation {
            call.cancel()
            if (currentCall === call) currentCall = null
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (currentCall === call) currentCall = null
                if (cont.isActive) cont.resumeWithException(if (call.isCanceled()) CancellationException("cancelled") else e)
            }

            override fun onResponse(call: Call, response: Response) {
                val out = runCatching {
                    response.use { r ->
                        if (!r.isSuccessful) {
                            val errBody = r.body?.source()?.let { readBoundedUtf8(it, MAX_ERROR_BYTES) }.orEmpty()
                            throw HttpError(r.code, errBody)
                        }
                        val src = r.body?.source() ?: throw IOException("empty body")
                        val full = StringBuilder()
                        val filter = ThinkFilter()
                        val type = r.header("Content-Type").orEmpty()
                        if (!type.contains("event-stream")) {
                            val raw = readBoundedUtf8(src, MAX_RESPONSE_BYTES)
                            val o = json.parseToJsonElement(raw).jsonObject
                            o["error"]?.takeUnless { it is JsonNull }?.let { throw IOException(it.toString().take(300)) }
                            val c = (((o["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("message") as? JsonObject)
                                ?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
                            full.append(c)
                            filter.feed(c)?.let { onToken?.invoke(it) }
                        } else {
                            var totalChars = 0L
                            while (!src.exhausted()) {
                                if (call.isCanceled()) break
                                // Zeilen begrenzt lesen und alles mitzaehlen (auch Kommentare, Keepalives, Denktext):
                                // ein Server ohne Zeilenumbruch oder mit endlosem Strom fuellt sonst den Speicher
                                val line = try { src.readUtf8LineStrict(MAX_SSE_LINE_BYTES) } catch (_: java.io.EOFException) {
                                    if (src.buffer.size in 1..MAX_SSE_LINE_BYTES) src.readUtf8() else break
                                }
                                totalChars += line.length
                                if (totalChars > MAX_RESPONSE_BYTES * 4L) break
                                if (!line.startsWith("data:")) continue
                                val data = line.removePrefix("data:").trim()
                                if (data == "[DONE]") break
                                val o = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: continue
                                o["error"]?.takeUnless { it is JsonNull }?.let { throw IOException(it.toString().take(300)) }
                                val delta = ((o["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("delta") as? JsonObject ?: continue
                                val piece = (delta["content"] as? JsonPrimitive)?.contentOrNull ?: continue
                                if (full.length + piece.length > MAX_RESPONSE_BYTES) break
                                full.append(piece)
                                filter.feed(piece)?.let { onToken?.invoke(it) }
                            }
                        }
                        filter.flush()?.let { onToken?.invoke(it) }
                        stripThink(full.toString())
                    }
                }
                if (currentCall === call) currentCall = null
                if (!cont.isActive) return
                // Abgebrochen: weder Teiltext noch "Canceled"-Fehler zurueckgeben, sondern als Abbruch melden
                if (call.isCanceled() || cancelRequested.get()) { cont.resumeWithException(CancellationException("cancelled")); return }
                out.onSuccess { cont.resume(it) }.onFailure { cont.resumeWithException(it) }
            }
        })
    }

    /** Laesst Text innerhalb von <think>…</think> nicht durch (fuer die Live-Anzeige). */
    internal class ThinkFilter {
        private var inThink = false
        private val buf = StringBuilder()
        fun feed(piece: String): String? {
            buf.append(piece)
            val out = StringBuilder()
            while (true) {
                val s = buf.toString()
                if (inThink) {
                    val e = s.indexOf("</think>")
                    if (e < 0) { if (s.length > 16) buf.delete(0, s.length - 16); break }
                    buf.delete(0, e + 8); inThink = false
                } else {
                    val b = s.indexOf("<think>")
                    if (b < 0) {
                        val lt = s.lastIndexOf('<')
                        val keep = if (lt >= 0 && lt > s.length - 8 && "<think>".startsWith(s.substring(lt))) s.length - lt else 0
                        out.append(s, 0, s.length - keep); buf.delete(0, s.length - keep); break
                    }
                    out.append(s, 0, b); buf.delete(0, b + 7); inThink = true
                }
            }
            return out.toString().ifEmpty { null }
        }

        /** Gibt am Stream-Ende noch gepufferte Zeichen (z. B. ein echtes '<') frei. */
        fun flush(): String? {
            if (inThink || buf.isEmpty()) {
                buf.setLength(0)
                return null
            }
            val rest = buf.toString()
            buf.setLength(0)
            return rest.ifEmpty { null }
        }
    }

    /** Fragt die Modellliste des Servers ab (GET /models); prueft dabei Adresse und Schluessel. */
    suspend fun listModels(cfg: EndpointConfig): List<String> = withContext(Dispatchers.IO) {
        val httpUrl = cfg.url("models").toHttpUrlOrNull()
            ?: throw IOException("Invalid endpoint URL")
        require(httpUrl.scheme == "http" || httpUrl.scheme == "https") { "Unsupported URL scheme" }
        val cleanKey = cfg.apiKey.trim().replace(Regex("[\\r\\n]"), "")
        val req = Request.Builder().url(httpUrl)
            .apply { if (cleanKey.isNotBlank()) header("Authorization", "Bearer $cleanKey") }
            .build()
        val response = try {
            executeCancellable(req)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            coroutineContext.ensureActive()
            executeCancellable(req)
        }
        response.use { r ->
            val src = r.body?.source()
            val text = src?.let { readBoundedUtf8(it, MAX_RESPONSE_BYTES) }.orEmpty()
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}: ${text.take(200)}")
            val o = json.parseToJsonElement(text)
            val arr = (o as? JsonObject)?.get("data") as? JsonArray ?: (o as? JsonObject)?.get("models") as? JsonArray ?: (o as? JsonArray)
            arr.orEmpty().mapNotNull { e ->
                (e as? JsonObject)?.let { (it["id"] ?: it["name"] ?: it["model"])?.jsonPrimitive?.contentOrNull }
            }.distinct().sorted()
        }
    }

    private suspend fun executeCancellable(req: Request): Response = suspendCancellableCoroutine { cont ->
        val call = client.newCall(req)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(if (call.isCanceled()) CancellationException("cancelled") else e)
            }
            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response) else response.close()
            }
        })
    }

    companion object {
        private const val MAX_ERROR_BYTES = 64 * 1024
        private const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024
        private const val MAX_SSE_LINE_BYTES = 1024L * 1024L
        private val THINK = Regex("(?s)<think>.*?(?:</think>|$)")

        private fun readBoundedUtf8(src: BufferedSource, maxBytes: Int): String {
            src.request(maxBytes.toLong() + 1)
            val take = minOf(src.buffer.size, maxBytes.toLong())
            return src.buffer.clone().readUtf8(take)
        }

        /** Ohne Denkblock; endet er nur mit "</think>" (das Modell beginnt schon im Denkmodus), zaehlt der Text danach. */
        fun stripThink(s: String): String = THINK.replace(s, "").let { t ->
            if (t.contains("</think>")) t.substringAfterLast("</think>") else t
        }.trim()

        /** Das erste vollstaendige JSON-Objekt aus einer Antwort mit Codeblock, Vorrede oder Nachsatz. */
        fun extractJson(text: String): String {
            val t = stripThink(text).replace("```json", "```")
            val start = t.indexOf('{')
            if (start < 0) return t.trim()
            var depth = 0
            var inString = false
            var escape = false
            for (i in start until t.length) {
                val c = t[i]
                if (inString) {
                    if (escape) {
                        escape = false
                    } else if (c == '\\') {
                        escape = true
                    } else if (c == '"') {
                        inString = false
                    }
                } else {
                    when (c) {
                        '"' -> inString = true
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) return t.substring(start, i + 1)
                        }
                    }
                }
            }
            val b = t.lastIndexOf('}')
            return if (b > start) t.substring(start, b + 1) else t.trim()
        }
    }
}

/** Waehlt fuer jeden Aufruf das lokale Modell oder den Server, je nach Einstellung. */
class SwitchingGenerator(
    private val local: LlamaEngine,
    private val remote: RemoteLlm,
    private val useRemote: () -> Boolean
) : TextGenerator {
    private val active: TextGenerator get() = if (useRemote()) remote else local
    override val loadedModelName: String? get() = active.loadedModelName
    override suspend fun generate(systemPrompt: String, userPrompt: String, gbnfGrammar: String?, temperature: Float,
                                  maxTokens: Int, onToken: ((String) -> Unit)?): String =
        active.generate(systemPrompt, userPrompt, gbnfGrammar, temperature, maxTokens, onToken)
    override fun cancelGeneration() { local.cancelGeneration(); remote.cancelGeneration() }
}
