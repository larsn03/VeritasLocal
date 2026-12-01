package com.veritas.localresearch.scraping

import com.veritas.localresearch.domain.ScrapedDocument
import com.veritas.localresearch.domain.SourceMeta
import com.veritas.localresearch.domain.SourceType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class DirectFactApis(baseClient: OkHttpClient? = null) {

    private val client: OkHttpClient = (baseClient?.newBuilder() ?: OkHttpClient.Builder())
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun fetchWikipedia(query: String, lang: String = "de", limit: Int = 2): List<ScrapedDocument> =
        withContext(Dispatchers.IO) {
            try {
                val safeLang = lang.lowercase().takeIf { LANG_CODE.matches(it) } ?: "en"
                val enc = URLEncoder.encode(query, "UTF-8")
                val searchUrl =
                    "https://$safeLang.wikipedia.org/w/api.php?action=query&list=search&srsearch=$enc&srlimit=$limit&format=json"
                val searchBody = httpGet(searchUrl) ?: return@withContext emptyList()
                val root = json.parseToJsonElement(searchBody).jsonObject
                val hits = root["query"]?.jsonObject?.get("search")?.jsonArray ?: return@withContext emptyList()

                val titles = hits.mapNotNull { it.jsonObject["title"]?.jsonPrimitive?.content?.takeIf { t -> t.isNotBlank() } }
                if (titles.isEmpty()) return@withContext emptyList()

                coroutineScope {
                    titles.map { title ->
                        async {
                            val encTitle = URLEncoder.encode(title, "UTF-8")
                            val extractUrl =
                                "https://$safeLang.wikipedia.org/w/api.php?action=query&prop=extracts&explaintext=1&exchars=6000&titles=$encTitle&format=json"
                            val exBody = httpGet(extractUrl) ?: return@async null
                            val pages = json.parseToJsonElement(exBody)
                                .jsonObject["query"]?.jsonObject?.get("pages")?.jsonObject ?: return@async null

                            val firstPage = pages.values.firstOrNull()?.jsonObject ?: return@async null
                            val extract = firstPage["extract"]?.jsonPrimitive?.content?.trim().orEmpty()
                            if (extract.length < 150) return@async null

                            val encodedSlug = URLEncoder.encode(title.replace(' ', '_'), "UTF-8")
                                .replace("+", "%20")
                                .replace("%2F", "/")
                            val pageUrl = "https://$safeLang.wikipedia.org/wiki/$encodedSlug"
                            ScrapedDocument(
                                url = pageUrl,
                                domain = "$safeLang.wikipedia.org",
                                title = "Wikipedia: $title",
                                cleanText = extract,
                                sourceType = SourceType.WIKIPEDIA,
                                meta = SourceMeta(siteName = "Wikipedia", publisher = "Wikimedia Foundation")
                            )
                        }
                    }.awaitAll().filterNotNull()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }

    /** Ein Einzelnachweis eines Wikipedia-Artikels: verlinkte Quelle und Text des Nachweises (Autor, Titel, Werk). */
    data class WikiReference(val url: String, val text: String, val position: Int)

    /**
     * Einzelnachweise eines Wikipedia-Artikels ([articleUrl] wie von [fetchWikipedia] geliefert), in der Reihenfolge
     * des Artikels. Je Nachweis zaehlt der erste Link auf die Quelle selbst; eine Archivkopie nur, wenn es keinen
     * anderen gibt. Bibliothekskataloge, Buchsuchen und Wikimedia-Seiten fallen weg.
     */
    suspend fun fetchWikipediaReferences(articleUrl: String, limit: Int = 80): List<WikiReference> =
        withContext(Dispatchers.IO) {
            try {
                val uri = java.net.URI(articleUrl)
                val host = uri.host?.lowercase().orEmpty()
                val lang = host.substringBefore(".wikipedia.org", "").takeIf { LANG_CODE.matches(it) } ?: return@withContext emptyList()
                val title = uri.path.orEmpty().substringAfter("/wiki/", "").takeIf { it.isNotBlank() } ?: return@withContext emptyList()
                val enc = URLEncoder.encode(title.replace('_', ' '), "UTF-8")
                val url = "https://$lang.wikipedia.org/w/api.php?action=parse&page=$enc&prop=text&formatversion=2&format=json&disableeditsection=1&disabletoc=1&redirects=1"
                // Lange Artikel liefern mehrere MB HTML; abgeschnittenes JSON waere unlesbar
                val body = httpGet(url, maxBytes = MAX_ARTICLE_BYTES) ?: return@withContext emptyList()
                val html = json.parseToJsonElement(body).jsonObject["parse"]?.jsonObject?.get("text")?.jsonPrimitive?.content
                    ?: return@withContext emptyList()
                parseWikiReferences(html, limit)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }

    /** Wissenschaftliche Arbeiten (Kurzfassungen) und frei lesbare Volltexte (PDF-Adresse, Titel) zum Laden. */
    data class ScholarResult(val docs: List<ScrapedDocument>, val fullTexts: List<Pair<String, String>>)

    /**
     * Literatursuche in offenen Verzeichnissen wissenschaftlicher Arbeiten: OpenAlex, sonst Semantic Scholar, sonst
     * Crossref. Nach dem Schneeballprinzip kommen zu den besten Treffern die meistzitierten Arbeiten, die sie
     * zitieren oder von denen sie zitiert werden. [lang]: Sprache der Frage (ISO 639-1); nicht englisch heisst, nur
     * Arbeiten in dieser Sprache (das kann nur OpenAlex filtern). [apiKey]: eigener OpenAlex-Schluessel, sonst ohne.
     */
    suspend fun fetchScholarly(query: String, lang: String?, maxResults: Int = 3, snowball: Int = 3, apiKey: String = ""): ScholarResult =
        withContext(Dispatchers.IO) {
            val q = query.trim()
            if (q.isBlank()) return@withContext ScholarResult(emptyList(), emptyList())
            val english = lang == null || lang == "en"
            var service = "OpenAlex"
            val works = runCatchingWorks { openAlex(q, lang?.takeIf { !english }, maxResults, snowball, apiKey.trim()) }
                ?: (if (english) runCatchingWorks { semanticScholar(q, maxResults, snowball) }?.also { service = "Semantic Scholar" } else null)
                ?: (if (english) runCatchingWorks { crossref(q, maxResults) }?.also { service = "Crossref" } else null)
                ?: emptyList<Work>().also { service = "keine" }
            val unique = works.distinctBy { it.key() }
            android.util.Log.i("VeritasScholar", "$service: ${works.size} Arbeiten, ${unique.size} mit Kurzfassung, " +
                "${unique.count { it.pdfUrl != null }} mit Volltext")
            ScholarResult(
                docs = unique.map { it.toDocument() },
                fullTexts = unique.mapNotNull { w -> w.pdfUrl?.takeIf { it.startsWith("https://") }?.let { it to w.title } }.distinctBy { it.first }
            )
        }

    private data class Work(
        val title: String,
        val abstract: String,
        val year: String,
        val authors: List<String>,
        val venue: String,
        val publisher: String,
        val doi: String,
        val landingUrl: String,
        val pdfUrl: String?
    ) {
        fun key() = doi.lowercase().ifBlank { title.lowercase() }
        fun toDocument(): ScrapedDocument {
            val url = if (doi.isNotBlank()) "https://doi.org/$doi" else landingUrl
            // Domain der Verlagsseite, damit Arbeiten verschiedener Zeitschriften als verschiedene Quellen zaehlen
            val domain = runCatching { java.net.URI(landingUrl).host?.lowercase()?.removePrefix("www.") }.getOrNull()
                ?.takeIf { it.isNotBlank() && it != "doi.org" && it != "dx.doi.org" }
                ?: (if (doi.isNotBlank()) "doi.org/${doi.substringBefore('/')}" else runCatching { java.net.URI(url).host }.getOrNull().orEmpty())
            return ScrapedDocument(
                url = url,
                domain = domain,
                title = title,
                cleanText = "$title\n\n$abstract",
                sourceType = SourceType.WEB,
                meta = SourceMeta(authors = authors, date = year, siteName = venue, publisher = publisher)
            )
        }
    }

    /**
     * Nur brauchbare Arbeiten zaehlen (Kurzfassung ab 120 Zeichen, DOI oder Webadresse), damit ein Dienst mit lauter
     * kurzen Kurzfassungen oder Eintraegen ohne Adresse auf den naechsten ausweicht und keine Quelle ohne url entsteht.
     */
    private inline fun runCatchingWorks(block: () -> List<Work>?): List<Work>? =
        try { block()?.filter { it.usable() }?.takeIf { it.isNotEmpty() } } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private fun Work.usable(): Boolean =
        abstract.length >= 120 && (doi.isNotBlank() || landingUrl.startsWith("https://") || landingUrl.startsWith("http://"))

    private suspend fun openAlex(query: String, lang: String?, maxResults: Int, snowball: Int, apiKey: String): List<Work>? {
        val headers = if (apiKey.isNotBlank()) mapOf("Authorization" to "Bearer $apiKey") else emptyMap()
        val langFilter = lang?.takeIf { LANG_CODE.matches(it) }?.let { ",language:$it" }.orEmpty()
        fun list(filter: String, extra: String) =
            "https://api.openalex.org/works?filter=has_abstract:true$langFilter$filter&select=$OPENALEX_FIELDS$extra"
        val seeds = parseOpenAlex(httpGet(list("", "&search=${URLEncoder.encode(query, "UTF-8")}&per-page=$maxResults"), headers) ?: return null)
        if (seeds.isEmpty() || snowball <= 0) return seeds.map { it.first }
        // Schneeball: Arbeiten, die die besten Treffer zitieren (vorwaerts), und solche, auf die sie sich stuetzen (rueckwaerts)
        val top = seeds.take(2)
        val ids = top.map { it.second.id }.filter { OPENALEX_ID.matches(it) }
        val refs = top.flatMap { it.second.references }.filter { OPENALEX_ID.matches(it) }.distinct().take(50)
        val more = coroutineScope {
            // Jede Schneeball-Anfrage fuer sich: scheitert eine, bleiben die gefundenen Arbeiten erhalten
            val citing = if (ids.isEmpty()) null else async {
                optional { httpGet(list(",cites:${ids.joinToString("|")}", "&sort=cited_by_count:desc&per-page=$snowball"), headers)?.let(::parseOpenAlex) }
            }
            val cited = if (refs.isEmpty()) null else async {
                optional { httpGet(list(",ids.openalex:${refs.joinToString("|")}", "&sort=cited_by_count:desc&per-page=$snowball"), headers)?.let(::parseOpenAlex) }
            }
            listOfNotNull(cited?.await(), citing?.await()).flatten()
        }
        return (seeds + more).map { it.first }
    }

    private class OpenAlexRef(val id: String, val references: List<String>)

    private fun parseOpenAlex(body: String): List<Pair<Work, OpenAlexRef>> {
        val results = json.parseToJsonElement(body).jsonObject["results"]?.jsonArray ?: return emptyList()
        return results.mapNotNull { el ->
            val o = el.jsonObject
            val title = o.str("display_name") ?: return@mapNotNull null
            val abstract = invertedAbstract(o["abstract_inverted_index"])
            val primary = o["primary_location"].obj()
            val oa = o["best_oa_location"].obj()
            val source = primary?.get("source").obj()
            Work(
                title = title.replace(WHITESPACE_REGEX, " ").trim(),
                abstract = abstract,
                year = o["publication_year"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }?.takeIf { it != "null" }.orEmpty(),
                authors = o["authorships"]?.let { a -> runCatching { a.jsonArray }.getOrNull() }.orEmpty()
                    .mapNotNull { it.jsonObject["author"].obj()?.str("display_name") }.take(12),
                venue = source?.str("display_name").orEmpty(),
                publisher = source?.str("host_organization_name").orEmpty(),
                doi = o.str("doi")?.substringAfter("doi.org/").orEmpty(),
                landingUrl = primary?.str("landing_page_url").orEmpty(),
                pdfUrl = oa?.str("pdf_url")
            ) to OpenAlexRef(
                id = o.str("id")?.substringAfterLast('/').orEmpty(),
                references = o["referenced_works"]?.let { r -> runCatching { r.jsonArray }.getOrNull() }.orEmpty()
                    .mapNotNull { runCatching { it.jsonPrimitive.content.substringAfterLast('/') }.getOrNull() }
            )
        }
    }

    private suspend fun semanticScholar(query: String, maxResults: Int, snowball: Int): List<Work>? {
        val base = "https://api.semanticscholar.org/graph/v1"
        val body = httpGet("$base/paper/search?query=${URLEncoder.encode(query, "UTF-8")}&limit=$maxResults&fields=$S2_FIELDS,paperId") ?: return null
        val data = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray ?: return null
        val seeds = data.mapNotNull { it.jsonObject.let { o -> parseS2(o)?.let { w -> w to o.str("paperId") } } }
        if (seeds.isEmpty() || snowball <= 0) return seeds.map { it.first }
        // Schneeball ueber die erste Arbeit: meistzitierte Quellen und zitierende Arbeiten
        val id = seeds.first().second?.takeIf { S2_ID.matches(it) } ?: return seeds.map { it.first }
        val more = coroutineScope {
            listOf("references" to "citedPaper", "citations" to "citingPaper").map { (path, key) ->
                async { optional {
                    val b = httpGet("$base/paper/$id/$path?fields=$S2_FIELDS,citationCount&limit=40") ?: return@optional emptyList()
                    (json.parseToJsonElement(b).jsonObject["data"].arr() ?: return@optional emptyList()).mapNotNull { e ->
                        val p = e.jsonObject[key].obj() ?: return@mapNotNull null
                        val cites = p["citationCount"]?.let { runCatching { it.jsonPrimitive.content.toInt() }.getOrNull() } ?: 0
                        parseS2(p)?.let { it to cites }
                    }.sortedByDescending { it.second }.take(snowball).map { it.first }
                }.orEmpty() }
            }.awaitAll().flatten()
        }
        return seeds.map { it.first } + more
    }

    private fun parseS2(o: kotlinx.serialization.json.JsonObject): Work? {
        val title = o.str("title") ?: return null
        val doi = o["externalIds"].obj()?.str("DOI").orEmpty()
        return Work(
            title = title.replace(WHITESPACE_REGEX, " ").trim(),
            abstract = o.str("abstract").orEmpty().replace(WHITESPACE_REGEX, " ").trim(),
            year = o["year"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }?.takeIf { it != "null" }.orEmpty(),
            authors = o["authors"]?.let { runCatching { it.jsonArray }.getOrNull() }.orEmpty().mapNotNull { it.jsonObject.str("name") }.take(12),
            venue = o.str("venue").orEmpty(),
            publisher = "",
            doi = doi,
            landingUrl = o.str("url").orEmpty(),
            pdfUrl = o["openAccessPdf"].obj()?.str("url")?.takeIf { it.isNotBlank() }
        )
    }

    private suspend fun crossref(query: String, maxResults: Int): List<Work>? {
        val body = httpGet("https://api.crossref.org/works?query=${URLEncoder.encode(query, "UTF-8")}&rows=$maxResults" +
            "&filter=has-abstract:true&select=DOI,title,abstract,author,issued,container-title,publisher,link,URL") ?: return null
        val items = json.parseToJsonElement(body).jsonObject["message"].obj()?.get("items")?.jsonArray ?: return null
        return items.mapNotNull { el ->
            val o = el.jsonObject
            val title = o["title"]?.let { runCatching { it.jsonArray.firstOrNull()?.jsonPrimitive?.content }.getOrNull() } ?: return@mapNotNull null
            // Kurzfassung als JATS-XML: Markup weg, die Ueberschrift "Abstract" am Anfang auch
            val abstract = Jsoup.parse(o.str("abstract").orEmpty()).text().replace(Regex("^(?i)abstract\\s*"), "").trim()
            val year = o["issued"].obj()?.get("date-parts")?.let { runCatching { it.jsonArray[0].jsonArray[0].jsonPrimitive.content }.getOrNull() }?.takeIf { y -> y.all(Char::isDigit) }.orEmpty()
            val links = o["link"]?.let { runCatching { it.jsonArray }.getOrNull() }.orEmpty().map { it.jsonObject }
            Work(
                title = title.replace(WHITESPACE_REGEX, " ").trim(),
                abstract = abstract,
                year = year,
                authors = o["author"]?.let { runCatching { it.jsonArray }.getOrNull() }.orEmpty().mapNotNull { a ->
                    listOfNotNull(a.jsonObject.str("given"), a.jsonObject.str("family")).joinToString(" ").takeIf { it.isNotBlank() }
                }.take(12),
                venue = o["container-title"]?.let { runCatching { it.jsonArray.firstOrNull()?.jsonPrimitive?.content }.getOrNull() }.orEmpty(),
                publisher = o.str("publisher").orEmpty(),
                doi = o.str("DOI").orEmpty(),
                landingUrl = o.str("URL").orEmpty(),
                pdfUrl = links.firstOrNull { it.str("content-type") == "application/pdf" }?.str("URL")
            )
        }
    }

    /** Zusatzanfrage, deren Fehler (Netz, kaputtes JSON) nur sie selbst kostet; Abbruch geht weiter. */
    private inline fun <T> optional(block: () -> T?): T? =
        try { block() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private fun kotlinx.serialization.json.JsonElement?.arr(): kotlinx.serialization.json.JsonArray? =
        this?.let { runCatching { it.jsonArray }.getOrNull() }

    private fun kotlinx.serialization.json.JsonElement?.obj(): kotlinx.serialization.json.JsonObject? =
        this?.let { runCatching { it.jsonObject }.getOrNull() }

    private fun kotlinx.serialization.json.JsonObject.str(key: String): String? =
        this[key]?.let { runCatching { it.jsonPrimitive }.getOrNull() }?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

    suspend fun fetchArxiv(query: String, maxResults: Int = 3): List<ScrapedDocument> =
        withContext(Dispatchers.IO) {
            try {
                // Lucene-Sonderzeichen entfernen und alle Woerter sauber mit AND/all: verknuepfen
                val terms = query.replace(ARXIV_LUCENE_SPECIAL, " ").trim().split(WHITESPACE_REGEX)
                    .filter { it.length >= 2 }.take(8)
                if (terms.isEmpty()) return@withContext emptyList()
                val lucene = terms.joinToString("+AND+") { "all:${URLEncoder.encode(it, "UTF-8")}" }
                val url = "https://export.arxiv.org/api/query?search_query=$lucene&start=0&max_results=$maxResults"
                val xml = httpGet(url) ?: return@withContext emptyList()
                val doc = Jsoup.parse(xml, "", Parser.xmlParser())
                doc.select("entry").mapNotNull { entry ->
                    val title = entry.selectFirst("title")?.text()?.replace(WHITESPACE_REGEX, " ")?.trim()
                        ?: return@mapNotNull null
                    val summary = entry.selectFirst("summary")?.text()?.replace(WHITESPACE_REGEX, " ")?.trim()
                        ?: return@mapNotNull null
                    val idUrl = entry.selectFirst("id")?.text()?.trim() ?: return@mapNotNull null
                    // arXiv liefert bei Syntax-/API-Fehlern einen Atom-Eintrag mit title="Error"
                    if (title.equals("Error", ignoreCase = true) || idUrl.contains("api/errors")) return@mapNotNull null
                    val published = entry.selectFirst("published")?.text()?.take(10).orEmpty()
                    val authors = entry.select("author > name").joinToString(", ") { it.text() }

                    ScrapedDocument(
                        url = idUrl,
                        domain = "arxiv.org",
                        title = "arXiv ($published): $title",
                        cleanText = "Titel: $title\nAutoren: $authors\nDatum: $published\nAbstract: $summary",
                        sourceType = SourceType.ARXIV,
                        meta = SourceMeta(
                            authors = entry.select("author > name").map { it.text().trim() }.filter { it.isNotEmpty() },
                            date = published,
                            siteName = "arXiv"
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }

    private suspend fun httpGet(url: String, headers: Map<String, String> = emptyMap(), maxBytes: Long = MAX_API_BYTES): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "VeritasLocalResearch/1.0 (Android On-Device Research)")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        val call = client.newCall(req)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val body = runCatching {
                        response.use { resp ->
                            if (!resp.isSuccessful) return@use null
                            val b = resp.body ?: return@use null
                            val src = b.source()
                            src.request(maxBytes)
                            String(src.buffer.readByteArray(minOf(src.buffer.size, maxBytes)), Charsets.UTF_8)
                        }
                    }.getOrNull()
                    if (cont.isActive) cont.resume(body)
                }
            })
        }
    }

    companion object {
        private const val MAX_API_BYTES = 4L * 1024L * 1024L
        private const val MAX_ARTICLE_BYTES = 16L * 1024L * 1024L
        private val LANG_CODE = Regex("^[a-z]{2,3}$")
        private val OPENALEX_ID = Regex("^W\\d{1,12}$")
        private val S2_ID = Regex("^[0-9a-f]{40}$")
        private const val OPENALEX_FIELDS = "id,doi,display_name,publication_year,authorships,abstract_inverted_index," +
            "primary_location,best_oa_location,referenced_works"
        private const val S2_FIELDS = "title,year,abstract,authors,venue,externalIds,openAccessPdf,url"

        /** Hosts, deren Seiten keine Quelle sind, sondern Kataloge, Suchen oder Wikimedia selbst. */
        private val REFERENCE_SKIP_HOSTS = listOf(
            "wikipedia.org", "wikimedia.org", "wikidata.org", "wikisource.org", "wiktionary.org", "mediawiki.org",
            "books.google.", "google.com/books", "worldcat.org", "d-nb.info", "portal.dnb.de", "catalogue.bnf.fr",
            "lccn.loc.gov", "id.loc.gov", "viaf.org", "orcid.org", "zdb-katalog.de", "openlibrary.org", "search.worldcat",
            "ui.adsabs.harvard.edu/abs/", "api.semanticscholar.org", "pubmed.ncbi.nlm.nih.gov/?term", "jstor.org/action"
        )
        private val ARCHIVE_HOSTS = listOf("web.archive.org", "archive.today", "archive.ph", "webcitation.org")

        /** Abstract aus dem invertierten Index von OpenAlex (Wort -> Positionen) wieder zusammensetzen. */
        internal fun invertedAbstract(el: kotlinx.serialization.json.JsonElement?): String {
            val index = el?.let { runCatching { it.jsonObject }.getOrNull() } ?: return ""
            val words = java.util.TreeMap<Int, String>()
            for ((word, positions) in index) {
                val list = runCatching { positions.jsonArray }.getOrNull() ?: continue
                for (p in list) runCatching { p.jsonPrimitive.content.toInt() }.getOrNull()?.let { if (it in 0..20_000) words[it] = word }
            }
            return words.values.joinToString(" ").replace(WHITESPACE_REGEX, " ").trim()
        }

        /** Einzelnachweise aus dem HTML eines Wikipedia-Artikels (Listen mit der Klasse "references"). */
        internal fun parseWikiReferences(html: String, limit: Int): List<WikiReference> {
            val doc = Jsoup.parse(html, "https://wikipedia.org/")
            val out = ArrayList<WikiReference>()
            val seen = HashSet<String>()
            for (li in doc.select("ol.references > li")) {
                if (out.size >= limit) break
                val text = (li.selectFirst(".reference-text") ?: li).text().replace(WHITESPACE_REGEX, " ").trim()
                val links = li.select("a.external[href], a[rel~=nofollow][href]").map { it.attr("href").trim() }
                    .map { if (it.startsWith("//")) "https:$it" else it }
                    .filter { (it.startsWith("https://") || it.startsWith("http://")) && it.length < 600 }
                    .filter { u -> val low = u.lowercase(); REFERENCE_SKIP_HOSTS.none { it in low } }
                    .distinct()
                val pick = links.firstOrNull { u -> ARCHIVE_HOSTS.none { it in u.lowercase() } } ?: links.firstOrNull() ?: continue
                if (seen.add(pick)) out.add(WikiReference(pick, text.take(300), out.size))
            }
            return out
        }
        val ARXIV_LUCENE_SPECIAL = Regex("[:()\\[\\]{}\"^~*?!\\\\/]+")
        val WHITESPACE_REGEX = Regex("\\s+")
    }
}
