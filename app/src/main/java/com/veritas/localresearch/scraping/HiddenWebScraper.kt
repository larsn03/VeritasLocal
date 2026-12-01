package com.veritas.localresearch.scraping

import android.content.Context
import android.net.Uri
import com.veritas.localresearch.docs.DocumentParser
import com.veritas.localresearch.domain.ScrapedDocument
import com.veritas.localresearch.domain.SearchResultItem
import com.veritas.localresearch.domain.SourceType
import com.veritas.localresearch.domain.SourceMeta
import com.veritas.localresearch.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** Ergebnis eines Browser-Abrufs: [result] wie bei loadAndEval, [blocked] wenn die Hauptseite mit 403/429/503 antwortete. */
data class BrowserLoad(val result: String?, val blocked: Boolean)

/** Renderer, der eine Sperre der Seite von Zeitueberschreitung und Netzfehler unterscheidet (je Aufruf, ohne geteilten Zustand). */
interface BlockAwareJsPageRenderer : JsPageRenderer {
    suspend fun loadAndEvalOutcome(url: String, jsScript: String, timeoutMs: Long): BrowserLoad
}

class HiddenWebScraper(
    private val context: Context,
    private val robotsChecker: RobotsTxtChecker,
    private val settings: SettingsStore,
    private val baseClient: OkHttpClient? = null
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val isDestroyed = AtomicBoolean(false)
    // JavaScript-Ausweichweg fuer Seiten ohne Text im HTML (Android: WebView, Desktop: keiner)
    private val jsRenderer: JsPageRenderer? by lazy { createJsPageRenderer(context, USER_AGENT) }

    // Herkunft (Schema, Host, Port) des eigenen SearXNG: nur der SearXNG-Client darf sie erreichen
    private fun searxngOrigin(): String? = SsrfGuard.originOf(settings.current.searxngUrl)

    /**
     * Client mit SSRF-Schutz bei jeder Aufloesung und jedem Redirect-Hop (Network-Interceptor; der Application-
     * Interceptor prueft die erste Adresse schon vor dem Verbindungsaufbau).
     */
    private fun guardedClient(allowedOrigin: () -> String?): OkHttpClient {
        val guard = SsrfGuard.safeRedirectInterceptor(allowedOrigin)
        return (baseClient?.newBuilder() ?: OkHttpClient.Builder())
            .connectTimeout(4500, TimeUnit.MILLISECONDS)
            .readTimeout(5500, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .dns(SsrfGuard.safeDns(allowedOrigin))
            .addInterceptor(guard)
            .addNetworkInterceptor(guard)
            .build()
    }

    // Fremde Seiten, PDFs, Dateien: ohne Ausnahme nur oeffentliche Adressen (auch nicht das lokale SearXNG)
    private val httpClient: OkHttpClient = guardedClient { null }

    // Nur fuer Anfragen an SearXNG selbst; Redirects auf andere Ports oder Hosts im Heimnetz bleiben gesperrt
    private val searxngClient: OkHttpClient = guardedClient(::searxngOrigin)

    // PDFs sind groesser: laengere Lesezeit pro Block
    private val pdfClient: OkHttpClient = httpClient.newBuilder()
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    private val pdfExtractor = PdfTextExtractor(context)

    @Serializable
    private data class JsArticleResult(val title: String = "", val text: String = "")

    private val skipPageExtensions = setOf(
        ".zip", ".tar", ".gz", ".rar", ".7z", ".exe", ".dmg", ".apk",
        ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".mp4", ".mp3", ".wav",
        ".doc", ".xls", ".ppt"
    )

    private val governor = SearchEngineGovernor(settings.enginePrefs)
    private val rotation = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * Fragt die eingeschalteten Suchmaschinen reihum, jeweils im Rahmen ihres Budgets. Reicht eine nicht fuer
     * [maxResults] Treffer, kommt die naechste dazu (hoechstens zwei pro Anfrage). Pausierende werden uebersprungen.
     */
    suspend fun searchWeb(
        query: String,
        maxResults: Int = 6,
        lang: com.veritas.localresearch.domain.LanguageDetector.Language? = null
    ): List<SearchResultItem> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        val cfg = settings.current
        val engines = cfg.engines().filter { it.inWebRotation }
        if (engines.isEmpty()) return emptyList()
        val start = rotation.getAndIncrement().mod(engines.size)
        val ordered = engines.drop(start) + engines.take(start)

        val merged = ArrayList<SearchResultItem>()
        var answered = 0
        for (engine in ordered) {
            if (merged.size >= maxResults || answered >= 2) break
            var wait = governor.tryAcquire(engine) ?: continue
            // Kurz warten, wenn das Budget gleich wieder frei ist; sonst die naechste Suchmaschine nehmen
            if (wait > 0L) {
                if (wait > 12_000L) continue
                delay(wait)
                wait = governor.tryAcquire(engine) ?: continue
                if (wait > 0L) continue
            }
            val url = engine.buildUrl(trimmed, cfg.searxngUrl, lang) ?: continue
            val browser = jsRenderer.takeIf { engine.isHtml && governor.viaBrowser(engine) }
            val res = (if (browser != null) {
                // Nach einem selbst geloesten Test: eingebauter Browser mit dessen Cookies; sperrt die Seite, ist wieder ein Test faellig
                browserHtml(browser, engine, url, 12_000L)
            } else {
                fetchRaw(
                    url,
                    if (engine == SearchEngine.MARGINALIA || engine == SearchEngine.SEARXNG) "application/json" else null,
                    if (engine == SearchEngine.SEARXNG) searxngClient else httpClient
                )
            }) ?: continue
            val found = if (res.first in 200..299) runCatching { engine.parse(res.second, url, maxResults) }.getOrDefault(emptyList()) else emptyList()
            if (SearchEngine.looksDegraded(trimmed, found)) {
                // Treffer passen nur zum ersten Wort: verwerfen und pausieren, ohne Hinweis (kein Test zum Loesen)
                android.util.Log.i("VeritasSearch", "${engine.id} ${res.first} verwaessert")
                governor.reportChallenge(engine)
                continue
            }
            android.util.Log.i("VeritasSearch", "${engine.id} ${res.first} ${found.size}")
            if (found.isEmpty() && SearchEngine.isChallenge(res.first, res.second)) {
                challenge(engine, url)
                continue
            }
            if (found.isNotEmpty()) {
                governor.reportSuccess(engine)
                answered++
                for (r in found) if (merged.none { it.url == r.url }) merged.add(r)
            }
        }
        return merged.take(maxResults)
    }

    /**
     * Google Scholar fuer Fachliteratur, im selben Rahmen wie die Websuche: eigenes Budget, Pause bei Sperre oder
     * Pruefseite, danach Hinweis zum selbst Loesen (Android) und 24 Stunden Suche ueber den eingebauten Browser.
     * [pageUrl] statt [query]: eine Scholar-Seite wie "Zitiert von" lesen (nur Adressen von scholar.google.com).
     */
    suspend fun searchScholar(
        query: String,
        maxResults: Int = 6,
        lang: com.veritas.localresearch.domain.LanguageDetector.Language? = null,
        pageUrl: String? = null
    ): List<SearchEngine.Companion.ScholarHit> {
        val engine = SearchEngine.SCHOLAR
        if (engine.id !in settings.current.enabledEngines) return emptyList()
        val url = pageUrl?.takeIf { it.startsWith("https://scholar.google.com/scholar?") }
            ?: engine.buildUrl(query.trim().ifBlank { return emptyList() }, "", lang) ?: return emptyList()
        var wait = governor.tryAcquire(engine) ?: return emptyList()
        if (wait > 0L) {
            if (wait > 25_000L) return emptyList()
            delay(wait)
            wait = governor.tryAcquire(engine) ?: return emptyList()
            if (wait > 0L) return emptyList()
        }
        val browser = jsRenderer.takeIf { governor.viaBrowser(engine) }
        val res = (if (browser != null) browserHtml(browser, engine, url, 15_000L) else fetchRaw(url, null)) ?: return emptyList()
        val hits = if (res.first in 200..299) runCatching { SearchEngine.parseScholar(res.second, url, maxResults) }.getOrDefault(emptyList()) else emptyList()
        android.util.Log.i("VeritasSearch", "scholar ${res.first} ${hits.size}")
        if (hits.isEmpty() && SearchEngine.isChallenge(res.first, res.second)) {
            challenge(engine, url)
            return emptyList()
        }
        if (hits.isNotEmpty()) governor.reportSuccess(engine)
        return hits
    }

    fun engineCooldownUntil(engine: SearchEngine): Long = governor.cooldownUntil(engine)
    fun clearEngineCooldown(engine: SearchEngine) {
        governor.clearCooldown(engine)
        _challenged.update { it - engine }
    }

    // Suchmaschinen, die gerade einen Menschen sehen wollen, und die Seite, auf der sie es verlangt haben
    private val _challenged = MutableStateFlow<Set<SearchEngine>>(emptySet())
    val challenged: StateFlow<Set<SearchEngine>> = _challenged
    private val challengeUrls = java.util.concurrent.ConcurrentHashMap<SearchEngine, String>()

    private fun challenge(engine: SearchEngine, url: String) {
        governor.reportChallenge(engine)
        challengeUrls[engine] = url
        if (engine.isHtml) _challenged.update { it + engine }
    }

    /** Nur mit eingebautem Browser (Android) kann der Nutzer einen Test selbst loesen. */
    val canSolveCaptcha: Boolean get() = jsRenderer != null
    val browserUserAgent: String get() = USER_AGENT

    /** Seite fuer den Test: dort, wo er verlangt wurde, sonst eine einfache Suche. */
    fun captchaUrl(engine: SearchEngine): String =
        challengeUrls[engine] ?: engine.buildUrl("weather", settings.current.searxngUrl).orEmpty()

    fun captchaSolved(engine: SearchEngine) {
        governor.markSolved(engine)
        challengeUrls.remove(engine)
        _challenged.update { it - engine }
    }

    /**
     * Suchseite ueber den eingebauten Browser als (200, HTML). Ohne Antwort gilt nur eine Sperre der Hauptseite
     * (HTTP 403/429/503) als Test; Zeitueberschreitung oder Netzfehler kosten nur diesen Versuch, keine Pause.
     */
    private suspend fun browserHtml(browser: JsPageRenderer, engine: SearchEngine, url: String, timeoutMs: Long): Pair<Int, String>? {
        val load = if (browser is BlockAwareJsPageRenderer) {
            browser.loadAndEvalOutcome(url, OUTER_HTML_SCRIPT, timeoutMs)
        } else {
            // Renderer ohne Unterscheidung: wie bisher jede ausbleibende Antwort als Sperre werten
            BrowserLoad(browser.loadAndEval(url, OUTER_HTML_SCRIPT, timeoutMs), blocked = true)
        }
        val raw = load.result
        if (raw != null) return runCatching { 200 to unwrapJsString(raw) }.getOrNull()
        if (load.blocked) challenge(engine, url) else android.util.Log.i("VeritasSearch", "${engine.id} Browser ohne Antwort")
        return null
    }

    /** Statuscode und Text (hoechstens 1,5 MB), oder null bei Netzwerkfehler oder ungueltiger Adresse. */
    private suspend fun fetchRaw(url: String, accept: String?, client: OkHttpClient = httpClient): Pair<Int, String>? = withContext(Dispatchers.IO) {
        val req = runCatching {
            Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", accept ?: "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "de-DE,de;q=0.9,en-US;q=0.8,en;q=0.7")
                .build()
        }.getOrNull() ?: return@withContext null
        val call = client.newCall(req)
        try {
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val res = runCatching {
                            response.use { resp ->
                                val body = resp.body
                                val text = if (body == null) "" else {
                                    val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                                    val src = body.source()
                                    src.request(MAX_HTML_BYTES)
                                    String(src.buffer.readByteArray(minOf(src.buffer.size, MAX_HTML_BYTES)), charset)
                                }
                                resp.code to text
                            }
                        }.getOrNull()
                        if (cont.isActive) cont.resume(res)
                    }
                })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** Eine Seite lesen; nach [PAGE_TIMEOUT_MS] gilt sie als nicht ladbar, damit eine einzelne Seite keinen Lauf aufhaelt. */
    suspend fun scrapePage(url: String, fallbackTitle: String): ScrapedDocument? =
        withTimeoutOrNull(PAGE_TIMEOUT_MS) { scrapePageNow(url, fallbackTitle) }

    private suspend fun scrapePageNow(url: String, fallbackTitle: String): ScrapedDocument? {
        val lowerPath = runCatching { Uri.parse(url).path?.lowercase().orEmpty() }.getOrDefault("")
        if (skipPageExtensions.any { lowerPath.endsWith(it) }) return null
        if (!robotsChecker.isAllowed(url)) return null

        // PDFs (Studien, Berichte) direkt als Text lesen
        if (lowerPath.endsWith(".pdf")) return scrapePdf(url, fallbackTitle)
        // Word, PowerPoint, Excel, OpenDocument, EPUB und Textdateien wie eigene Dokumente lesen
        // (Textendungen wie .md nicht: hinter ihnen steckt oft eine HTML-Ansicht, die entscheidet der Inhaltstyp)
        if (lowerPath.substringAfterLast('.', "") in DocumentParser.WEB_BINARY_DOCUMENT_EXTENSIONS) return scrapeFile(url, fallbackTitle)

        // Fast-Path: Paralleles HTTP-Fetching + Jsoup-Readability (ohne WebView-Mutex, reicht fuer ~85 % der Seiten)
        val httpFetch = fetchHtmlHttp(url)
        if (httpFetch != null) {
            val effectiveUrl = httpFetch.finalUrl.ifBlank { url }
            // Nach jedem Redirect robots.txt fuer das Ziel pruefen, auch auf demselben Host (anderer Pfad)
            if (effectiveUrl != url && !robotsChecker.isAllowed(effectiveUrl)) return null
            if (httpFetch.isPdf) return scrapePdf(effectiveUrl, fallbackTitle)
            if (!httpFetch.isHtml && DocumentParser.isDocumentContentType(httpFetch.contentType)) return scrapeFile(effectiveUrl, fallbackTitle)
            if (!httpFetch.isHtml) return null // Keine Bilder/Binaries an WebView schicken
            val extracted = extractArticleFromHtml(httpFetch.html, effectiveUrl, fallbackTitle)
            if (extracted != null) return withSiteName(extracted)
            // Wenn HTTP 200 HTML war, aber kaum Text hatte (SPA / JS-Rendering), weiter zum WebView-Fallback
            if (!httpFetch.allowWebViewFallback) return null
        }

        // Fallback: Hidden WebView fuer JS-gerenderte Seiten
        if (isDestroyed.get()) return null
        val rawJson = jsRenderer?.loadAndEval(url, ReadabilityJs.EXTRACT_ARTICLE_SCRIPT, timeoutMs = 8_500L)
            ?: return null
        val article = runCatching {
            json.decodeFromString<JsArticleResult>(unwrapJsString(rawJson))
        }.getOrNull() ?: return null

        val clean = article.text.trim()
        if (clean.length < 180) return null

        val domain = extractDomain(url)
        return ScrapedDocument(
            url = url,
            domain = domain,
            title = article.title.ifBlank { fallbackTitle },
            cleanText = clean,
            sourceType = SourceType.WEB
        )
    }

    private data class HttpFetchResult(
        val html: String,
        val isHtml: Boolean,
        val allowWebViewFallback: Boolean,
        val blocked: Boolean = false,
        val isPdf: Boolean = false,
        val finalUrl: String = "",
        val contentType: String = ""
    )

    /** Dokument aus dem Netz (Word, PowerPoint, Excel, OpenDocument, EPUB, Text) mit dem Parser fuer eigene Dokumente lesen. */
    private suspend fun scrapeFile(url: String, fallbackTitle: String): ScrapedDocument? {
        val bytes = fetchDocumentBytes(url) ?: return null
        val name =runCatching { Uri.parse(url).lastPathSegment.orEmpty() }.getOrDefault("")
        val kind = DocumentParser.kindOf(name, bytes) ?: return null
        if (kind == DocumentParser.Kind.PDF) return scrapePdf(url, fallbackTitle, bytes)
        if (kind == DocumentParser.Kind.IMAGE || kind == DocumentParser.Kind.HTML) return null
        val parsed = DocumentParser.parse(kind, bytes, name) ?: return null
        if (parsed.text.length < 180) return null
        return withSiteName(ScrapedDocument(
            url = url,
            domain = extractDomain(url),
            title = parsed.title.takeIf { usablePdfTitle(it, parsed.text) } ?: fallbackTitle.trim().ifBlank {
                name.substringBeforeLast('.').replace(Regex("[-_]+"), " ")
            },
            cleanText = parsed.text,
            sourceType = SourceType.WEB,
            meta = SourceMeta(authors = parsed.authors, date = parsed.date)
        ))
    }

    private suspend fun scrapePdf(url: String, fallbackTitle: String, loaded: ByteArray? = null): ScrapedDocument? {
        val bytes = loaded ?: fetchDocumentBytes(url) ?: return null
        if (bytes.size < 5 || String(bytes, 0, 5, Charsets.ISO_8859_1) != "%PDF-") return null
        val pdf = pdfExtractor.extract(bytes) ?: return null
        return withSiteName(ScrapedDocument(
            url = url,
            domain = extractDomain(url),
            title = pdf.title.takeIf { usablePdfTitle(it, pdf.text) } ?: fallbackTitle.replace(PDF_MARK, "").trim().ifBlank {
                url.substringAfterLast('/').substringBeforeLast('.').replace(Regex("[-_]+"), " ")
            },
            cleanText = pdf.text,
            sourceType = SourceType.WEB,
            meta = SourceMeta(authors = pdf.authors, date = pdf.date, isPdf = true)
        ))
    }

    private val siteNameCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Ergaenzt den Seitennamen, wenn die Seite selbst keinen nennt (PDFs, Seiten ohne og:site_name): einmal je
     * Domain die Startseite lesen (og:site_name, JSON-LD, Logo, sonst ihr Titel). Ohne Treffer bleibt es bei der Domain.
     */
    private suspend fun withSiteName(doc: ScrapedDocument): ScrapedDocument {
        if (doc.meta.siteName.isNotBlank()) return doc
        val uri = runCatching { URI(doc.url) }.getOrNull()
        val host = uri?.host ?: runCatching { Uri.parse(doc.url).host }.getOrNull() ?: return doc
        val scheme = uri?.scheme?.takeIf { it == "http" || it == "https" } ?: "https"
        val port = uri?.port?.takeIf { it > 0 && !((scheme == "http" && it == 80) || (scheme == "https" && it == 443)) }
        val origin = "$scheme://$host${if (port != null) ":$port" else ""}"
        val name = siteNameCache[origin] ?: run {
            val home = "$origin/"
            var succeeded = false
            val found = if (!robotsChecker.isAllowed(home)) "" else withTimeoutOrNull(6_000L) {
                val res = fetchHtmlHttp(home)
                if (res == null || !res.isHtml || res.blocked) return@withTimeoutOrNull ""
                succeeded = true
                runCatching {
                    val page = Jsoup.parse(res.html, home)
                    SourceMetaExtractor.fromHtml(page).siteName.ifBlank {
                        SourceMetaExtractor.siteNameFromHomeTitle(page.title(), host)
                    }
                }.getOrDefault("")
            }.orEmpty()
            // Transiente Netzwerkfehler nicht dauerhaft als "" cachen
            if (succeeded || found.isNotBlank()) siteNameCache[origin] = found
            found
        }
        return if (name.isBlank()) doc else doc.copy(meta = doc.meta.copy(siteName = name))
    }

    /**
     * Titel aus den Dokumenteigenschaften nur, wenn er nach einem echten Titel aussieht: Vorlagenreste wie
     * "KD24 Erster Test", "Microsoft Word - Dok1" oder "Untitled" scheiden aus, ebenso Titel, deren Woerter im Text
     * gar nicht vorkommen. Sonst gilt der Titel aus dem Suchergebnis.
     */
    private fun usablePdfTitle(title: String, text: String): Boolean {
        if (title.length !in 8..200) return false
        val lower = title.lowercase()
        if (PDF_TITLE_JUNK.containsMatchIn(lower)) return false
        val words = lower.split(Regex("[^\\p{L}]+")).filter { it.length >= 5 }
        val head = text.take(4000).lowercase()
        return words.isNotEmpty() && words.count { it in head } * 2 >= words.size
    }

    /** Dokument laden (hoechstens [PdfTextExtractor.MAX_BYTES]); nach einem Redirect muss robots.txt auch das Ziel erlauben. */
    private suspend fun fetchDocumentBytes(url: String): ByteArray? {
        val (bytes, finalUrl) = withTimeoutOrNull(25_000L) { fetchBytes(url, PdfTextExtractor.MAX_BYTES) } ?: return null
        if (finalUrl != url && !robotsChecker.isAllowed(finalUrl)) return null
        return bytes
    }

    /**
     * Ganze Antwort als Bytes (fuer PDFs) mit der Adresse nach allen Redirects, hoechstens [maxBytes]; null bei
     * Fehler, Sperre, ungueltiger Adresse oder zu grosser Datei.
     */
    private suspend fun fetchBytes(url: String, maxBytes: Long): Pair<ByteArray, String>? = withContext(Dispatchers.IO) {
        val req = runCatching {
            Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/pdf,*/*;q=0.8")
                .build()
        }.getOrNull() ?: return@withContext null
        val call = pdfClient.newCall(req)
        try {
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val res = runCatching {
                            response.use { resp ->
                                val body = resp.body
                                if (!resp.isSuccessful || body == null) return@use null
                                if (body.contentLength() > maxBytes) return@use null
                                val src = body.source()
                                src.request(maxBytes + 1)
                                if (src.buffer.size > maxBytes) null else src.buffer.readByteArray() to resp.request.url.toString()
                            }
                        }.getOrNull()
                        if (cont.isActive) cont.resume(res)
                    }
                })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchHtmlHttp(url: String): HttpFetchResult? = withContext(Dispatchers.IO) {
        // Ungueltige Adresse (IllegalArgumentException) darf die Recherche nicht abbrechen
        val req = runCatching {
            Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "de-DE,de;q=0.9,en-US;q=0.8,en;q=0.7")
                .build()
        }.getOrNull() ?: return@withContext null
        val call = httpClient.newCall(req)
        try {
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        // Ein Abbruch beim Lesen darf die Koroutine nicht ohne Antwort zuruecklassen
                        val res = runCatching { response.use { resp ->
                            val code = resp.code
                            if (code == 403 || code == 429 || code == 503) {
                                // Sperre oder Drosselung durch die Seite respektieren, kein Umweg ueber die WebView
                                return@use HttpFetchResult("", isHtml = false, allowWebViewFallback = false, blocked = true)
                            }
                            if (!resp.isSuccessful) {
                                return@use HttpFetchResult("", isHtml = false, allowWebViewFallback = false)
                            }
                            val contentType = resp.header("Content-Type")?.lowercase().orEmpty()
                            val isHtml = contentType.isBlank() ||
                                contentType.contains("text/html") ||
                                contentType.contains("application/xhtml")
                            val finalUrl = resp.request.url.toString()
                            if (!isHtml) {
                                return@use HttpFetchResult("", isHtml = false, allowWebViewFallback = false,
                                    isPdf = contentType.contains("application/pdf"), finalUrl = finalUrl, contentType = contentType)
                            }
                            val body = resp.body ?: return@use HttpFetchResult("", isHtml = true, allowWebViewFallback = true, finalUrl = finalUrl)
                            val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                            // Maximal 1.5 MB lesen, um OOM bei riesigen Seiten zu vermeiden
                            val bytes = body.source().use { src ->
                                src.request(MAX_HTML_BYTES)
                                val buffer = src.buffer
                                val toRead = minOf(buffer.size, MAX_HTML_BYTES)
                                buffer.readByteArray(toRead)
                            }
                            HttpFetchResult(String(bytes, charset), isHtml = true, allowWebViewFallback = true, finalUrl = finalUrl)
                        } }.getOrNull()
                        if (cont.isActive) cont.resume(res)
                    }
                })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun extractArticleFromHtml(html: String, url: String, fallbackTitle: String): ScrapedDocument? {
        if (html.length < 200) return null
        return runCatching {
            val doc = Jsoup.parse(html, url)
            val body = doc.body() ?: return null
            // Meta-Daten vor dem Aufraeumen lesen: Logo im Kopfbereich und JSON-LD-Skripte werden gleich entfernt
            val meta = SourceMetaExtractor.fromHtml(doc)
            // Links derselben Website vor dem Aufraeumen sammeln (Navigation und Seitenleisten fuehren zu Unterseiten)
            val links = sameSiteLinks(doc, url)
            body.select(JSOUP_REMOVE_SELECTOR).remove()

            var bestEl: Element = body
            var bestScore = 0.0
            for (el in body.select("article, main, [role=main], section, div")) {
                val paragraphs = el.select("p")
                if (paragraphs.size < 2) continue
                var textLen = 0
                for (p in paragraphs) textLen += p.text().length
                if (textLen < 250) continue
                var linkLen = 0
                for (a in el.select("a")) linkLen += a.text().length
                val linkDensity = linkLen.toDouble() / textLen.coerceAtLeast(1)
                if (linkDensity > 0.45) continue
                val score = textLen * (1.0 - linkDensity) + paragraphs.size * 40.0
                if (score > bestScore) {
                    bestScore = score
                    bestEl = el
                }
            }

            val blocks = ArrayList<String>()
            val seen = HashSet<String>()
            for (node in bestEl.select(BLOCK_SELECTOR)) {
                // Aeussere Bloecke mit eigenen Unterbloecken ueberspringen (z. B. <li><p>), sonst doppelter Text
                if (node.select(BLOCK_SELECTOR).size > 1) continue
                val txt = node.text().replace(WHITESPACE_REGEX, " ").trim()
                if (txt.length >= 25 && seen.add(txt)) {
                    blocks.add(txt)
                }
            }

            val rawText = if (blocks.isNotEmpty()) blocks.joinToString("\n") else bestEl.text()
            val clean = rawText.replace(MULTI_NEWLINE_REGEX, "\n\n").trim().take(maxPageChars)
            if (clean.length < 220) return null

            val title = SourceMetaExtractor.cleanTitle(
                doc.select("meta[name=citation_title]").attr("content").ifBlank { doc.title() }.trim(), meta.siteName, extractDomain(url)
            ).ifBlank { fallbackTitle }
            ScrapedDocument(
                url = url,
                domain = extractDomain(url),
                title = title,
                cleanText = clean,
                sourceType = SourceType.WEB,
                meta = meta,
                links = links
            )
        }.getOrNull()
    }

    /** Hoechstens so viele Zeichen Text je Seite; lange Antworten lesen ganze Seiten. */
    @Volatile var maxPageChars: Int = 14_000

    /**
     * Links auf derselben Website mit Linktext (ohne Sprungmarken, Dateien, Anmelde-, Bearbeiten- und Suchseiten),
     * hoechstens 300.
     */
    private fun sameSiteLinks(doc: org.jsoup.nodes.Document, pageUrl: String): List<Pair<String, String>> {
        val host = runCatching { URI(pageUrl).host }.getOrNull() ?: return emptyList()
        val out = LinkedHashMap<String, String>()
        for (a in doc.select("a[href]")) {
            val href = a.attr("abs:href").substringBefore('#').trim()
            if (href.isEmpty() || href == pageUrl || !href.startsWith("http")) continue
            val uri = runCatching { URI(href) }.getOrNull() ?: continue
            if (uri.host != host) continue
            val path = uri.path.orEmpty().lowercase()
            if (skipPageExtensions.any { path.endsWith(it) } || LINK_JUNK.containsMatchIn(href.lowercase())) continue
            val text = a.text().replace(WHITESPACE_REGEX, " ").trim()
            if (text.length !in 2..100) continue
            if (href !in out) out[href] = text
            if (out.size >= 300) break
        }
        return out.toList()
    }

    private fun unwrapJsString(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            json.decodeFromString<String>(trimmed)
        } else {
            trimmed
        }
    }

    fun destroy() {
        if (!isDestroyed.compareAndSet(false, true)) return
        jsRenderer?.destroy()
    }

    companion object {
        /** Kennzeichnung der Suchmaschine vor PDF-Titeln: "[PDF] …", "PDF …", "… (PDF)". */
        private val PDF_MARK = Regex("^\\[?PDF]?\\s+|\\s*\\((?:PDF|pdf)[^)]*\\)$")
        private val PDF_TITLE_JUNK =Regex("\\b(?:test|untitled|unbenannt|dokument\\d*|document\\d*|dok\\d+|vorlage|template|folie\\s*\\d|präsentation\\d*)\\b|microsoft|powerpoint|\\.docx?\\b|\\.pptx?\\b")
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"
        private const val MAX_HTML_BYTES = 1_500_000L
        private const val OUTER_HTML_SCRIPT = "document.documentElement.outerHTML"
        private const val PAGE_TIMEOUT_MS = 45_000L
        private const val BLOCK_SELECTOR = "h1, h2, h3, h4, h5, h6, p, li, blockquote, pre, td, th"
        /** Links, die zu keinem Inhalt fuehren: Anmeldung, Bearbeiten, Suche, Teilen, Feeds, Spezialseiten. */
        private val LINK_JUNK = Regex("/(?:login|log-in|signin|sign-in|signup|sign-up|register|logout|search|share|feed|rss|wp-json|" +
            "wp-admin|tag|tags|author|cart|checkout|account|privacy|impressum|datenschutz|cookies?|terms|tos|legal|eula|disclaimer|agb)(?:[-_/?.]|$)|" +
            "[?&](?:action|q|s|share|replytocom|oldid|diff)=|/(?:special|spezial|help|hilfe|project|user|benutzer|file|datei|template|vorlage|talk|diskussion)(?:_talk)?:|" +
            "[?&/]edit(?:[/?=&]|$)")

        private const val JSOUP_REMOVE_SELECTOR =
            "script, style, noscript, iframe, svg, canvas, nav, footer, header, aside, form, button, input, select, template, " +
                "[hidden], [aria-hidden=true], [role=navigation], [role=banner], [role=complementary], " +
                "[id*=cookie], [class*=cookie-], [class*=consent], [class*=advert], [class*=newsletter]"
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val MULTI_NEWLINE_REGEX = Regex("\n{3,}")

        fun extractDomain(url: String): String {
            val host = runCatching { URI(url).host }.getOrNull()
                ?: runCatching { Uri.parse(url).host }.getOrNull()
            return host
                ?.lowercase()
                ?.removePrefix("www.")
                ?.removePrefix("m.")
                ?.takeIf { it.isNotBlank() }
                ?: "unknown"
        }
    }
}
