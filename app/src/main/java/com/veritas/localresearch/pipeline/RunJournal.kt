package com.veritas.localresearch.pipeline

import com.veritas.localresearch.domain.PlanItem
import com.veritas.localresearch.domain.ResearchPlan
import com.veritas.localresearch.domain.ScrapedDocument
import com.veritas.localresearch.domain.SearchResultItem
import com.veritas.localresearch.domain.SourceMeta
import com.veritas.localresearch.domain.SourceType
import com.veritas.localresearch.scraping.DirectFactApis
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Gedaechtnis eines Recherchelaufs auf der Festplatte: jede Antwort des Modells, jede Suche und jede geladene Seite
 * wird mit ihrem Ergebnis gespeichert. Endet die App mitten im Lauf, startet sie ihn neu; alles schon Erledigte kommt
 * dann sofort aus dem Journal und der Lauf macht dort weiter, wo er aufgehoert hat.
 *
 * [dir] enthaelt run.json (Frage und Einstellungen des Laufs) und steps.jsonl (ein Schritt je Zeile).
 */
class RunJournal private constructor(val dir: File, meta: JsonObject) {
    @Volatile var meta: JsonObject = meta
        private set
    private val steps = ConcurrentHashMap<String, JsonElement>()
    private val file = File(dir, STEPS)
    @Volatile private var closed = false

    private val seen = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    /**
     * Schluessel fuer den naechsten Aufruf mit diesen Eingaben. Derselbe Aufruf zweimal im Lauf (neuer Versuch,
     * Suchmaschinen reihum) bekommt eine laufende Nummer, damit beim Fortsetzen jeder seine eigene Antwort findet.
     */
    fun nextKey(kind: String, vararg parts: Any?): String {
        val base = key(kind, *parts)
        return base + "#" + seen.getOrPut(base) { java.util.concurrent.atomic.AtomicInteger() }.getAndIncrement()
    }

    /** Zahl der gespeicherten Schritte (fuer Protokoll und Tests). */
    val size: Int get() = steps.size

    fun get(key: String): JsonElement? = if (closed) null else steps[key]

    @Synchronized
    fun put(key: String, value: JsonElement) {
        if (closed) return
        steps[key] = value
        runCatching {
            val line = JSON.encodeToString(JsonObject.serializer(), JsonObject(mapOf("k" to JsonPrimitive(key), "v" to value)))
            file.appendText(line + "\n")
        }
    }

    /** Lauf beendet oder vom Nutzer gestoppt: Journal loeschen, spaetere Schreibversuche ignorieren. */
    @Synchronized
    fun discard() {
        closed = true
        dir.deleteRecursively()
    }

    // --- Merken mit Schluessel aus den Eingaben ---

    private val hits = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    private val misses = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    private fun count(map: ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>, key: String) =
        map.getOrPut(key.substringBefore(':')) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()

    /** Treffer und neu Berechnetes je Art ("gen 12/3, page 40/0"), fuer das Protokoll. */
    fun stats(): String = (hits.keys + misses.keys).sorted().joinToString { k -> "$k ${hits[k]?.get() ?: 0}/${misses[k]?.get() ?: 0}" }

    /** Zahl der wiedergegebenen Schritte. */
    val replayed: Int get() = hits.values.sumOf { it.get() }

    suspend fun text(key: String, compute: suspend () -> String): String {
        get(key)?.let { count(hits, key); return it.jsonPrimitive.content }
        count(misses, key)
        return compute().also { put(key, JsonPrimitive(it)) }
    }

    /** Auch ein gespeichertes "nichts" (Seite nicht ladbar) gilt als Antwort und wird nicht neu geholt. */
    suspend fun <T> memo(key: String, encode: (T) -> JsonElement, decode: (JsonElement) -> T, compute: suspend () -> T): T {
        get(key)?.let { e ->
            val r = runCatching { decode(e) }
            if (r.isSuccess) { count(hits, key); return r.getOrThrow() }
        }
        count(misses, key)
        return compute().also { v -> runCatching { encode(v) }.getOrNull()?.let { put(key, it) } }
    }

    /** Neuer Versuch fortzusetzen; liefert die Zahl der Versuche (run.json wird mitgeschrieben). */
    @Synchronized
    fun nextAttempt(): Int {
        // Nur Neustarts ohne neuen Schritt zaehlen: wer die App waehrend eines langen Laufs oft schliesst, verliert nichts
        val before = (meta["attemptSteps"] as? JsonPrimitive)?.content?.toIntOrNull()
        val n = if (before != null && size > before) 1
            else (meta["attempts"] as? JsonPrimitive)?.content?.toIntOrNull()?.plus(1) ?: 1
        meta = JsonObject(meta + ("attempts" to JsonPrimitive(n.toString())) + ("attemptSteps" to JsonPrimitive(size.toString())))
        runCatching { File(dir, RUN).writeText(JSON.encodeToString(JsonObject.serializer(), meta)) }
        return n
    }

