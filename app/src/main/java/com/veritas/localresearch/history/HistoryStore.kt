package com.veritas.localresearch.history

import android.content.Context
import com.veritas.localresearch.domain.RankedChunk
import com.veritas.localresearch.domain.ResearchReport
import com.veritas.localresearch.domain.SourceMeta
import com.veritas.localresearch.domain.SourceType
import com.veritas.localresearch.domain.TextChunk
import com.veritas.localresearch.domain.TrustLevel
import com.veritas.localresearch.domain.UnverifiedNumberSpan
import com.veritas.localresearch.domain.VerifiedClaim
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** Eintrag der Verlaufsliste: Frage, Zeitpunkt und Umfang der Antwort. */
@Serializable
data class HistoryEntry(val id: String, val question: String, val createdAt: Long, val words: Int, val sources: Int)

/**
 * Verlauf frueherer Fragen mit ihren fertigen Antworten, als JSON im App-Speicher. Haelt ausserdem die Eingabe und
 * die zuletzt gezeigte Antwort, damit beides einen Neustart der App uebersteht (Android beendet die App im
 * Hintergrund, etwa waehrend die Dateiauswahl fuer den Export offen ist).
 */
class HistoryStore(context: Context, loadAsync: Boolean = false) {

    private val dir = File(context.filesDir, "history").apply { mkdirs() }
    private val indexFile = File(dir, "index.json")
    private val currentFile = File(dir, "current.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    private val _entries = MutableStateFlow<List<HistoryEntry>>(emptyList())
    val entries: StateFlow<List<HistoryEntry>> = _entries

    init {
        // Auf Android nicht auf dem Hauptthread lesen (bis zu 200 Dateien); add/remove warten ueber das Schloss auf das Laden
        val load = { synchronized(lock) { _entries.value = loadIndex() } }
        if (loadAsync) Thread(load, "history-load").apply { isDaemon = true }.start() else load()
    }

    /** Liest die Liste; fehlt sie, ist sie beschaedigt oder fehlen Eintraege, wird sie aus den Antwortdateien ergaenzt. */
    private fun loadIndex(): List<HistoryEntry> {
        val listed = runCatching { json.decodeFromString<List<HistoryEntry>>(indexFile.readText()) }.getOrDefault(emptyList())
            .filter { SAFE_ID.matches(it.id) && File(dir, "${it.id}.json").exists() }
        val known = listed.mapTo(HashSet()) { it.id }
        val recovered = reportFiles().map { it.nameWithoutExtension }.filter { it !in known }.mapNotNull { id ->
            runCatching { entryFor(id, json.decodeFromString(ReportDto.serializer(), File(dir, "$id.json").readText()).toReport()) }.getOrNull()
        }
        if (recovered.isEmpty()) return listed
        val merged = (listed + recovered).sortedByDescending { it.createdAt }
        merged.drop(MAX).forEach { File(dir, "${it.id}.json").delete() }
        val kept = merged.take(MAX)
        runCatching { writeAtomic(indexFile, json.encodeToString(kept)) }
        return kept
    }

    private fun reportFiles(): List<File> = dir.listFiles()?.filter { REPORT_FILE.matches(it.name) }.orEmpty()

    private fun entryFor(id: String, report: ResearchReport) = HistoryEntry(id, report.question, report.createdAt,
        report.synthesizedAnswer.split(Regex("\\s+")).count { it.any(Char::isLetter) },
        report.verifiedClaims.map { it.chunk.url }.distinct().size)

    private fun writeAtomic(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        try {
            java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Speichert eine fertige Antwort und liefert ihre Kennung. Aeltere Eintraege ueber [MAX] fallen weg. */
    fun add(report: ResearchReport): String = synchronized(lock) {
        val id = "r${report.createdAt}"
        writeAtomic(File(dir, "$id.json"), json.encodeToString(ReportDto.serializer(), ReportDto.of(report)))
        val entry = entryFor(id, report)
        val list = (listOf(entry) + _entries.value.filter { it.id != id })
        list.drop(MAX).forEach { File(dir, "${it.id}.json").delete() }
        val kept = list.take(MAX)
        writeAtomic(indexFile, json.encodeToString(kept))
        _entries.value = kept
        id
    }

    fun load(id: String): ResearchReport? = synchronized(lock) {
        if (!SAFE_ID.matches(id)) return null
        runCatching { json.decodeFromString(ReportDto.serializer(), File(dir, "$id.json").readText()).toReport() }.getOrNull()
    }

    fun remove(id: String) = synchronized(lock) {
        if (!SAFE_ID.matches(id)) return@synchronized
        runCatching {
            File(dir, "$id.json").delete()
            val kept = _entries.value.filter { it.id != id }
            writeAtomic(indexFile, json.encodeToString(kept))
            _entries.value = kept
        }.onFailure { android.util.Log.w("HistoryStore", "remove", it) }
        Unit
    }

    fun clear() = synchronized(lock) {
        runCatching {
            _entries.value.forEach { File(dir, "${it.id}.json").delete() }
            reportFiles().forEach { it.delete() }
            writeAtomic(indexFile, "[]")
            _entries.value = emptyList()
        }.onFailure { android.util.Log.w("HistoryStore", "clear", it) }
        Unit
    }

    /** Eingabe und gezeigte Antwort, fuer die Wiederherstellung nach einem Neustart. */
    @Serializable
    data class Current(val query: String = "", val reportId: String? = null)

    fun saveCurrent(c: Current) = synchronized(lock) { runCatching { writeAtomic(currentFile, json.encodeToString(Current.serializer(), c)) } }

    fun loadCurrent(): Current = synchronized(lock) {
        runCatching { json.decodeFromString(Current.serializer(), currentFile.readText()) }.getOrDefault(Current())
    }

    companion object {
        const val MAX = 200
        private val SAFE_ID = Regex("^[a-zA-Z0-9_-]{1,64}$")
        private val REPORT_FILE = Regex("^r\\d{1,20}\\.json$")
    }
}

// --- Gespeicherte Form des Berichts (ohne Vektoren) ---

@Serializable
private data class MetaDto(val authors: List<String> = emptyList(), val date: String = "", val siteName: String = "",
                           val publisher: String = "", val isPdf: Boolean = false)

@Serializable
private data class ChunkDto(val id: Int, val url: String, val domain: String, val title: String, val text: String,
                            val type: String, val meta: MetaDto = MetaDto(), val page: Int = 0, val pageEnd: Int = 0,
                            val section: String = "") {
    fun toChunk() = TextChunk(id, url, domain, title, text, runCatching { SourceType.valueOf(type) }.getOrDefault(SourceType.WEB),
        null, SourceMeta(meta.authors, meta.date, meta.siteName, meta.publisher, meta.isPdf), page, pageEnd, section)

    companion object {
        fun of(c: TextChunk) = ChunkDto(c.chunkId, c.url, c.domain, c.title, c.rawText, c.sourceType.name,
            MetaDto(c.meta.authors, c.meta.date, c.meta.siteName, c.meta.publisher, c.meta.isPdf), c.page, c.pageEnd, c.section)
    }
}

@Serializable
private data class ClaimDto(val i: Int, val claim: String, val quote: String, val chunk: ChunkDto, val score: Float,
                            val hl: List<Int>? = null, val trust: String, val domains: List<String> = emptyList())

@Serializable
private data class RankedDto(val chunk: ChunkDto, val bm25: Int? = null, val sem: Float = 0f, val cross: Int = 0, val score: Float = 0f)

@Serializable
private data class NumberDto(val text: String, val from: Int, val to: Int, val reason: String)

@Serializable
private data class ReportDto(
    val question: String,
    val answer: String,
    val claims: List<ClaimDto>,
    val rejected: Int,
    val numbers: List<NumberDto>,
    val rounds: Int,
    val sources: Int,
    val chunks: Int,
    val used: List<RankedDto>,
    val timings: List<Pair<String, Long>> = emptyList(),
    val totalMs: Long = 0,
    val model: String = "",
    val headings: List<List<Int>> = emptyList(),
    val wordTarget: Int = 0,
    val createdAt: Long
) {
    fun toReport() = ResearchReport(
        question = question,
        synthesizedAnswer = answer,
        verifiedClaims = claims.map { c ->
            VerifiedClaim(c.i, c.claim, c.quote, c.chunk.toChunk(), c.score, c.hl?.takeIf { it.size >= 2 }?.let { it[0]..it[1] },
                runCatching { TrustLevel.valueOf(c.trust) }.getOrDefault(TrustLevel.SINGLE_SOURCE), c.domains)
        },
        rejectedClaimCount = rejected,
        unverifiedNumbers = numbers.map { UnverifiedNumberSpan(it.text, it.from..it.to, it.reason) },
        roundsExecuted = rounds,
        totalSourcesScraped = sources,
        totalChunksIndexed = chunks,
        usedChunks = used.map { RankedChunk(it.chunk.toChunk(), it.bm25, it.sem, it.cross, it.score) },
        stageTimings = timings,
        totalMs = totalMs,
        modelName = model,
        headingRanges = headings.mapNotNull { if (it.size >= 2) it[0]..it[1] else null },
        wordTarget = wordTarget,
        createdAt = createdAt
    )

    companion object {
        fun of(r: ResearchReport) = ReportDto(
            question = r.question,
            answer = r.synthesizedAnswer,
            claims = r.verifiedClaims.map { c ->
                ClaimDto(c.citationIndex, c.claim, c.exactQuote, ChunkDto.of(c.chunk), c.quoteMatchScore,
                    c.quoteHighlightRange?.let { listOf(it.first, it.last) }, c.trustLevel.name, c.corroboratingDomains)
            },
            rejected = r.rejectedClaimCount,
            numbers = r.unverifiedNumbers.map { NumberDto(it.text, it.range.first, it.range.last, it.reason) },
            rounds = r.roundsExecuted,
            sources = r.totalSourcesScraped,
            chunks = r.totalChunksIndexed,
            used = r.usedChunks.map { RankedDto(ChunkDto.of(it.chunk), it.bm25Rank, it.semanticScore, it.crossSourceDomains, it.finalScore) },
            timings = r.stageTimings,
            totalMs = r.totalMs,
            model = r.modelName,
            headings = r.headingRanges.map { listOf(it.first, it.last) },
            wordTarget = r.wordTarget,
            createdAt = r.createdAt
        )
    }
}