    companion object {
        private const val RUN = "run.json"
        private const val STEPS = "steps.jsonl"
        private val JSON = Json { ignoreUnknownKeys = true }

        /** Neuer Lauf: altes Journal weg, Frage und Einstellungen in run.json. */
        fun start(dir: File, meta: JsonObject): RunJournal {
            dir.deleteRecursively()
            dir.mkdirs()
            File(dir, RUN).writeText(JSON.encodeToString(JsonObject.serializer(), meta))
            return RunJournal(dir, meta)
        }

        /** Unterbrochener Lauf oder null. Eine halb geschriebene letzte Zeile wird uebersprungen. */
        fun open(dir: File): RunJournal? {
            val run = File(dir, RUN)
            if (!run.isFile) return null
            val meta = runCatching { JSON.parseToJsonElement(run.readText()).jsonObject }.getOrNull() ?: return null
            val j = RunJournal(dir, meta)
            File(dir, STEPS).takeIf { it.isFile }?.forEachLine { line ->
                runCatching {
                    val o = JSON.parseToJsonElement(line).jsonObject
                    j.steps[o.getValue("k").jsonPrimitive.content] = o.getValue("v")
                }
            }
            return j
        }

        fun key(kind: String, vararg parts: Any?): String {
            val md = MessageDigest.getInstance("SHA-256")
            parts.forEach { md.update(it.toString().toByteArray(Charsets.UTF_8)); md.update(0) }
            return kind + ":" + md.digest().joinToString("") { "%02x".format(it) }.take(40)
        }

        // --- Kodierung der Ergebnisse ---

        private fun str(o: JsonObject, k: String) = o[k]?.jsonPrimitive?.content.orEmpty()
        private fun strings(e: JsonElement?) = e?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

        fun encodeDoc(d: ScrapedDocument?): JsonElement = if (d == null) JsonNull else buildJsonObject {
            put("url", d.url); put("domain", d.domain); put("title", d.title); put("text", d.cleanText)
            put("type", d.sourceType.name)
            put("authors", JsonArray(d.meta.authors.map(::JsonPrimitive)))
            put("date", d.meta.date); put("site", d.meta.siteName); put("publisher", d.meta.publisher); put("pdf", d.meta.isPdf)
            put("links", JsonArray(d.links.map { JsonArray(listOf(JsonPrimitive(it.first), JsonPrimitive(it.second))) }))
        }

        fun decodeDoc(e: JsonElement): ScrapedDocument? {
            if (e is JsonNull) return null
            val o = e.jsonObject
            return ScrapedDocument(
                url = str(o, "url"), domain = str(o, "domain"), title = str(o, "title"), cleanText = str(o, "text"),
                sourceType = SourceType.valueOf(str(o, "type")),
                meta = SourceMeta(strings(o["authors"]), str(o, "date"), str(o, "site"), str(o, "publisher"),
                    o["pdf"]?.jsonPrimitive?.content == "true"),
                links = o["links"]?.jsonArray?.map { l -> l.jsonArray.let { it[0].jsonPrimitive.content to it[1].jsonPrimitive.content } }.orEmpty()
            )
        }

        fun encodeDocs(l: List<ScrapedDocument>): JsonElement = JsonArray(l.map(::encodeDoc))
        fun decodeDocs(e: JsonElement): List<ScrapedDocument> = e.jsonArray.mapNotNull(::decodeDoc)

        fun encodeHits(l: List<SearchResultItem>): JsonElement = JsonArray(l.map { h ->
            buildJsonObject { put("t", h.title); put("u", h.url); put("s", h.snippet); put("e", h.engine) }
        })
        fun decodeHits(e: JsonElement): List<SearchResultItem> = e.jsonArray.map { h ->
            val o = h.jsonObject
            SearchResultItem(str(o, "t"), str(o, "u"), str(o, "s"), str(o, "e"))
        }

        fun encodePairs(l: List<Pair<String, String>>): JsonElement =
            JsonArray(l.map { JsonArray(listOf(JsonPrimitive(it.first), JsonPrimitive(it.second))) })
        fun decodePairs(e: JsonElement): List<Pair<String, String>> =
            e.jsonArray.map { p -> p.jsonArray.let { it[0].jsonPrimitive.content to it[1].jsonPrimitive.content } }

        fun encodeRefs(l: List<DirectFactApis.WikiReference>): JsonElement = JsonArray(l.map { r ->
            buildJsonObject { put("u", r.url); put("t", r.text); put("p", r.position) }
        })
        fun decodeRefs(e: JsonElement): List<DirectFactApis.WikiReference> = e.jsonArray.map { r ->
            val o = r.jsonObject
            DirectFactApis.WikiReference(str(o, "u"), str(o, "t"), o.getValue("p").jsonPrimitive.int)
        }

        fun encodeScholar(r: DirectFactApis.ScholarResult): JsonElement = buildJsonObject {
            put("docs", encodeDocs(r.docs)); put("full", encodePairs(r.fullTexts))
        }
        fun decodeScholar(e: JsonElement): DirectFactApis.ScholarResult =
            DirectFactApis.ScholarResult(decodeDocs(e.jsonObject.getValue("docs")), decodePairs(e.jsonObject.getValue("full")))

        fun encodePlan(p: ResearchPlan?): JsonElement = if (p == null) JsonNull else buildJsonObject {
            put("q", p.question); put("ch", p.chapters)
            put("items", JsonArray(p.items.map { i -> buildJsonObject { put("t", i.title); put("q", JsonArray(i.queries.map(::JsonPrimitive))) } }))
        }
        fun decodePlan(e: JsonElement): ResearchPlan? {
            if (e is JsonNull) return null
            val o = e.jsonObject
            return ResearchPlan(str(o, "q"), o["ch"]?.jsonPrimitive?.content == "true",
                o.getValue("items").jsonArray.map { i -> PlanItem(str(i.jsonObject, "t"), strings(i.jsonObject["q"])) })
        }
    }
}
