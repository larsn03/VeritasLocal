package com.veritas.localresearch.pipeline

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

import com.veritas.localresearch.docs.LocalDoc
import com.veritas.localresearch.docs.LocalDocumentStore
import com.veritas.localresearch.domain.ResearchPlan
import com.veritas.localresearch.domain.PlanItem
import com.veritas.localresearch.domain.ClaimExtractionDto
import com.veritas.localresearch.domain.GapCheckDto
import com.veritas.localresearch.domain.GbnfGrammars
import com.veritas.localresearch.domain.LanguageDetector
import com.veritas.localresearch.domain.PipelineProgress
import com.veritas.localresearch.domain.QueryPlanDto
import com.veritas.localresearch.domain.RankedChunk
import com.veritas.localresearch.domain.ResearchReport
import com.veritas.localresearch.domain.ScrapedDocument
import com.veritas.localresearch.domain.SourceType
import com.veritas.localresearch.domain.TextChunk
import com.veritas.localresearch.domain.TopicHeuristics
import com.veritas.localresearch.domain.TrustLevel
import com.veritas.localresearch.domain.VerifiedClaim
import com.veritas.localresearch.llm.LlamaEngine
import com.veritas.localresearch.rag.HybridRetriever
import com.veritas.localresearch.rag.TextChunker
import com.veritas.localresearch.scraping.DirectFactApis
import com.veritas.localresearch.scraping.HiddenWebScraper
import com.veritas.localresearch.settings.SettingsStore
import com.veritas.localresearch.settings.AnswerLength
import android.util.Log
import com.veritas.localresearch.i18n.I18n
import com.veritas.localresearch.i18n.tr
import com.veritas.localresearch.verification.DeterministicVerifier
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicInteger

class DeepResearchEngine(
    private val llama: com.veritas.localresearch.llm.TextGenerator,
    private val webScraper: HiddenWebScraper,
    private val factApis: DirectFactApis,
    private val chunker: TextChunker,
    private val retriever: HybridRetriever,
    private val verifier: DeterministicVerifier,
    private val settings: SettingsStore,
    private val reranker: com.veritas.localresearch.llm.CrossEncoderReranker? = null
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** Sprache der aktuellen Frage, z. B. "Deutsch"; Suchanfragen und Antwort werden darin formuliert. */
    @Volatile private var answerLanguage = "Deutsch"

    /** Antwort auf Deutsch: deutsche Prompts. Sonst englische, die kleine Modelle zuverlaessiger in der Zielsprache halten. */
    private val germanPrompts: Boolean get() = answerLanguage == LanguageDetector.GERMAN.name

    /** Name der Antwortsprache in der Sprache der Prompts. */
    private fun langName(): String = if (germanPrompts) answerLanguage
        else LanguageDetector.byName(answerLanguage)?.englishName ?: "the language of the question"

    private val _live = kotlinx.coroutines.flow.MutableStateFlow<List<com.veritas.localresearch.domain.LiveEvent>>(emptyList())

    /** Live-Liste des laufenden Rechercheschritts (hoechstens 300 Eintraege, neueste zuletzt). */
    val live: kotlinx.coroutines.flow.StateFlow<List<com.veritas.localresearch.domain.LiveEvent>> = _live

    private fun live(kind: com.veritas.localresearch.domain.LiveKind, text: String, url: String = "") {
        val e = com.veritas.localresearch.domain.LiveEvent(kind, text.replace(Regex("\\s+"), " ").trim().take(400), url)
        _live.update { (it + e).takeLast(300) }
    }

    /** Seite geladen oder nicht: Eintrag fuer die Live-Liste. */
    private fun liveDoc(url: String, doc: ScrapedDocument?, viaLink: Boolean = false) {
        val domain = HiddenWebScraper.extractDomain(url)
        if (doc == null) live(com.veritas.localresearch.domain.LiveKind.FAIL, domain, url)
        else live(if (viaLink) com.veritas.localresearch.domain.LiveKind.LINK else com.veritas.localresearch.domain.LiveKind.OPEN,
            "${doc.title} · $domain", url)
    }

    /** Gepruefte und verworfene Aussagen fuer die Live-Liste; Gruende stehen im Protokoll, gezeigt wird die Aussage. */
    private fun liveClaims(verified: List<VerifiedClaim>, rejections: List<String>) {
        verified.forEach { live(com.veritas.localresearch.domain.LiveKind.FACT, "${it.claim} · ${it.chunk.domain}", it.chunk.url) }
        rejections.forEach { r -> live(com.veritas.localresearch.domain.LiveKind.REJECT, r.substringAfter(": ").substringBefore(" | ")) }
    }

    /** Gewuenschte Antwortlaenge des aktuellen Laufs. */
    @Volatile private var length = LengthSpec.of(AnswerLength.MEDIUM)

    /**
     * Budgets je Recherche-Tiefe. Komplexe Fragen brauchen mehr Teilaspekte, Quellen und Fakten;
     * die Extraktion laeuft dafuer in mehreren Durchgaengen, damit jeder Prompt in n_ctx = 4096 passt.
     */
    private data class DepthProfile(
        val queries: Int,
        val pagesFirstRound: Int,
        val pagesLaterRounds: Int,
        val finalChunks: Int,
        val maxPerDomain: Int,
        val chunksPerPass: Int,
        val claimsPerPass: Int,
        val synthesisTokens: Int
    )

    /** Zeitgruppe einer Stufe (Schluessel wie "st_search") fuer die Dauer-Anzeige unter der Antwort. */
    private fun stageKey(stage: String): String = when (stage) {
        "st_plan", "st_plan_paper" -> "tg_plan"
        "st_plan_wait" -> "tg_wait"
        "st_search" -> "tg_search"
        "st_load" -> "tg_load"
        "st_docs" -> "tg_docs"
        "st_index" -> "tg_index"
        "st_rerank" -> "tg_rerank"
        "st_gap" -> "tg_gap"
        "st_extract", "st_extract_n" -> "tg_extract"
        "st_outline" -> "tg_outline"
        "st_synth", "st_write", "st_write_ch" -> "tg_write"
        "st_verify", "st_check" -> "tg_check"
        else -> "tg_select"
    }

    private fun profileFor(maxRounds: Int) = when (maxRounds) {
        1 -> DepthProfile(3, 5, 3, 8, 2, 8, 6, 500)
        2 -> DepthProfile(4, 7, 4, 14, 3, 7, 7, 850)
        else -> DepthProfile(5, 9, 5, 21, 3, 7, 7, 1150)
    }

    /** Nur eigene Dokumente (kein Web) im aktuellen Lauf. */
    @Volatile private var docsOnly = false

    /** Uebersichtsfrage zu eigenen Dokumenten ("Worum geht es?", "Fasse zusammen"). */
    @Volatile private var overview = false

    /** Frage und eigene Dokumente in verschiedenen Sprachen: Suchbegriffe der Frage stehen nicht im Text. */
    @Volatile private var crossLang = false

    /** Gedaechtnis des laufenden Recherchelaufs (null: ohne Fortsetzen, etwa beim Ueberblick nach dem Import). */
    @Volatile private var journal: RunJournal? = null

    /** Modellaufruf; mit Journal kommt eine schon gespeicherte Antwort sofort zurueck. */
    private suspend fun gen(
        systemPrompt: String,
        userPrompt: String,
        gbnfGrammar: String? = null,
        temperature: Float = 0.05f,
        maxTokens: Int = 768,
        onToken: ((String) -> Unit)? = null
    ): String {
        val j = journal ?: return llama.generate(systemPrompt, userPrompt, gbnfGrammar, temperature, maxTokens, onToken)
        val key = j.nextKey("gen", llama.loadedModelName, systemPrompt, userPrompt, gbnfGrammar, temperature, maxTokens)
        var fromJournal = true
        val text = j.text(key) { fromJournal = false; llama.generate(systemPrompt, userPrompt, gbnfGrammar, temperature, maxTokens, onToken) }
        // Gespeicherte Antwort auf einmal in die Live-Ansicht, damit der Entwurf wieder dasteht
        if (fromJournal) onToken?.invoke(text)
        return text
    }

    private suspend fun jSearch(query: String, maxResults: Int = 6, lang: LanguageDetector.Language? = null): List<com.veritas.localresearch.domain.SearchResultItem> {
        val j = journal ?: return webScraper.searchWeb(query, maxResults, lang)
        return j.memo(j.nextKey("search", query, maxResults, lang?.code), RunJournal::encodeHits, RunJournal::decodeHits) {
            webScraper.searchWeb(query, maxResults, lang)
        }
    }

    private suspend fun jPage(url: String, fallbackTitle: String): ScrapedDocument? {
        val j = journal ?: return webScraper.scrapePage(url, fallbackTitle)
        return j.memo(j.nextKey("page", url, fallbackTitle), RunJournal::encodeDoc, RunJournal::decodeDoc) {
            webScraper.scrapePage(url, fallbackTitle)
        }
    }

    private suspend fun jWiki(query: String, lang: String = "de", limit: Int = 2): List<ScrapedDocument> {
        val j = journal ?: return factApis.fetchWikipedia(query, lang, limit)
        return j.memo(j.nextKey("wiki", query, lang, limit), RunJournal::encodeDocs, RunJournal::decodeDocs) {
            factApis.fetchWikipedia(query, lang, limit)
        }
    }

    private suspend fun jWikiRefs(articleUrl: String): List<com.veritas.localresearch.scraping.DirectFactApis.WikiReference> {
        val j = journal ?: return factApis.fetchWikipediaReferences(articleUrl)
        return j.memo(j.nextKey("wikiref", articleUrl), RunJournal::encodeRefs, RunJournal::decodeRefs) {
            factApis.fetchWikipediaReferences(articleUrl)
        }
    }

    private suspend fun jArxiv(query: String, maxResults: Int = 3): List<ScrapedDocument> {
        val j = journal ?: return factApis.fetchArxiv(query, maxResults)
        return j.memo(j.nextKey("arxiv", query, maxResults), RunJournal::encodeDocs, RunJournal::decodeDocs) {
            factApis.fetchArxiv(query, maxResults)
        }
    }

    private suspend fun jScholarly(query: String, lang: String?, maxResults: Int = 3, snowball: Int = 3, apiKey: String = ""):
        com.veritas.localresearch.scraping.DirectFactApis.ScholarResult {
        val j = journal ?: return factApis.fetchScholarly(query, lang, maxResults, snowball, apiKey)
        return j.memo(j.nextKey("scholarly", query, lang, maxResults, snowball), RunJournal::encodeScholar, RunJournal::decodeScholar) {
            factApis.fetchScholarly(query, lang, maxResults, snowball, apiKey)
        }
    }

    private suspend fun scholarLinks(query: String, lang: LanguageDetector.Language?, citing: Boolean): List<Pair<String, String>> {
        val j = journal ?: return scholarLinksNow(query, lang, citing)
        return j.memo(j.nextKey("scholar", query, lang?.code, citing), RunJournal::encodePairs, RunJournal::decodePairs) {
            scholarLinksNow(query, lang, citing)
        }
    }

    /**
     * [docs]: eigene Dokumente, die mit durchsucht werden; [useWeb] = false beantwortet die Frage nur aus ihnen.
     */
    suspend fun runResearch(
        question: String,
        maxRounds: Int = 2,
        onProgress: (PipelineProgress) -> Unit,
        onStreamToken: (String) -> Unit,
        docs: List<LocalDoc> = emptyList(),
        docStore: LocalDocumentStore? = null,
        useWeb: Boolean = true,
        /** Laenge fuer diesen Lauf statt der Einstellung (Ueberblick beim Import). */
        lengthOverride: AnswerLength? = null,
        /** Zeigt den Plan vor der Suche; liefert den (geaenderten) Plan oder null fuer Abbruch. null = ohne Rueckfrage. */
        approvePlan: (suspend (ResearchPlan) -> ResearchPlan?)? = null,
        /** Gedaechtnis zum Fortsetzen nach einem Abbruch der App; null fuer Laeufe ohne Fortsetzen. */
        runJournal: RunJournal? = null
    ): ResearchReport {
        journal = runJournal
        chunker.resetIds()
        retriever.clear()
        _live.value = emptyList()
        docsOnly = !useWeb && docs.isNotEmpty() && docStore != null
        overview = docsOnly && isOverviewQuestion(question)

        val visitedUrls = LinkedHashSet<String>()
        val scrapedDomains = LinkedHashSet<String>()
        var totalScrapedDocs = 0
        var executedRounds = 0
        var cachedFinalRanking: List<RankedChunk>? = null

        // Zeitmessung je Zeitgruppe (Suche, Seiten laden ...), fuer die Anzeige unter der Antwort
        val startedAt = System.currentTimeMillis()
        val emitLock = Any()
        val timings = LinkedHashMap<String, Long>()
        var lastKey: String? = null
        var lastTs = startedAt
        fun mark(stage: String?) = synchronized(emitLock) {
            val now = System.currentTimeMillis()
            lastKey?.let { val k = tr(it); timings[k] = (timings[k] ?: 0L) + (now - lastTs) }
            lastKey = stage?.let { stageKey(it) }
            lastTs = now
        }
        fun finish(r: ResearchReport): ResearchReport {
            mark(null)
            val total = System.currentTimeMillis() - startedAt
            val timingSnapshot = synchronized(emitLock) { timings.toList() }
            val out = r.copy(stageTimings = timingSnapshot, totalMs = total, modelName = llama.loadedModelName.orEmpty())
            Log.i("VeritasTiming", "total=${total}ms " + timingSnapshot.joinToString { "${it.first}=${it.second}ms" })
            journal?.let { Log.i("VeritasResume", "Journal (gespeichert/neu): ${it.stats()}") }
            return out
        }

        // Obergrenze des Zaehlers: Suchrunden (Ausfuehrlich sucht mehr als die Tiefe) oder Kapitel der geplanten Recherche
        var roundMax = maxRounds
        var chapterMode = false
        /** [stage]: Schluessel der Stufe, [args] fuellt die Platzhalter ihres Titels. */
        fun emit(round: Int, stage: String, detail: String, verified: Int = 0, rejected: Int = 0, args: List<Any> = emptyList()) {
            val progress = synchronized(emitLock) {
                if (lastKey != stageKey(stage)) mark(stage)
                PipelineProgress(
                    currentRound = round.coerceAtMost(roundMax),
                    maxRounds = roundMax,
                    chapters = chapterMode,
                    stageTitle = tr(stage, *args.toTypedArray()),
                    detail = detail,
                    scrapedDomains = scrapedDomains.toList(),
                    chunkCount = retriever.totalChunks(),
                    verifiedClaimsCount = verified,
                    rejectedClaimsCount = rejected,
                    isRunning = true
                )
            }
            onProgress(progress)
        }

        val cfg = settings.current.let { c -> if (lengthOverride != null) c.copy(answerLength = lengthOverride) else c }
        val spec = if (lengthOverride != null) LengthSpec.of(lengthOverride) else LengthSpec.of(cfg.answerLength, cfg.answerWords)
        val detailed = spec.detailed
        // Ausfuehrlich: mehr Suchanfragen, Seiten und Abschnitte, damit auch Unterthemen Quellen bekommen
        val profile = profileFor(maxRounds).let { p ->
            if (detailed) p.copy(queries = p.queries + 2, pagesLaterRounds = p.pagesLaterRounds + 3,
                finalChunks = p.finalChunks + 6, maxPerDomain = p.maxPerDomain + 1) else p
        }.let { p ->
            // Selbst festgelegte Wortzahl: so viele Abschnitte und Quellen, dass genug gepruefte Fakten zusammenkommen
            if (spec.words <= 0) p else p.copy(
                queries = p.queries + (spec.words / 800).coerceAtMost(4),
                pagesLaterRounds = p.pagesLaterRounds + (spec.words / 400).coerceAtMost(8),
                finalChunks = maxOf(p.finalChunks, spec.factTarget).coerceAtMost(60),
                maxPerDomain = p.maxPerDomain + spec.words / 1000
            )
        }
        // Ausfuehrlich sucht immer eine zweite Runde zu den Unterthemen
        val searchRounds = if (detailed) maxOf(maxRounds, 2) else maxRounds
        roundMax = searchRounds
        // Suche, Quellen und Antwort bleiben in der Sprache der Frage
        val qLang = LanguageDetector.detect(question)
        answerLanguage = qLang?.name ?: "der Sprache der Frage"
        // Nur eigene Dokumente in anderer Sprache: Aussagen muessen den Wortlaut der Quelle nutzen, also antwortet
        // die App in der Sprache der Dokumente
        crossLang = false
        if (docsOnly && docStore != null) {
            val sample = docs.joinToString(" ") { docStore.text(it.id).take(3000) }
            val docLang = LanguageDetector.detect(sample)
            if (docLang != null && docLang != qLang) { answerLanguage = docLang.name; crossLang = true }
        }
        length = spec
        // Selbst festgelegte Wortzahl mit Websuche: geplante Recherche wie eine wissenschaftliche Arbeit, Kapitel fuer Kapitel
        val planned = spec.words > 0 && useWeb && docs.isEmpty() && lengthOverride == null
        webScraper.maxPageChars = if (planned) 40_000 else 14_000
        pageTopicCache.clear()
        pageAnchorCache.clear()
        subjectHosts.clear()
        var plannedChapters: List<Pair<String, List<VerifiedClaim>>> = emptyList()
        var plannedText: String? = null
        val synthesisTokens = (profile.synthesisTokens * length.tokenFactor).toInt()
        // Eigene Dokumente duerfen mehr Abschnitte stellen als eine Webseite; ohne Web gibt es keine Grenze je Datei
        val localCap = if (docsOnly) profile.finalChunks * 2 else profile.maxPerDomain + 2
        fun capOf(c: TextChunk) = when {
            c.sourceType == SourceType.LOCAL -> localCap
            onSubjectSite(c.url) -> profile.maxPerDomain * 3
            else -> profile.maxPerDomain
        }

        // === Eigene Dokumente: Abschnitte mit Seitenangaben, Vektoren aus dem Speicher oder neu berechnet ===
        val parentOf = HashMap<Int, TextChunk>()
        if (docs.isNotEmpty() && docStore != null) {
            for ((i, d) in docs.withIndex()) {
                emit(1, "st_docs", d.title, args = listOf(i + 1, docs.size))
                val tree = docStore.chunkTree(d, chunker)
                parentOf.putAll(tree.parentOf)
                val chunks = tree.children
                val tag = retriever.embedderTag
                val vectors = docStore.loadVectors(d.id, tag, chunks)
                    ?: retriever.embedChunks(chunks) { k, n ->
                        if (k % 512 < 16 || k == n) emit(1, "st_docs", tr("d_docs_index", d.title, k, n), args = listOf(i + 1, docs.size))
                    }.also { docStore.saveVectors(d.id, tag, chunks, it) }
                retriever.indexChunks(chunks, vectors)
                scrapedDomains.add(d.fileName)
                totalScrapedDocs++
            }
        }

        val verification: DeterministicVerifier.ClaimVerificationResult
        val topRanked: List<RankedChunk>
        if (planned) {
            chapterMode = true
            roundMax = length.maxSections
            val res = plannedResearch(question, qLang, maxRounds, profile, cfg.useWikipedia, cfg.useArxiv, visitedUrls,
                scrapedDomains, approvePlan, onStreamToken, onChapterCount = { roundMax = it }) { r, st, d, a -> emit(r, st, d, args = a) }
            totalScrapedDocs += res.pages
            executedRounds = res.rounds
            plannedText = res.text
            plannedChapters = res.chapters
            verification = DeterministicVerifier.ClaimVerificationResult(plannedChapters.flatMap { it.second }, res.rejected)
            topRanked = res.used
        } else {
        // === STUFE 1: Query-Zerlegung via GBNF, parallel dazu schon die Suche mit der Originalfrage ===
        emit(1, "st_plan", if (docsOnly) tr("d_plan_docs") else tr("d_plan_web"))
        val (plan, earlyResults) = if (docsOnly) {
            (if (overview) QueryPlanDto(queries = listOf(question), englishQuery = question) else planQueries(question, profile.queries, detailed, forDocs = true)) to emptyList()
        } else coroutineScope {
            val early = async { runCatchingCancellable { jSearch(topicOf(question), maxResults = 5, lang = qLang) }.getOrDefault(emptyList()) }
            val p = planQueries(question, profile.queries, detailed)
            p to early.await()
        }
        var currentQueries = plan.queries
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.equals(question, ignoreCase = true) }
            .distinct()
            .take(profile.queries)
            .ifEmpty { listOf(topicOf(question)) }
        // Kleine Modelle uebersetzen die Anfragen trotz Anweisung: steht keine in der Schrift der Frage (Chinesisch,
        // Russisch, Arabisch …), sucht die erste Anfrage nach dem Gegenstand der Frage in ihrer eigenen Schrift
        dominantScript(question)?.let { script ->
            if (currentQueries.none { dominantScript(it) == script }) {
                currentQueries = (listOf(topicOf(question).ifBlank { question.trim() }) + currentQueries).distinct().take(profile.queries.coerceAtLeast(2))
            }
        }
        val englishQuery = plan.englishQuery.trim().ifBlank { currentQueries.first() }
        val aspectQueries = LinkedHashSet(currentQueries)
        // Plan zeigen: der Nutzer kann Suchanfragen aendern, streichen oder ergaenzen
        if (approvePlan != null && !overview) {
            emit(1, "st_plan_wait", tr("d_plan_wait"))
            val p = approvePlan(ResearchPlan(question, false, currentQueries.map { PlanItem(it) }))
                ?: throw kotlinx.coroutines.CancellationException("plan rejected")
            currentQueries = p.items.map { it.title.trim() }.filter { it.isNotBlank() }.distinct().ifEmpty { listOf(topicOf(question)) }
            aspectQueries.clear(); aspectQueries.addAll(currentQueries)
        }
        // Eigene Dokumente: ein gedachter Lehrbuchabsatz als zusaetzliche Suchanfrage (HyDE). Er findet Stellen, die die
        // Antwort mit anderen Worten als die Frage geben; er dient nur der Suche und wird nie als Fakt verwendet.
        val hydeQuery = if (parentOf.isNotEmpty() && !overview) runCatchingCancellable { hypotheticalPassage(question) }.getOrNull() else null

        // Ranking je Teilaspekt und abwechselnd zusammenfuehren, damit nicht ein Aspekt alle Plaetze belegt
        suspend fun rankAcrossAspects(): List<RankedChunk> {
            // Kleine Suchabschnitte eigener Dokumente: doppelt so viele, mehrere davon fallen auf denselben Absatz
            val pickLimit = if (parentOf.isEmpty()) profile.finalChunks else profile.finalChunks * 2
            val queries = listOf(topicOf(question)) + listOfNotNull(hydeQuery) + aspectQueries.take(if (detailed) 9 else 5)
            // Eigene Dokumente mit Reranker: breiter Kandidatenkreis je Teilfrage, der Cross-Encoder waehlt daraus
            val rerank = reranker?.isReady == true && cfg.useReranker
            val poolK = if (rerank && parentOf.isNotEmpty()) maxOf(pickLimit, 60) else pickLimit
            var lists = queries.map { q ->
                retriever.retrieveTopChunks(q, topK = poolK, maxPerDomain = profile.maxPerDomain,
                    capFor = { c -> if (poolK > pickLimit && c.sourceType == SourceType.LOCAL) poolK else capOf(c) })
            }
            // Cross-Encoder sortiert jede Liste neu: Frage und Abschnitt werden gemeinsam bewertet
            if (rerank) {
                emit(executedRounds.coerceAtLeast(1), "st_rerank", tr("d_rerank", lists.sumOf { it.size }))
                lists = queries.zip(lists).map { (q, list) ->
                    if (list.size < 2) return@map list
                    val scores = reranker.score(q, list.map { "${it.chunk.titleWithSection}. ${it.chunk.rawText}" }) ?: return@map list
                    val order = list.indices.sortedByDescending { scores[it] }
                    order.map { list[it] }
                }
            }
            val picked = LinkedHashMap<Int, RankedChunk>()
            val perDomain = HashMap<String, Int>()
            val maxLen = lists.maxOfOrNull { it.size } ?: 0
            loop@ for (i in 0 until maxLen) {
                for (list in lists) {
                    if (picked.size >= pickLimit) break@loop
                    val rc = list.getOrNull(i) ?: continue
                    if (rc.chunk.chunkId in picked) continue
                    val d = rc.chunk.domain
                    if ((perDomain[d] ?: 0) >= capOf(rc.chunk)) continue
                    perDomain[d] = (perDomain[d] ?: 0) + 1
                    picked[rc.chunk.chunkId] = rc
                }
            }
            // Selbst festgelegte Wortzahl: reicht die Vielfalt der Websites nicht, fuellen weitere Abschnitte
            // derselben Websites auf (ein Fachwiki kann die einzige gute Quelle sein)
            if (spec.words > 0 && picked.size < pickLimit) {
                fill@ for (i in 0 until maxLen) for (list in lists) {
                    if (picked.size >= pickLimit) break@fill
                    val rc = list.getOrNull(i) ?: continue
                    picked.putIfAbsent(rc.chunk.chunkId, rc)
                }
            }
            // Eigene Dokumente ohne Themenfilter: Abschnitte, die zur eigentlichen Frage weit hinter dem besten liegen,
            // kommen ueber eine abwegige Teilfrage herein und fallen weg (mindestens 4 bleiben)
            if (rerank && parentOf.isNotEmpty() && picked.size > 4) {
                val list = picked.values.toList()
                val s = reranker!!.score(question, list.map { "${it.chunk.titleWithSection}. ${it.chunk.rawText}" })
                if (s != null) {
                    val best = s.maxOrNull() ?: 0f
                    val order = list.indices.sortedByDescending { s[it] }
                    // Nach Bewertung zur Frage sortiert: nur die vorderen Absaetze gehen an das Modell
                    return order.filterIndexed { rank, i -> rank < 4 || s[i] >= best - RELEVANCE_MARGIN }.map { list[it] }
                }
            }
            return picked.values.toList()
        }

        // === ITERATIVE RESEARCH-SCHLEIFE (max. 1-3 Runden) ===
        val subtopicQueries = LinkedHashSet<String>()
        if (detailed) plan.queries.drop(profile.queries).forEach { subtopicQueries.add(it.trim()) }
        if (docsOnly) executedRounds = 1
        for (round in 1..(if (docsOnly) 0 else searchRounds)) {
            executedRounds = round

            // === STUFE 2: Parallele Suche (APIs + Websuche gleichzeitig) ===
            emit(round, "st_search", currentQueries.joinToString(" • "), args = listOf(round))
            currentQueries.forEach { live(com.veritas.localresearch.domain.LiveKind.SEARCH, it) }
            val newDocs = mutableListOf<ScrapedDocument>()
            val candidateUrls = mutableListOf<Pair<String, String>>()
            // Schneeball: Einzelnachweise der Wikipedia-Artikel und frei lesbare Volltexte der Fachliteratur
            val snowballUrls = mutableListOf<Pair<String, String>>()

            coroutineScope {
                val scholarJob = if (round == 1 && cfg.useScholar) async {
                    val sl = scholarLang(qLang)
                    runCatchingCancellable {
                        jScholarly(if (sl == null || sl == "en") englishQuery else currentQueries.first(), sl,
                            maxResults = if (detailed) 4 else 3, snowball = if (detailed) 3 else 2, apiKey = cfg.openAlexKey)
                    }.getOrNull()
                } else null
                val scholarWebJob = if (round == 1) async {
                    val english = qLang == null || qLang.code == "en"
                    runCatchingCancellable { scholarLinks(if (english) englishQuery else currentQueries.first(), qLang, citing = detailed) }
                        .getOrDefault(emptyList<Pair<String, String>>())
                } else null
                val apiJobs = if (round == 1) {
                    buildList {
                        // Englische Quellen (Wikipedia EN, arXiv) nur, wenn die Frage englisch ist oder die Sprache offen bleibt
                        val englishOk = qLang == null || qLang.code == "en"
                        if ((plan.useWikipedia || detailed) && cfg.useWikipedia) {
                            add(async { runCatchingCancellable { jWiki(currentQueries.first(), lang = qLang?.wiki ?: com.veritas.localresearch.i18n.I18n.code.let { if (it == "nb") "no" else it }, limit = 2) }.getOrDefault(emptyList()) })
                            if (qLang == null) add(async { runCatchingCancellable { jWiki(englishQuery, lang = "en", limit = 1) }.getOrDefault(emptyList()) })
                        }
                        if (englishOk && plan.useArxiv && cfg.useArxiv) {
                            add(async { runCatchingCancellable { jArxiv(englishQuery, maxResults = 2) }.getOrDefault(emptyList()) })
                        }
                    }
                } else {
                    emptyList()
                }

                val webSearchJobs = currentQueries.map { q ->
                    async { runCatchingCancellable { jSearch(q, maxResults = 4, lang = qLang) }.getOrDefault(emptyList()) }
                }

                apiJobs.awaitAll().flatten().forEach { doc ->
                    if (visitedUrls.add(doc.url)) { newDocs.add(doc); liveDoc(doc.url, doc) }
                }
                scholarJob?.await()?.let { s ->
                    s.docs.forEach { doc -> if (visitedUrls.add(doc.url)) { newDocs.add(doc); liveDoc(doc.url, doc) } }
                    snowballUrls.addAll(s.fullTexts.take(if (detailed) 3 else 2))
                }
                scholarWebJob?.await()?.let { gs ->
                    // Dieselbe Arbeit nicht zweimal: Kurzfassung aus OpenAlex und Verlagsseite aus Scholar
                    val known = newDocs.map { normTitle(it.title) }.toSet()
                    snowballUrls.addAll(gs.filter { normTitle(it.second) !in known }.take(if (detailed) 5 else 3))
                }
                if (round == 1 && cfg.useWikiRefs) {
                    val words = questionWords(question) + aspectQueries.flatMap { it.lowercase().split(NON_WORD) }.filter { it.length > 3 }
                    snowballUrls.addAll(wikiReferenceLinks(newDocs.filter { it.sourceType == SourceType.WIKIPEDIA }, words, visitedUrls)
                        .take(if (detailed) 8 else 4))
                }
                // Gegenstand mit eigenem Namen (Spiel, Produkt, Website): sein Wiki oder seine Dokumentation lesen
                if (round == 1) anchorOf(topicOf(question))?.let { a ->
                    val words = aspectQueries.flatMap { it.lowercase().split(NON_WORD) }.filter { it.length > 3 }.toSet()
                    newDocs.addAll(subjectSitePages(a, earlyResults.map { it.url to it.title }, qLang, visitedUrls, words,
                        limit = profile.pagesFirstRound * 2) { u, d -> liveDoc(u, d) })
                }

                // Ergebnisse abwechselnd je Suchanfrage einsammeln, damit jeder Teilaspekt Quellen bekommt
                val perQuery = (if (round == 1) listOf(earlyResults) else emptyList()) + webSearchJobs.awaitAll()
                val webResults = buildList {
                    val maxLen = perQuery.maxOfOrNull { it.size } ?: 0
                    for (i in 0 until maxLen) perQuery.forEach { list -> list.getOrNull(i)?.let { add(it) } }
                }
                for (r in webResults) {
                    if (r.url !in visitedUrls && candidateUrls.none { it.first == r.url }) {
                        candidateUrls.add(r.url to r.title)
                    }
                }
            }

            // Paralleles Scraping (max. 4 gleichzeitig via OkHttp+Jsoup Fast-Path, WebView nur als Fallback)
            // Schneeball-Quellen kommen zu den Suchtreffern dazu, statt ihnen Plaetze wegzunehmen
            if (snowballUrls.isNotEmpty()) Log.i("VeritasSnowball", snowballUrls.joinToString(" | ") { it.first })
            // Erst kuerzen, dann als besucht markieren: Treffer jenseits des Budgets bleiben fuer spaetere Runden offen
            val urlsToScrape = snowballUrls.distinctBy { it.first }.filter { visitedUrls.add(it.first) } + candidateUrls
                .filter { it.first !in visitedUrls }
                .take(if (round == 1) profile.pagesFirstRound else profile.pagesLaterRounds)
                .filter { visitedUrls.add(it.first) }

            if (urlsToScrape.isNotEmpty()) {
                val scrapeSemaphore = Semaphore(4)
                val completed = AtomicInteger(0)
                emit(round, "st_load", tr("d_load", urlsToScrape.size), args = listOf(0, urlsToScrape.size))

                val scrapedWebDocs = coroutineScope {
                    urlsToScrape.map { (url, title) ->
                        async {
                            scrapeSemaphore.withPermit {
                                val domain = HiddenWebScraper.extractDomain(url)
                                val doc = runCatchingCancellable { jPage(url, title) }.getOrNull()
                                liveDoc(url, doc)
                                val done = completed.incrementAndGet()
                                emit(round, "st_load", domain, args = listOf(done, urlsToScrape.size))
                                doc
                            }
                        }
                    }.awaitAll().filterNotNull()
                }
                newDocs.addAll(scrapedWebDocs.filterNot { isPortalPage(it) })
            }

            // === STUFE 3: Chunking & Hybrid-RAG-Indexierung (BM25 + Batched ONNX) ===
            // Seiten in fremder Sprache aussortieren; nur wenn dann fast nichts bleibt, bleiben sie drin
            if (qLang != null && newDocs.isNotEmpty()) {
                val sameLang = newDocs.filterNot { LanguageDetector.isOtherLanguage(it.title + " " + it.cleanText.take(3000), qLang) }
                if (sameLang.size >= 2 || retriever.totalChunks() > 0) {
                    newDocs.clear()
                    newDocs.addAll(sameLang)
                }
            }
            // Unterthemen aus den Abschnittsueberschriften der Wikipedia-Artikel (nach dem Vorbild von STORM, das
            // die Gliederungen verwandter Artikel nutzt); die Marker "== X ==" werden dabei zu normalen Zeilen.
            if (newDocs.any { it.sourceType == SourceType.WIKIPEDIA }) {
                val cleaned = newDocs.map { d ->
                    if (d.sourceType != SourceType.WIKIPEDIA) return@map d
                    val topic = d.title.removePrefix("Wikipedia: ").trim()
                    if (detailed) {
                        WIKI_HEADING.findAll(d.cleanText).map { it.groupValues[1].trim() }
                            .filter { h -> h.length in 4..60 && h.lowercase() !in GENERIC_HEADINGS }
                            .take(8)
                            .forEach { h -> subtopicQueries.add("$topic $h") }
                    }
                    d.copy(cleanText = WIKI_HEADING.replace(d.cleanText) { m -> m.groupValues[1].trim() + "\n" })
                }
                newDocs.clear()
                newDocs.addAll(cleaned)
            }
            if (newDocs.isNotEmpty()) {
                cachedFinalRanking = null
                totalScrapedDocs += newDocs.size
                newDocs.forEach { scrapedDomains.add(it.domain) }
                emit(round, "st_index", tr("d_index", newDocs.size))
                val chunks = newDocs.flatMap { chunker.chunkDocument(it) }
                retriever.indexChunks(chunks)
            } else if (round > 1 && retriever.totalChunks() > 0) {
                // Keine neuen Dokumente in Folgerunde gefunden -> weitere Runden sparen
                break
            }

            // Luecken-Check zwischen Runde 1 und Runde 2/3
            if (round < searchRounds) {
                val previewChunks = rankAcrossAspects()
                if (previewChunks.isNotEmpty()) {
                    cachedFinalRanking = previewChunks
                    emit(round, "st_gap", tr("d_gap"), args = listOf(round))
                    val gap = checkInformationGaps(question, previewChunks.take(6).map { it.chunk.rawText })
                    // Ausfuehrlich: noch nicht gesuchte Unterthemen kommen vor die Luecken-Anfragen des Modells
                    val pendingSubtopics = subtopicQueries.filter { q -> aspectQueries.none { it.equals(q, ignoreCase = true) } }
                    val nextQueries = (pendingSubtopics.take(4) + gap.followUpQueries)
                        .map { it.trim() }
                        .filter { it.isNotBlank() }
                        .filter { q -> currentQueries.none { it.equals(q, ignoreCase = true) } }
                        .distinct()
                        .take(if (detailed) 6 else 3)
                    if ((gap.sufficient && pendingSubtopics.isEmpty()) || nextQueries.isEmpty()) {
                        break
                    }
                    currentQueries = nextQueries
                    aspectQueries.addAll(nextQueries)
                }
            }
        }

        // Frage ohne erkennbare Sprache (kurz, viele Eigennamen): es gilt die Sprache der geladenen Quellen, sonst
        // schreibt das Modell in einer anderen Sprache als die Belege und jeder Satz faellt durch die Pruefung
        if (qLang == null && !docsOnly) sourcesLanguage()?.let { answerLanguage = it.name }

        // === Finale Kontext-Diaet: Top 8 Chunks (max. 2 pro Domain, Cross-Source-gewichtet) ===
        // Ueberblick: Abschnitte gleichmaessig ueber jedes Dokument verteilt statt nach Aehnlichkeit zur Frage
        val overviewPick = if (overview) overviewChunks(profile.finalChunks * 2, question) else null
        val topRankedSmall = if (overviewPick != null) {
            emit(executedRounds, "st_select", tr("d_select"))
            overviewPick
        } else cachedFinalRanking ?: run {
            emit(executedRounds, "st_retrieve", tr("d_retrieve", profile.finalChunks))
            rankAcrossAspects()
        }
        // Eigene Dokumente: statt des kleinen Suchabschnitts geht der ganze Absatz an das Modell (je Absatz einmal)
        topRanked = if (parentOf.isEmpty()) topRankedSmall else topRankedSmall
            .map { rc -> parentOf[rc.chunk.chunkId]?.let { rc.copy(chunk = it) } ?: rc }
            .distinctBy { it.chunk.chunkId }
            .take(maxOf(4, profile.finalChunks * 2 / 3))

        if (topRanked.isEmpty()) {
            onProgress(
                PipelineProgress(
                    currentRound = executedRounds.coerceAtMost(roundMax),
                    maxRounds = roundMax,
                    chapters = chapterMode,
                    stageTitle = tr("done"),
                    detail = tr("done_none"),
                    scrapedDomains = scrapedDomains.toList(),
                    chunkCount = retriever.totalChunks(),
                    isRunning = false
                )
            )
            return finish(ResearchReport(
                question = question,
                synthesizedAnswer = if (docsOnly) tr("ans_none_docs") else tr("ans_none_web"),
                verifiedClaims = emptyList(),
                rejectedClaimCount = 0,
                unverifiedNumbers = emptyList(),
                roundsExecuted = executedRounds,
                totalSourcesScraped = totalScrapedDocs,
                totalChunksIndexed = retriever.totalChunks(),
                usedChunks = emptyList()
            ))
        }

        // === STUFE 4a: Quote-First Fakten-Extraktion (striktes GBNF-JSON, Temp 0.0) ===
        emit(executedRounds, "st_extract", tr("d_extract"))
        // Absaetze sind fast doppelt so lang wie Webabschnitte: weniger je Durchgang, damit der Prompt in n_ctx passt
        val perPass = if (parentOf.isEmpty()) profile.chunksPerPass else maxOf(3, profile.chunksPerPass * 5 / 9)
        val passes = topRanked.map { it.chunk }.chunked(perPass)
        val rawClaims = passes.flatMapIndexed { i, group ->
            if (passes.size > 1) emit(executedRounds, "st_extract_n", tr("d_extract_n", group.size), args = listOf(i + 1, passes.size))
            extractClaimsWithQuotes(question, group, (profile.claimsPerPass + length.extraFacts / 2).coerceIn(3, 12)).claims
        }

        // === STUFE 5a: Deterministische Quote- & Cross-Source-Verifikation VOR Synthese ===
        emit(executedRounds, "st_verify", tr("d_verify"))
        val chunkMap = topRanked.associate { it.chunk.chunkId to it.chunk }
        val firstPass = verifier.verifyClaims(
            rawClaims = rawClaims,
            chunkMap = chunkMap,
            allIndexedChunks = retriever.getAllChunks(),
            sameTopicThreshold = retriever.sameTopicThreshold
        )
        firstPass.rejections.forEach { Log.i("VeritasReject", it.take(400)) }
        liveClaims(firstPass.verifiedClaims, firstPass.rejections)
        // Liefert das Modell zu wenig Brauchbares, kommen die am besten passenden Quellsaetze woertlich dazu
        // (vom Reranker gegen die Frage bewertet). Woertliche Saetze koennen nichts erfinden.
        // Hauptthema der Frage: Fakten zaehlen nur aus Quellen, die es behandeln (bei "Solarstrom und Solarspeicher …" muss
        // die Seite Solarstrom oder Solarspeicher nennen; ein Kapitel ueber "rechtliche Hürden" im Allgemeinen nicht)
        // Eigene Dokumente hat der Nutzer selbst gewaehlt: dort entfaellt der Themencheck
        val family = if (!docsOnly && answerLanguage == LanguageDetector.GERMAN.name) TopicHeuristics.topicFamily(question) else emptyList()
        val allChunks = retriever.getAllChunks()
        val docWords = if (family.isEmpty()) emptyMap() else allChunks.groupBy { it.url }
            .mapValues { (_, cs) -> cs.joinToString(" ") { "${it.title} ${it.rawText}" }.lowercase() }
        // Thema im Abschnitt selbst oder im Seitentitel genannt, oder mehrfach auf der Seite (ein Nebensatz reicht nicht)
        fun chunkAboutTopic(c: TextChunk): Boolean {
            if (family.isEmpty()) return true
            if (TopicHeuristics.mentions(family, "${c.title} ${c.rawText}".lowercase()) > 0) return true
            return TopicHeuristics.mentions(family, docWords[c.url].orEmpty()) >= 3
        }
        // Fakt: das Thema steht in der Aussage selbst oder im Seitentitel, oder die Seite behandelt es mehrfach.
        // Ein Abschnitt, der das Thema nur nebenbei nennt (eine Aufzählung "Wind-, Wasser- und Solarstrom" auf einer Seite über Netze), reicht nicht.
        fun aboutTopic(vc: VerifiedClaim): Boolean {
            if (family.isEmpty()) return true
            if (TopicHeuristics.mentions(family, "${vc.claim} ${vc.exactQuote} ${vc.chunk.title}".lowercase()) > 0) return true
            return TopicHeuristics.mentions(family, docWords[vc.chunk.url].orEmpty()) >= 3
        }

        val minFacts = if (length.words > 0) length.factTarget else (3 + maxRounds + length.extraFacts).coerceAtLeast(2)
        val usableFirst = firstPass.verifiedClaims.count(::aboutTopic)
        val combined = if (usableFirst >= minFacts) firstPass else {
            emit(executedRounds, "st_verify", tr("d_verify_add"))
            // Quellsaetze aus den besten Abschnitten zum Hauptthema, danach aus allen weiteren geladenen dazu
            val pool = (topRanked.map { it.chunk } + allChunks).distinctBy { it.chunkId }
            val onTopicPool = pool.filter(::chunkAboutTopic).let { if (it.size >= 3) it else pool }
            val extra = extractiveClaims(topicOf(question), onTopicPool, minFacts + 2 - usableFirst,
                firstPass.verifiedClaims.map { it.exactQuote })
            if (extra.isEmpty()) firstPass else {
                val mergedChunkMap = chunkMap + onTopicPool.associateBy { it.chunkId }
                val merged = verifier.verifyClaims(
                    rawClaims = rawClaims + extra,
                    chunkMap = mergedChunkMap,
                    allIndexedChunks = retriever.getAllChunks(),
                    sameTopicThreshold = retriever.sameTopicThreshold
                )
                merged.copy(rejectedCount = firstPass.rejectedCount)
            }
        }
        // Themenfremdes raus: ein Fakt muss mindestens einen Suchbegriff der Frage enthalten und zum Hauptthema gehoeren
        val wordOk = if (docsOnly) combined.verifiedClaims
            else combined.verifiedClaims.filter { questionWordHits(question, "${it.claim} ${it.exactQuote}") >= 1 }
        val topicOk = wordOk.filter(::aboutTopic)
        (wordOk - topicOk.toSet()).forEach { Log.i("VeritasReject", "Quelle ohne Hauptthema $family: ${it.chunk.url}") }
        // Sicherung: bleibt durch den Themencheck fast nichts, war das Hauptthema falsch erkannt
        val onTopic = if (topicOk.size >= 3 || topicOk.size * 2 >= wordOk.size) topicOk else wordOk
        onTopic.size.let { n -> if (n < combined.verifiedClaims.size) Log.i("VeritasReject", "themenfremd: ${combined.verifiedClaims.size - n}") }
        verification = combined.copy(
            verifiedClaims = onTopic.mapIndexed { i, vc -> vc.copy(citationIndex = i + 1) },
            rejectedCount = combined.rejectedCount + (combined.verifiedClaims.size - onTopic.size)
        )
        }

        if (verification.verifiedClaims.isEmpty()) {
            val fallbackMsg = if (docsOnly) tr("ans_noquote_docs") else tr("ans_noquote_web")
            onStreamToken(fallbackMsg)
            onProgress(
                PipelineProgress(
                    currentRound = executedRounds.coerceAtMost(roundMax),
                    maxRounds = roundMax,
                    chapters = chapterMode,
                    stageTitle = tr("done_zero"),
                    detail = tr("done_zero_d", verification.rejectedCount),
                    scrapedDomains = scrapedDomains.toList(),
                    chunkCount = retriever.totalChunks(),
                    verifiedClaimsCount = 0,
                    rejectedClaimsCount = verification.rejectedCount,
                    isRunning = false
                )
            )
            return finish(ResearchReport(
                question = question,
                synthesizedAnswer = fallbackMsg,
                verifiedClaims = emptyList(),
                rejectedClaimCount = verification.rejectedCount,
                unverifiedNumbers = emptyList(),
                roundsExecuted = executedRounds,
                totalSourcesScraped = totalScrapedDocs,
                totalChunksIndexed = retriever.totalChunks(),
                usedChunks = topRanked
            ))
        }

        // === STUFE 4b: Synthese ausschliesslich aus geprueften Fakten ===
        emit(
            executedRounds,
            "st_synth",
            tr("d_synth", verification.verifiedClaims.size),
            verified = verification.verifiedClaims.size,
            rejected = verification.rejectedCount
        )
        // Geplante Recherche: Kapitel fuer Kapitel aus den dort gesammelten Fakten.
        // Sonst ab Standard-Tiefe und genug Fakten: erst Gliederung, dann Abschnitt fuer Abschnitt
        // Geplante Recherche: die Kapitel sind schon waehrend der Suche geschrieben worden
        val rawAnswer = (if (planned) plannedText else if (length.outline && verification.verifiedClaims.size >= 4 && (maxRounds >= 2 || length.detailed || length.words > 0)) {
            emit(executedRounds, "st_outline", tr("d_outline", verification.verifiedClaims.size),
                verified = verification.verifiedClaims.size, rejected = verification.rejectedCount)
            outlineAndWrite(
                question, verification.verifiedClaims, synthesisTokens,
                onSection = { i, n ->
                    emit(executedRounds, "st_write", tr("d_write"),
                        verified = verification.verifiedClaims.size, rejected = verification.rejectedCount, args = listOf(i, n))
                },
                onStreamToken = onStreamToken
            )
        } else null)?.let { MARKER_ECHO.replace(it, "") } ?: MARKER_ECHO.replace(synthesizeAnswer(question, verification.verifiedClaims, synthesisTokens, onStreamToken), "")

        // === STUFE 5b: Deterministischer Zahlen-, Datums- & Zitat-Post-Check ===
        emit(
            executedRounds,
            "st_check",
            tr("d_check"),
            verified = verification.verifiedClaims.size,
            rejected = verification.rejectedCount
        )
        // Jeder Satz muss sich auf einen geprueften Fakt stuetzen; erfundene Saetze und Zitate fliegen raus
        // Kleine Modelle (bis etwa 2B) zerlegen beim Umformulieren oft Satzbau und Sinn: fuer sie gilt eine strengere
        // Wortlautgrenze, ab 3B duerfen Saetze freier formuliert sein. Unbekannte Groesse liegt dazwischen.
        if (planned) Log.i("VeritasPlan", "Rohtext ${rawAnswer.length} Zeichen, ${rawAnswer.lines().count { it.startsWith("## ") }} Überschriften")
        val minShare = wordingThreshold(llama.loadedModelName.orEmpty())
        val verbatim = minShare >= 0.6f
        val groundedAnswer = verifier.groundAnswer(
            verifier.sanitizeCitations(rawAnswer, verification.verifiedClaims.size),
            verification.verifiedClaims,
            extraVocab = question,
            onDrop = { Log.i("VeritasReject", "Antwortsatz: ${it.take(300)}") },
            minShare = minShare
        ).let { text ->
            // Gepruefte Fakten, die das Modell beim Schreiben ausgelassen hat, gehen nicht verloren. Was inhaltlich
            // schon dasteht, kommt nicht doppelt; bei gegliederten Antworten steht der Rest unter eigener Ueberschrift.
            val cited = Regex("\\[(\\d+)]").findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.toSet()
            val missing = verifier.appendixSentences(text,
                verifier.notYetCovered(text, verification.verifiedClaims.filter { it.citationIndex !in cited }), verbatim)
            if (missing.isEmpty() || length.short) text
            else {
                val title = if (germanPrompts) "Weitere Befunde" else "Further findings"
                val heading = if (text.lines().any { it.startsWith("## ") }) "## $title\n" else ""
                text + "\n\n" + heading + missing.joinToString(" ")
            }
        }
        // Nur Quellen auffuehren, die in der Antwort auch vorkommen; Nummern in Reihenfolge des Auftretens
        val (citedAnswer, usedClaims) = verifier.keepCitedOnly(
            verifier.sanitizeCitations(groundedAnswer, verification.verifiedClaims.size),
            verification.verifiedClaims
        )
        // Ueberschriften ohne "## " im Text, ihre Positionen gehen getrennt an die Anzeige
        val headingRanges = ArrayList<IntRange>()
        val sanitizedAnswer = buildString {
            citedAnswer.lines().forEachIndexed { i, line ->
                if (i > 0) append('\n')
                if (line.startsWith("## ")) {
                    val title = line.removePrefix("## ").trim()
                    headingRanges.add(length until length + title.length)
                    append(title)
                } else append(line)
            }
        }
        val unverifiedNumbers = verifier.detectUnverifiedNumbers(sanitizedAnswer, usedClaims)

        onProgress(
            PipelineProgress(
                currentRound = executedRounds.coerceAtMost(roundMax),
                maxRounds = roundMax,
                chapters = chapterMode,
                stageTitle = tr("done_verified"),
                detail = tr("done_verified_d", usedClaims.size, unverifiedNumbers.size),
                scrapedDomains = scrapedDomains.toList(),
                chunkCount = retriever.totalChunks(),
                verifiedClaimsCount = usedClaims.size,
                rejectedClaimsCount = verification.rejectedCount,
                isRunning = false
            )
        )

        return finish(ResearchReport(
            question = question,
            synthesizedAnswer = sanitizedAnswer,
            verifiedClaims = usedClaims,
            rejectedClaimCount = verification.rejectedCount,
            unverifiedNumbers = unverifiedNumbers,
            roundsExecuted = executedRounds,
            totalSourcesScraped = totalScrapedDocs,
            totalChunksIndexed = retriever.totalChunks(),
            usedChunks = topRanked,
            headingRanges = headingRanges,
            wordTarget = length.words
        ))
    }

    /** Haeufigste Schrift der Buchstaben, ausser Latein (null: lateinisch oder ohne Buchstaben). */
    private fun dominantScript(s: String): Character.UnicodeScript? =
        s.filter { it.isLetter() }.map { Character.UnicodeScript.of(it.code) }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            ?.takeIf { it != Character.UnicodeScript.LATIN && it != Character.UnicodeScript.COMMON }

    private suspend fun planQueries(question: String, maxQueries: Int, detailed: Boolean = false, forDocs: Boolean = false): QueryPlanDto {
        val sys = if (forDocs) "Du bist ein präziser Such-Planer für Fachtexte. Die Antwort wird in einem Dokument (z. B. Lehrbuch, Skript, Bericht) " +
            "gesucht. Formuliere 2 bis $maxQueries kurze Suchanfragen (queries), mit denen sich die passende Textstelle findet: die Fachbegriffe " +
            "der Frage, ihre gängigen Synonyme und die Unterbegriffe, mit denen ein Lehrbuch das Thema erklärt (z. B. zu Photosynthese: " +
            "Lichtreaktion, Calvin-Zyklus, Chlorophyll). Keine Anfragen zu aktuellem Stand, Studien oder Praxisbeispielen, wenn die Frage nicht " +
            "danach fragt. Formuliere auf ${langName()}, dazu 1 kurze englische Suchanfrage (en_query). Antworte ausschließlich als JSON."
        else "Du bist ein präziser Such-Planer. Zerlege die Nutzerfrage in ihre Teilaspekte und formuliere für jeden Teilaspekt eine eigene kurze Web-Suchanfrage (queries, 2 bis $maxQueries Stück, keine Wiederholungen, Fachbegriffe verwenden). Bei Fragen nach Stand, Einflüssen, Ursachen oder Vergleichen deckt jede Anfrage einen anderen Aspekt ab (z. B. aktueller Stand, Einflussfaktoren, Studien, Praxisbeispiele, Probleme). Lass den Arbeitsauftrag der Frage weg („schreibe eine Analyse“, „erkläre“) und suche nach dem Gegenstand selbst. Nennt die Frage ein bestimmtes Produkt, Spiel, Ort, Person oder Organisation, enthält jede Anfrage diesen Namen. Formuliere alle queries auf ${langName()}, in der Sprache der Frage, nicht übersetzt. Dazu 1 kurze englische Suchanfrage (en_query) für Wikipedia EN / arXiv. Antworte ausschließlich als JSON." +
            (if (detailed) " Die Antwort soll ausführlich wie eine wissenschaftliche Arbeit werden: Hänge an die queries zusätzlich bis zu 4 Anfragen zu Unterthemen und Teilgebieten an, die zum Thema gehören, auch wenn die Frage sie nicht nennt (z. B. zu Solarenergie: Photovoltaik, Stromspeicher, Netzeinspeisung, Förderung)." else "")
        val sysEn = if (forDocs) "You are a precise search planner for documents. The answer is searched in a document (textbook, lecture notes, report). " +
            "Write 2 to $maxQueries short search queries (queries) that find the matching passage: the technical terms of the question, their common " +
            "synonyms and the sub-terms a textbook uses to explain the topic. Write them in ${langName()}, plus 1 short English search query (en_query). " +
            "Answer only as JSON."
        else "You are a precise search planner. Split the question into its aspects and write one short web search query for each aspect " +
            "(queries, 2 to $maxQueries, no repetitions, use technical terms). Search for the subject itself: leave out the task wording of the " +
            "question (\"write an analysis\", \"explain\"). If the question names a specific product, game, place, person or organisation, every " +
            "query contains that name. Write all queries in ${langName()}, plus 1 short English search query (en_query) for Wikipedia and arXiv. " +
            "Answer only as JSON." +
            (if (detailed) " The answer will be long like a scientific paper: add up to 4 more queries on sub-topics of the subject, even if the question does not name them." else "")
        val usr = if (germanPrompts) "Nutzerfrage: $question\nEntscheide außerdem, ob Wikipedia (Fakten/Überblick) und arXiv (Wissenschaft/Forschung) sinnvoll sind."
            else "Question: $question\nAlso decide whether Wikipedia (facts, overview) and arXiv (science, research) are useful."
        val out = gen(
            systemPrompt = if (germanPrompts) sys else sysEn,
            userPrompt = usr,
            gbnfGrammar = GbnfGrammars.QUERY_PLAN,
            temperature = 0.05f,
            maxTokens = 60 + 30 * maxQueries + (if (detailed) 120 else 0)
        )
        val plan = runCatching { json.decodeFromString<QueryPlanDto>(out) }
            .getOrDefault(QueryPlanDto(queries = listOf(question), englishQuery = question, useWikipedia = true, useArxiv = false))
            // Leere Liste (kam bei chinesischen Fragen vor): dann die Frage selbst als Suchanfrage
            .let { p -> if (p.queries.none { it.isNotBlank() }) p.copy(queries = listOf(question.trim())) else p }
        android.util.Log.i("VeritasPlan", "Anfragen: ${plan.queries} | en: ${plan.englishQuery}")
        return plan
    }

    /** Zwei bis drei Saetze, wie ein Lehrbuch die Frage beantworten wuerde (nur fuer die Suche). */
    private suspend fun hypotheticalPassage(question: String): String? {
        val sys = if (germanPrompts) "Schreibe auf $answerLanguage zwei bis drei sachliche Sätze, wie ein Lehrbuch oder Handbuch die Frage beantworten " +
            "würde, mit den Fachbegriffen, Paragraphen und Zahlen, die dort typischerweise stehen. Keine Einleitung, keine Rückfrage."
            else "Write two or three factual sentences in ${langName()} the way a textbook or handbook would answer the question, with the " +
            "technical terms, sections and numbers that typically appear there. No introduction, no follow-up question."
        val out = gen(systemPrompt = sys, userPrompt = question, temperature = 0.05f, maxTokens = 110)
            .replace(Regex("\\s+"), " ").trim()
        return out.takeIf { it.length >= 40 }?.take(600)
    }

    private suspend fun checkInformationGaps(question: String, snippets: List<String>): GapCheckDto {
        val sys = if (germanPrompts) "Du prüfst, ob die bisherigen Textauszüge ausreichen, um die Nutzerfrage präzise zu beantworten. Antworte strikt als JSON."
            else "You check whether the excerpts so far are enough to answer the question precisely. Write follow-up queries in ${langName()}. Answer strictly as JSON."
        val context = snippets.take(6).mapIndexed { i, s -> "[$i] ${s.take(300)}" }.joinToString("\n")
        val usr = if (germanPrompts) "Frage: $question\n\nBisherige Auszüge:\n$context\n\nDeckt das alle Teilaspekte der Frage ab? Nenne fehlende Aspekte als neue Suchanfragen. Setze sufficient=true nur, wenn wirklich jeder Teilaspekt belegt ist."
            else "Question: $question\n\nExcerpts so far:\n$context\n\nDo they cover every aspect of the question? Name missing aspects as new search queries. Set sufficient=true only if every aspect is really covered."
        val out = gen(
            systemPrompt = sys,
            userPrompt = usr,
            gbnfGrammar = GbnfGrammars.GAP_CHECK,
            temperature = 0.05f,
            maxTokens = 120
        )
        return runCatching { json.decodeFromString<GapCheckDto>(out) }
            .getOrDefault(GapCheckDto(sufficient = true))
    }

    private suspend fun extractClaimsWithQuotes(
        question: String,
        chunks: List<TextChunk>,
        maxClaims: Int
    ): ClaimExtractionDto {
        val sys = """
            Du bist ein strenger Fakten-Extraktor.
            Regeln:
            1. Extrahiere NUR Aussagen, die direkt zur Beantwortung der Frage beitragen.
            2. Jede Aussage MUSS eine kurze, wörtliche, unveränderte Belegstelle (exact_quote, ca. 8–20 Wörter) exakt aus dem zugehörigen chunk_id enthalten.
            3. Erfinde KEINE Zahlen, Daten oder Fakten. Wenn ein Chunk nichts Relevantes enthält, ignoriere ihn.
            3a. Schreibe die Aussage (claim) in der Sprache des Chunks, nicht übersetzt. Sie gibt nur wieder, was im Zitat steht. Füge keine Begriffe aus der Frage hinzu, die im Chunk nicht vorkommen (z. B. ein Land oder eine Organisation, von der der Chunk nicht spricht).
            4. Gib maximal $maxClaims präzise Claims als kompaktes JSON zurück, möglichst aus verschiedenen Chunks und zu verschiedenen Teilaspekten der Frage.
        """.trimIndent() + (if (overview) "\n5. Die Frage verlangt einen Überblick: Extrahiere die zentralen Aussagen der Texte (Thema, Kernthesen, Ergebnisse, Begriffe), keine Nebensächlichkeiten." else "")
        val sysEn = """
            You are a strict fact extractor.
            Rules:
            1. Extract ONLY statements that directly help answer the question. Prefer specific details (names, numbers, versions, mechanisms) over general statements.
            2. Every statement MUST include a short, verbatim, unchanged quote (exact_quote, about 8 to 20 words) copied exactly from its chunk_id.
            3. Do NOT invent numbers, dates or facts. Ignore chunks without relevant content.
            3a. Write the statement (claim) in the language of the chunk, not translated. It only restates what the quote says. Do not add terms from the question that the chunk does not contain.
            4. Return at most $maxClaims precise claims as compact JSON, preferably from different chunks and on different aspects of the question.
        """.trimIndent() + (if (overview) "\n5. The question asks for an overview: extract the central statements of the texts (topic, main theses, results, terms), nothing minor." else "")

        val chunksBlock = chunks.joinToString("\n\n") { c ->
            "CHUNK_ID=${c.chunkId} | QUELLE=${c.domain} | TITEL=${c.titleWithSection}\n${c.rawText}"
        }
        val usr = if (germanPrompts) "Frage: $question\n\nQuellen-Chunks:\n$chunksBlock" else "Question: $question\n\nSource chunks:\n$chunksBlock"

        val out = gen(
            systemPrompt = if (germanPrompts) sys else sysEn,
            userPrompt = usr,
            gbnfGrammar = GbnfGrammars.CLAIM_EXTRACTION,
            temperature = 0.0f,
            maxTokens = 90 * maxClaims
        )
        return runCatching { json.decodeFromString<ClaimExtractionDto>(out) }
            .getOrDefault(ClaimExtractionDto())
    }

    private suspend fun synthesizeAnswer(
        question: String,
        verifiedClaims: List<VerifiedClaim>,
        maxTokens: Int,
        onStreamToken: (String) -> Unit
    ): String {
        val sys = """
            Du schreibst eine präzise, gut strukturierte Antwort auf ${langName()} ausschließlich auf Basis der gelieferten GEPRÜFTEN FAKTEN.
            Harte Regeln:
            - Verwende KEIN eigenes Vorwissen und erfinde KEINE neuen Zahlen, Jahreszahlen oder Details.
            - Setze hinter jede Aussage die passende Quellennummer einzeln im Format [1] [2] (nicht [1, 2]).
            - Priorisiere Fakten, die als „mehrfach belegt“ markiert sind.
            - Schreibe keine Zitate ab und keine Kennzeichnungen wie „Quelle“ oder „Beleg“, nur deine Sätze mit Nummern.
            - Nutze ALLE gelieferten Fakten, die zur Frage passen, und lasse keinen Teilaspekt der Frage aus.
            ${if (length.short) "- Antworte knapp in einem Absatz mit ${length.sentences} Sätzen, ohne Überschriften." else "- Gliedere bei mehreren Teilaspekten in Abschnitte mit kurzen Überschriften (z. B. Stand, Einflussfaktoren, Beispiele, offene Punkte)."}
            - Fehlen Belege zu einem Teilaspekt, schreibe das ausdrücklich, statt Wissen zu ergänzen.
            - Bleibe sachlich und vollständig, ohne Füllsätze.
        """.trimIndent()

        val sysEn = """
            You write a precise, well-structured answer in ${langName()}, based only on the VERIFIED FACTS provided.
            Hard rules:
            - Use NO prior knowledge and invent NO new numbers, years or details.
            - Put the matching source number after every statement, one at a time: [1] [2] (not [1, 2]).
            - Prefer facts marked as "confirmed by several sources".
            - Do not copy quotes and do not write labels such as "source" or "evidence", only your sentences with numbers.
            - Use ALL facts that fit the question and leave out no aspect of the question.
            - Be specific: keep names, numbers and details from the facts, no generic filler.
            ${if (length.short) "- Answer briefly in one paragraph of ${length.sentencesFor(false)} sentences, without headings." else "- With several aspects, split into sections with short headings in ${langName()}."}
            - If an aspect has no evidence, say so instead of adding knowledge.
            - Write every word, including headings, in ${langName()}.
        """.trimIndent()
        val factsBlock = verifiedClaims.joinToString("\n") { vc -> factLine(vc) }
        val usr = if (germanPrompts) "Frage: $question\n\nGEPRÜFTE FAKTEN:\n$factsBlock\n\nFormuliere jetzt die Antwort mit Inline-Zitaten [1] [2]:"
            else "Question: $question\n\nVERIFIED FACTS:\n$factsBlock\n\nWrite the answer now with inline citations [1] [2]:"

        return gen(
            systemPrompt = if (germanPrompts) sys else sysEn,
            userPrompt = usr,
            gbnfGrammar = null,
            temperature = 0.1f,
            // Ohne Gliederung schreibt das Modell alles in einem Zug: innerhalb des Kontextfensters bleiben
            maxTokens = maxTokens.coerceAtMost(2500),
            onToken = onStreamToken
        )
    }

    /**
     * Waehlt woertliche Saetze aus den besten Abschnitten als Fakten: Saetze mit 8 bis 45 Woertern, vom
     * Cross-Encoder gegen die Frage bewertet (ohne Reranker nach Wortueberlappung), hoechstens zwei je Domain.
     */
    private suspend fun extractiveClaims(
        question: String,
        chunks: List<TextChunk>,
        want: Int,
        alreadyQuoted: List<String>,
        /** Nur Saetze, die hoechstens so weit hinter dem besten liegen (Reranker-Bewertung); null = keine Grenze. */
        margin: Float? = null,
        /** Geplante Recherche: ein Suchbegriff je Satz genuegt, keine Grenze je Website (der Reranker waehlt). */
        loose: Boolean = false,
        /**
         * Geplante Recherche: Woerter des Kapitels (ohne die Suchbegriffe der Frage). Saetze, die eines davon nennen
         * (oder deren Seitentitel), kommen zuerst; Saetze, die nur das Thema der Frage nennen, fuellen hoechstens ein
         * Drittel auf. Das erste Kapitel (Einordnung) bekommt keine solche Liste.
         */
        focusWords: Set<String>? = null
    ): List<com.veritas.localresearch.domain.RawClaimDto> {
        if (want <= 0) return emptyList()
        // Nur Saetze mit genug Suchbegriffen der Frage
        val qWords = questionWords(question)
        val need = if (overview || crossLang) 0 else if (loose) 1 else if (qWords.size >= 3) 2 else 1
        val candidates = chunks.flatMap { c ->
            val joined = com.veritas.localresearch.verification.joinSoftBreaks(c.rawText)
            val pieces = joined.split(SENTENCE_END).map { it.trim() }
            // Letztes Stueck eines mitten im Satz getrennten Abschnitts ist kein ganzer Satz
            val usable = if (com.veritas.localresearch.verification.endsMidSentence(joined)) pieces.dropLast(1) else pieces
            usable
                .filter { s ->
                    val n = s.split(SPACES).size.let { if (it < 3) s.length / 2 else it }
                    n in 8..45 && s.count(Char::isLetter) > s.length / 2 &&
                        !NOT_A_STATEMENT.containsMatchIn(s) && !OPEN_FRAGMENT.containsMatchIn(s) && !isBoilerplate(s) &&
                        s.first().isLetter() && !s.first().isLowerCase() && !s.endsWith("?") && !s.endsWith("？") &&
                        // Seiten eines Wikis zum Gegenstand: der Reranker waehlt, ein Suchwort im Satz ist keine Pflicht
                        (qWords.isEmpty() || onSubjectSite(c.url) || questionWordHits(question, s) >= need) &&
                        alreadyQuoted.none { q -> q.contains(s) || s.contains(q) }
                }
                .map { c to it }
        }.distinctBy { it.second }.take(if (length.words > 0) 200 else 80)
        if (candidates.isEmpty()) return emptyList()
        // Reranker nur, wenn er bereit ist und in den Einstellungen nicht abgeschaltet wurde
        val rr = reranker?.takeIf { it.isReady && settings.current.useReranker }
        val scores: FloatArray = (if (rr != null) rr.score(question, candidates.map { it.second }) else null)
            ?: run {
                val qWords = question.lowercase().split(NON_WORD).filter { it.length > 3 }.map { it.take(5) }.toSet()
                FloatArray(candidates.size) { i ->
                    candidates[i].second.lowercase().split(NON_WORD).count { it.length > 3 && it.take(5) in qWords }.toFloat()
                }
            }
        val perDomain = HashMap<String, Int>()
        val floor = if (margin != null && rr != null) (scores.maxOrNull() ?: 0f) - margin else Float.NEGATIVE_INFINITY
        return candidates.indices.sortedByDescending { scores[it] }
            .filter { i -> scores[i] >= floor }
            .let { order ->
                // Kapitelwoerter zuerst; Saetze ohne Kapitelwort fuellen hoechstens die Haelfte auf
                if (focusWords.isNullOrEmpty()) order else {
                    fun onChapter(i: Int) = onSubjectSite(candidates[i].first.url) ||
                        "${candidates[i].second} ${candidates[i].first.titleWithSection}".lowercase().split(NON_WORD)
                            .any { w -> w.length > 3 && focusWords.any { f -> sameWord(f, w) } }
                    val (hit, rest) = order.partition(::onChapter)
                    hit + rest.take((want / 3).coerceAtLeast(1))
                }
            }
            .filter { i ->
                val d = candidates[i].first.domain
                val ok = docsOnly || loose || (perDomain[d] ?: 0) < (if (length.detailed) 3 else 2) + length.words / 1000
                if (ok) perDomain[d] = (perDomain[d] ?: 0) + 1
                ok
            }
            .take(want)
            .map { i ->
                val (c, s) = candidates[i]
                com.veritas.localresearch.domain.RawClaimDto(claim = s, exactQuote = s, chunkId = c.chunkId)
            }
    }

    @kotlinx.serialization.Serializable
    private data class QuestionsDto(val questions: List<String> = emptyList())

    /**
     * Ueberblick beim Import: eine kurze, zitatgepruefte Zusammenfassung (derselbe Weg wie jede Ueberblicksfrage,
     * ohne Quellennummern) und Fragevorschlaege. Die Fragen sind keine Aussagen ueber das Dokument und brauchen
     * daher keine Pruefung.
     */
    suspend fun sourceGuide(doc: LocalDoc, docStore: LocalDocumentStore, onProgress: (PipelineProgress) -> Unit): Pair<String, List<String>> {
        val text = docStore.text(doc.id)
        val lang = LanguageDetector.detect(text.take(4000))
        val german = lang == LanguageDetector.GERMAN || (lang == null && I18n.code == "de")
        val q = if (german) "Worum geht es in dem Dokument?" else "What is this document about?"
        val report = runResearch(q, maxRounds = 1, onProgress = onProgress, onStreamToken = {}, docs = listOf(doc),
            docStore = docStore, useWeb = false, lengthOverride = AnswerLength.SHORT)
        val summary = if (report.verifiedClaims.isEmpty()) "" else report.synthesizedAnswer
            .replace(Regex("\\s*\\[\\d+]"), "").lines().joinToString(" ") { it.trim() }.replace(Regex("\\s{2,}"), " ").trim()
        onProgress(PipelineProgress(stageTitle = tr("guide_q"), detail = doc.title, isRunning = true))
        val sample = overviewChunks(6).orEmpty().joinToString("\n\n") { it.chunk.rawText }.take(3500)
        val language = if (german) (lang?.name ?: "Deutsch") else (lang?.englishName ?: "English")
        val sys = if (german) {
            "Du schlägst Fragen zu einem Dokument vor. Formuliere 4 kurze, konkrete Fragen auf $language, die sich mit dem Text " +
                "beantworten lassen, zu verschiedenen Teilen des Dokuments. Keine Ja-Nein-Fragen. Antworte ausschließlich als JSON."
        } else {
            "You suggest questions about a document. Formulate 4 short, specific questions in $language that can be answered from the text, " +
                "covering different parts of the document. No yes/no questions. Answer only as JSON."
        }
        val usr = if (german) "Titel: ${doc.title}\n\nAuszüge:\n$sample" else "Title: ${doc.title}\n\nExcerpts:\n$sample"
        val out = gen(sys, usr, GbnfGrammars.QUESTIONS, temperature = 0.2f, maxTokens = 200)
        val questions = runCatching { json.decodeFromString<QuestionsDto>(out).questions }.getOrDefault(emptyList())
            .map { it.trim() }
            .filter { it.length in 8..160 && (it.endsWith("?") || it.endsWith("？") || it.endsWith("؟")) }
            .distinct().take(4)
        return summary to questions
    }

    /** Je Dokument gleich viele Abschnitte, gleichmaessig vom Anfang bis zum Ende verteilt. */
    /**
     * Ueberblick: Abschnitte gleichmaessig ueber jedes Dokument. Nennt die Frage ein Kapitel ("Kapitel 3") oder ein
     * Thema aus den Ueberschriften, nur aus diesen Kapiteln. Nennt sie ein Thema, das keine Ueberschrift traegt, und
     * ist das Dokument gross, null: dann sucht die normale Auswahl die passenden Stellen.
     */
    private fun overviewChunks(total: Int, question: String = ""): List<RankedChunk>? {
        var byDoc = retriever.getAllChunks().groupBy { it.url }.values.toList()
        if (byDoc.isEmpty()) return emptyList()
        if (question.isNotBlank()) {
            val num = CHAPTER_REF.find(question)?.groupValues?.get(1)
            val topic = questionWords(question).filter { w -> !OVERVIEW.containsMatchIn(w) && w !in OVERVIEW_FILLER }
            fun inScope(c: TextChunk): Boolean {
                val s = c.section.lowercase()
                if (s.isEmpty()) return false
                if (num != null) return s.split(" › ").any { part ->
                    part.startsWith("$num ") || part.startsWith("$num.") || Regex("^(?:kapitel|teil|abschnitt|chapter|part|section|lektion|unit)\\s+$num\\b").containsMatchIn(part)
                }
                val words = s.split(NON_WORD).filter { it.length > 4 }
                return topic.any { q -> words.any { w -> sameWord(q, w) } }
            }
            if (num != null || topic.isNotEmpty()) {
                val scoped = byDoc.map { cs -> cs.filter(::inScope) }.filter { it.isNotEmpty() }
                if (scoped.isNotEmpty()) byDoc = scoped
                else if (topic.isNotEmpty() && byDoc.sumOf { it.size } > 400) return null
            }
        }
        val per = ((total + byDoc.size - 1) / byDoc.size).coerceAtLeast(2)
        return byDoc.flatMap { cs ->
            if (cs.size <= per) cs
            else (0 until per).map { k -> cs[(k.toLong() * (cs.size - 1) / (per - 1)).toInt()] }.distinctBy { it.chunkId }
        }.map { RankedChunk(it, null, 0f, 0, 0f) }
    }

    private fun questionWords(question: String): Set<String> {
        val raw = topicOf(question)
        val out = LinkedHashSet<String>()
        for (tok in raw.split(NON_WORD)) {
            if (tok.isEmpty()) continue
            if (tok.any(::isUnspacedChar)) {
                val chars = tok.filter(::isUnspacedChar)
                for (i in 0 until (chars.length - 1)) out.add(chars.substring(i, i + 2))
                continue
            }
            val low = tok.lowercase()
            if (low in QUESTION_FILLER) continue
            val isShortKey = tok.length in 2..4 && (
                (tok.all { it.isUpperCase() || it.isDigit() } && tok.any(Char::isLetter)) ||
                    (tok.any(Char::isLetter) && tok.any(Char::isDigit))
                )
            if (low.length > 4 || isShortKey) out.add(low)
        }
        return out
    }

    /**
     * Zahl der verschiedenen Woerter in [text], die zu einem Suchbegriff der Frage passen: gleicher Wortanfang
     * (Beugungen), Teil eines Kompositums ("Speicher" in "Solarspeicher") oder Zeichen-Bigramme bei CJK/Thai.
     * Leere Frage-Wortliste zaehlt als Treffer.
     */
    private fun questionWordHits(question: String, text: String): Int {
        val qWords = questionWords(question)
        if (qWords.isEmpty()) return Int.MAX_VALUE
        if (qWords.any { it.any(::isUnspacedChar) }) {
            return qWords.count { it in text }
        }
        val textTokens = text.lowercase().split(NON_WORD).filter { it.length >= 2 }.distinct()
        return textTokens.count { w ->
            qWords.any { q ->
                if (q.length <= 4) w == q else (w.length > 4 && sameWord(q, w))
            }
        }
    }

    private fun isUnspacedChar(c: Char): Boolean {
        val code = c.code
        return code in 0x3040..0x30FF || code in 0x3400..0x9FFF || code in 0x0E00..0x0E7F || code in 0xF900..0xFAFF
    }

    /**
     * Gleiches Wort bis auf die Endung ("Anlage"/"Anlagen") oder Teil eines Kompositums ("Speicher" in
     * "Solarspeicher"). "Solarium" passt nicht zu "Solarspeicher": der gemeinsame Anfang muss bis auf
     * hoechstens drei Buchstaben das kuerzere Wort sein.
     */
    private fun sameWord(q: String, w: String): Boolean {
        if (q == w) return true
        var p = 0
        while (p < q.length && p < w.length && q[p] == w[p]) p++
        if (p >= maxOf(5, minOf(q.length, w.length) - 3)) return true
        return (w.length >= 6 && q.contains(w)) || (q.length >= 6 && w.contains(q))
    }

    private fun factLine(vc: VerifiedClaim): String {
        val de = germanPrompts
        val multi = if (vc.trustLevel == TrustLevel.MULTI_SOURCE) (if (de) " (mehrfach belegt)" else " (confirmed by several sources)") else ""
        // Im fastFacts-Modus sind claim und exactQuote identisch: nicht doppelt ins Kontextfenster schreiben
        if (vc.claim.trim() == vc.exactQuote.trim()) {
            return "[${vc.citationIndex}] ${vc.claim}$multi"
        }
        return if (de) "[${vc.citationIndex}] ${vc.claim}$multi. Beleg: „${vc.exactQuote}“"
            else "[${vc.citationIndex}] ${vc.claim}$multi. Evidence: \"${vc.exactQuote}\""
    }

    @kotlinx.serialization.Serializable
    private data class OutlineSection(val title: String = "", val facts: List<Int> = emptyList())

    @kotlinx.serialization.Serializable
    private data class OutlineDto(val sections: List<OutlineSection> = emptyList())

    /**
     * Schreiben in Schritten (nach dem Vorbild von STORM): erst eine Gliederung, die jeden geprueften Fakt einem
     * Abschnitt zuordnet, dann jeden Abschnitt einzeln nur aus seinen Fakten. So bleibt jeder Prompt kurz, und
     * kein Teilaspekt geht unter. Liefert null, wenn die Gliederung nicht brauchbar ist (dann normale Synthese).
     */
    private suspend fun outlineAndWrite(
        question: String,
        verifiedClaims: List<VerifiedClaim>,
        totalTokens: Int,
        onSection: (Int, Int) -> Unit,
        onStreamToken: (String) -> Unit
    ): String? {
        // Hoechstens 40 Fakten im Prompt (Kontextfenster); die uebrigen ordnet der Wortvergleich unten zu
        val outlineFacts = verifiedClaims.take(40)
        val factsBlock = outlineFacts.joinToString("\n") { "[${it.citationIndex}] ${it.claim}" }
        val detailed = length.detailed
        val maxSections = length.maxSections
        val sys = if (!germanPrompts) "You outline an answer. Form 2 to $maxSections sections with short, factual headings in ${langName()} that " +
            "together cover every aspect of the question. Assign each fact by its number to exactly one fitting section. " +
            (if (detailed) "Structure it like a scientific paper about the specific subject of the question: the subject itself first, then one section per part, " +
                "mechanism or detail of it, then problems and limits, open questions last. " else "") + "Answer only as JSON."
        else "Du gliederst eine Antwort. Bilde 2 bis $maxSections Abschnitte mit kurzen, sachlichen Überschriften auf $answerLanguage, " +
            "die zusammen alle Teilaspekte der Frage abdecken. Ordne jeden Fakt über seine Nummer genau einem passenden Abschnitt zu. " +
            (if (detailed) "Gliedere wie eine wissenschaftliche Arbeit: zuerst Begriff und Einordnung, dann je ein Abschnitt pro Unterthema " +
                "(z. B. einzelne Verfahren oder Anwendungsbereiche), dann Einflussfaktoren und Hindernisse, zuletzt offene Fragen. " else "") +
            "Antworte ausschließlich als JSON."
        val usr = if (germanPrompts) "Frage: $question\n\nGEPRÜFTE FAKTEN:\n$factsBlock" else "Question: $question\n\nVERIFIED FACTS:\n$factsBlock"
        val out = gen(sys, usr, GbnfGrammars.OUTLINE, temperature = 0.05f, maxTokens = 60 + 25 * outlineFacts.size)
        val outline = runCatching { json.decodeFromString<OutlineDto>(out) }.getOrNull() ?: return null

        val byIndex = verifiedClaims.associateBy { it.citationIndex }
        val used = HashSet<Int>()
        val sections = outline.sections
            .map { s -> s.title.trim().take(80) to s.facts.filter { it in byIndex && used.add(it) } }
            .filter { it.first.isNotBlank() && it.second.isNotEmpty() }
            .take(maxSections)
            .toMutableList()
        if (sections.size < 2) return null
        // Nicht zugeordnete Fakten an den Abschnitt haengen, der im Schnitt die meisten Woerter mit ihnen teilt
        for (vc in verifiedClaims) {
            if (vc.citationIndex in used) continue
            val words = vc.claim.lowercase().split(NON_WORD).filter { it.length > 3 }.toSet()
            val best = sections.indices.maxByOrNull { i ->
                val secFacts = sections[i].second
                if (secFacts.isEmpty()) 0.0 else secFacts.sumOf { idx ->
                    byIndex[idx]!!.claim.lowercase().split(NON_WORD).count { it in words }
                }.toDouble() / secFacts.size
            } ?: 0
            sections[best] = sections[best].first to (sections[best].second + vc.citationIndex)
        }

        val perSection = (totalTokens / sections.size).coerceIn((160 * length.tokenFactor).toInt(), (400 * length.tokenFactor).toInt())
            .coerceAtMost(1400)
        val titles = sections.joinToString(" | ") { it.first }
        val answer = StringBuilder()
        for ((i, sec) in sections.withIndex()) {
            onSection(i + 1, sections.size)
            val heading = "## ${sec.first}\n"
            answer.append(heading)
            onStreamToken(heading)
            val secFacts = sec.second.mapNotNull { byIndex[it] }.joinToString("\n") { vc -> factLine(vc) }
            val secSys = """
                Du schreibst EINEN Abschnitt einer Antwort auf $answerLanguage, ausschließlich aus den gelieferten GEPRÜFTEN FAKTEN.
                - Schreibe keine Zitate ab und keine Kennzeichnungen wie „Quelle“ oder „Beleg“, nur deine Sätze mit Nummern.
                - Kein eigenes Vorwissen, keine neuen Zahlen oder Jahreszahlen.
                - Hinter jede Aussage die Quellennummer einzeln: [3] [5].
                - Keine Überschrift, keine Einleitung zur Gesamtfrage, keine Wiederholung anderer Abschnitte.
                - ${length.sentences} Sätze, sachlich und ohne Füllsätze.
            """.trimIndent()
            val secSysEn = """
                You write ONE section of an answer in ${langName()}, using only the VERIFIED FACTS provided.
                - Do not copy quotes and do not write labels such as "source" or "evidence", only your sentences with numbers.
                - No prior knowledge, no new numbers or years.
                - Put the source number after every statement, one at a time: [3] [5].
                - Be specific: keep names, numbers and details from the facts, no generic filler.
                - No heading, no introduction to the whole question, no repetition of other sections.
                - ${length.sentencesFor(false)} sentences, every word in ${langName()}.
            """.trimIndent()
            val secUsr = if (germanPrompts) "Frage: $question\nAlle Abschnitte: $titles\nDieser Abschnitt: ${sec.first}\n\nGEPRÜFTE FAKTEN:\n$secFacts\n\nSchreibe jetzt den Abschnitt:"
                else "Question: $question\nAll sections: $titles\nThis section: ${sec.first}\n\nVERIFIED FACTS:\n$secFacts\n\nWrite the section now:"
            val raw = gen(if (germanPrompts) secSys else secSysEn, secUsr, null, temperature = 0.1f, maxTokens = perSection, onToken = onStreamToken).trim()
            answer.append(cutSectionText(raw)).append("\n\n")
            onStreamToken("\n\n")
        }
        return answer.toString().trim()
    }

    // === Geplante Recherche fuer lange Antworten ===

    @kotlinx.serialization.Serializable
    private data class PlanChapterDto(val title: String = "", val queries: List<String> = emptyList())

    @kotlinx.serialization.Serializable
    private data class ResearchPlanDto(
        val chapters: List<PlanChapterDto> = emptyList(),
        @kotlinx.serialization.SerialName("en_query") val englishQuery: String = ""
    )

    private class PlannedResult(
        val chapters: List<Pair<String, List<VerifiedClaim>>>,
        val rejected: Int,
        val used: List<RankedChunk>,
        val pages: Int,
        val rounds: Int,
        /** Schon geschriebener Text der Arbeit (Kapitel mit Ueberschriften "## "), null ohne Fakten. */
        val text: String?
    )

    /** Treffer der Suchbegriffe der Frage je Seite (alle Abschnitte einer Adresse), fuer den Themencheck. */
    private val pageTopicCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun pageTopicHits(question: String, url: String): Int = pageTopicCache.getOrPut(url) {
        val qWords = questionWords(question)
        if (qWords.isEmpty()) return@getOrPut Int.MAX_VALUE
        retriever.getAllChunks().filter { it.url == url }.sumOf { c ->
            "${c.title} ${c.rawText}".lowercase().split(NON_WORD).count { w -> w.length > 4 && qWords.any { q -> sameWord(q, w) } }
        }
    }

    /**
     * Fakt gehoert zum Thema der Frage: ein Suchbegriff der Frage steht in der Aussage, im Zitat oder im Seitentitel,
     * oder die Seite nennt die Suchbegriffe mindestens dreimal (eine Unterseite eines Fachwikis ueber Netzwerkpakete
     * nennt "Paket", aber in der Regel auch das Spiel oder Programm, um das es geht).
     */
    private fun onQuestionTopic(question: String, vc: VerifiedClaim): Boolean =
        onSubjectSite(vc.chunk.url) ||
            questionWordHits(question, "${vc.claim} ${vc.exactQuote} ${vc.chunk.title}") >= 1 || pageTopicHits(question, vc.chunk.url) >= 3

    /** Wikis und Dokumentationen, die dem Gegenstand der Frage gewidmet sind (Hosts, je Lauf neu). */
    private val subjectHosts: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun onSubjectSite(url: String): Boolean = subjectHosts.isNotEmpty() && HiddenWebScraper.extractDomain(url) in subjectHosts

    /**
     * Seite eines Wikis oder einer Dokumentation zum Gegenstand: der Host nennt ihn (auch gekuerzt: "example.wiki" fuer
     * "examplegame") oder der Seitentitel nennt ihn, und Host, Pfad oder Titel weisen auf ein Wiki oder eine Doku hin.
     */
    private fun isSubjectSite(url: String, title: String, a: Anchor): Boolean {
        val host = HiddenWebScraper.extractDomain(url)
        if (host.isEmpty() || "wikipedia." in host || "wikimedia." in host) return false
        val name = a.word.filter { it.isLetterOrDigit() }
        if (name.length < 4) return false
        val labels = host.split('.').dropLast(1).filter { it.length >= 4 && it !in SITE_WORDS }
        val compactTitle = title.lowercase().filter { it.isLetterOrDigit() }
        val named = labels.any { l -> (l.length >= 5 && name.startsWith(l)) || l.contains(name) } || compactTitle.contains(name)
        if (!named) return false
        val path = runCatching { java.net.URI(url).path.orEmpty() }.getOrDefault("").lowercase()
        return SITE_HOST.containsMatchIn(host) || path.startsWith("/wiki") || path.startsWith("/docs") || SITE_TITLE.containsMatchIn(title)
    }

    /**
     * Eigene Domain des Gegenstands: der Name steckt in der Domain selbst ("example.wiki", "wiki.example.com"), nicht
     * nur in einer Subdomain einer fremden Plattform ("example.wikifarm.com").
     */
    private fun ownSubjectDomain(url: String, name: String): Boolean {
        val labels = HiddenWebScraper.extractDomain(url).split('.')
        if (labels.size < 2 || name.length < 4) return false
        val second = labels[labels.size - 2]
        return second.length >= 4 && (second.contains(name) || (second.length >= 5 && name.startsWith(second)))
    }

    /** Naheliegende Adressen eines Wikis zum Namen: "name.wiki", "name.fandom.com", "wiki.name.io", Kurzformen des Namens. */
    private fun subjectHostGuesses(a: Anchor): List<String> {
        val name = a.word.filter { it.isLetterOrDigit() }
        if (name.length < 4) return emptyList()
        val domain = a.token.lowercase().trim('.', '/').takeIf { Regex("^[\\w-]+\\.[a-z]{2,}$").matches(it) }
        val shorter = (name.length - 1 downTo 5).map { name.take(it) }.take(6)
        return (listOf("https://$name.wiki/", "https://$name.fandom.com/", "https://wiki.$name.com/") +
            listOfNotNull(domain?.let { "https://wiki.$it/" }) + shorter.map { "https://$it.wiki/" }).distinct()
    }

    /**
     * Wikis und Dokumentationen zum Gegenstand finden und lesen: Suche nach "<Name> wiki" und "<Name> docs", dazu
     * die schon bekannten Treffer; von jeder solchen Website (hoechstens zwei) die Startseite und die Unterseiten aus
     * ihrer Navigation, die am besten zu [words] passen. Diese Seiten handeln vom Gegenstand, auch wenn sie ihn nicht
     * nennen (eine Seite "Paket-IDs" im Wiki eines Spiels).
     */
    private suspend fun subjectSitePages(
        a: Anchor,
        known: List<Pair<String, String>>,
        lang: LanguageDetector.Language?,
        visitedUrls: MutableSet<String>,
        words: Set<String>,
        limit: Int,
        onDoc: (String, ScrapedDocument?) -> Unit
    ): List<ScrapedDocument> = coroutineScope {
        val queries = listOf("${a.token} wiki", "${a.token} docs")
        queries.forEach { live(com.veritas.localresearch.domain.LiveKind.SEARCH, it) }
        val sem = Semaphore(4)
        val name = a.word.filter { it.isLetterOrDigit() }
        fun compact(t: String) = t.lowercase().filter { it.isLetterOrDigit() }
        // Naheliegende Adressen aus dem Namen immer mitpruefen, nicht nur ohne Suchtreffer: die Suche findet oft nur
        // Wikis auf grossen Wiki-Farmen, das eigenstaendige Wiki der Gemeinschaft aber nicht. Eine Adresse zaehlt nur,
        // wenn Titel oder Anfang der Seite den Namen tragen.
        // Treffer der geratenen Adressen merken, damit die Seite unten nicht ein zweites Mal geladen wird
        val prefetched = java.util.concurrent.ConcurrentHashMap<String, ScrapedDocument>()
        val guessed = subjectHostGuesses(a).map { g ->
            async {
                sem.withPermit {
                    val d = runCatchingCancellable { jPage(g, "") }.getOrNull()
                    if (d != null && compact(d.title + " " + d.cleanText.take(500)).contains(name)) { prefetched[g] = d; g to d.title } else null
                }
            }
        }
        val found = queries.map { q -> async { runCatchingCancellable { jSearch(q, maxResults = 8, lang = lang) }.getOrDefault(emptyList()) } }
            .awaitAll().flatten().map { it.url to it.title }
        val searched = (known + found).filter { (u, t) -> isSubjectSite(u, t, a) }
        val sites = (guessed.awaitAll().filterNotNull() + searched)
            .distinctBy { HiddenWebScraper.extractDomain(it.first) }
            .withIndex().sortedWith(compareBy<IndexedValue<Pair<String, String>>> { if (ownSubjectDomain(it.value.first, name)) 0 else 1 }.thenBy { it.index })
            .map { it.value }.take(3)
        if (sites.isEmpty()) return@coroutineScope emptyList()
        Log.i("VeritasPlan", "Websites zum Gegenstand: ${sites.joinToString { HiddenWebScraper.extractDomain(it.first) }}")
        val out = ArrayList<ScrapedDocument>()
        for ((si, site) in sites.withIndex()) {
            val u = site.first
            // Die erste (eigenstaendige) Website bekommt die volle Seitenzahl, weitere die Haelfte
            val siteLimit = if (si == 0) limit else (limit / 2).coerceAtLeast(5)
            val host = HiddenWebScraper.extractDomain(u)
            subjectHosts.add(host)
            val scheme = if (u.startsWith("http://")) "http" else "https"
            val home = "$scheme://${runCatching { java.net.URI(u).host }.getOrNull() ?: host}/"
            // Startseite auch dann lesen, wenn sie schon geladen ist: ihre Navigation fuehrt zu allen Unterseiten
            val first = listOf(home, u).distinct().map { st ->
                async { sem.withPermit { (prefetched[st] ?: runCatchingCancellable { jPage(st, "") }.getOrNull())?.let { d -> st to d } } }
            }.awaitAll().filterNotNull()
            first.forEach { (st, d) -> if (visitedUrls.add(st)) { out.add(d); onDoc(st, d) } }
            val links = first.flatMap { it.second.links }.distinctBy { it.first }.filter { it.first !in visitedUrls }
            Log.i("VeritasPlan", "Website zum Gegenstand: $host (${links.size} Unterseiten)")
            val pick = links.withIndex()
                .sortedWith(compareByDescending<IndexedValue<Pair<String, String>>> { linkScore(it.value.first, it.value.second, words) }.thenBy { it.index })
                .map { it.value }.take(siteLimit).filter { visitedUrls.add(it.first) }
            out.addAll(pick.map { (lu, lt) -> async { sem.withPermit { runCatchingCancellable { jPage(lu, lt) }.getOrNull().also { onDoc(lu, it) } } } }.awaitAll().filterNotNull())
        }
        out
    }

    /** Haeufigste Sprache der geladenen Seiten. */
    private fun sourcesLanguage(): LanguageDetector.Language? =
        retriever.getAllChunks().groupBy { it.url }.values
            .mapNotNull { cs -> LanguageDetector.detect(cs.take(4).joinToString(" ") { it.rawText }) }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key

    /**
     * Rechercheplan: Kapitel wie in einer wissenschaftlichen Arbeit (Einordnung, Teilaspekte, Probleme, offene Fragen), jedes mit
     * eigenen Suchanfragen.
     */
    private suspend fun planChapters(question: String, count: Int, sitePages: List<String> = emptyList()): ResearchPlanDto {
        val sys = if (germanPrompts) "Du planst eine wissenschaftliche Arbeit, die die Frage vollständig beantwortet. Bilde genau $count Kapitel " +
            "mit kurzen, sachlichen Überschriften auf $answerLanguage. Die Kapitel behandeln den konkreten Gegenstand der Frage " +
            "(das genannte Produkt, Spiel, Verfahren, Gesetz oder den Ort) und seine Einzelheiten, nicht das allgemeine Fachgebiet; " +
            "allgemeine Grundlagen höchstens in einem kurzen ersten Kapitel. Danach je ein Kapitel pro Teil, Mechanismus, Werkzeug " +
            "oder Teilgebiet des Gegenstands, dann Probleme, Grenzen und Risiken, zuletzt aktuelle Entwicklungen und offene Fragen. " +
            "Jedes Kapitel behandelt etwas anderes. Gib je Kapitel 2 kurze Web-Suchanfragen auf $answerLanguage, die genau dieses " +
            "Kapitel belegen; jede nennt den Gegenstand der Frage beim Namen und die Fachbegriffe des Kapitels, nicht den " +
            "Arbeitsauftrag („Analyse schreiben“). Dazu 1 kurze englische Suchanfrage zur ganzen Frage (en_query). Antworte ausschließlich als JSON."
            else "You plan a scientific paper that answers the question completely. Form exactly $count chapters with short, factual headings " +
            "in ${langName()}. The chapters are about the specific subject of the question (the named product, game, method, law or " +
            "place) and its details, not about the general field; general background at most in one short first chapter. Then one " +
            "chapter per part, mechanism, tool or area of the subject, then problems, limits and risks, current developments and open " +
            "questions last. Every chapter covers something different. Give 2 short web search queries in ${langName()} per chapter " +
            "that find evidence for exactly this chapter; each names the subject of the question and the technical terms of the " +
            "chapter, not the task (\"write an analysis\"). Plus 1 short English search query for the whole question (en_query). " +
            "Every heading in ${langName()}. Answer only as JSON."
        // Wiki oder Dokumentation zum Gegenstand gefunden: ihre Seiten zeigen, was sich belegen laesst
        val pagesHint = if (sitePages.isEmpty()) "" else if (germanPrompts)
            "\n\nSeiten eines Wikis zu genau diesem Gegenstand (dort gibt es Belege; richte die Kapitel danach aus):\n- " + sitePages.joinToString("\n- ")
        else "\n\nPages of a wiki about exactly this subject (evidence exists there; base the chapters on them):\n- " + sitePages.joinToString("\n- ")
        val out = gen(sys, (if (germanPrompts) "Frage: $question" else "Question: $question") + pagesHint,
            GbnfGrammars.researchPlan(count), temperature = 0.05f, maxTokens = 160 + 120 * count)
        val plan = runCatching { json.decodeFromString<ResearchPlanDto>(out) }
        // Am Tokenende abgeschnitten: die vollstaendigen Kapitel behalten, statt den ganzen Plan zu verwerfen
        val result = plan.getOrNull() ?: salvagePlan(out)
        Log.i("VeritasPlan", "Plan (${out.length} Zeichen, ok=${plan.isSuccess}, Kapitel ${result.chapters.size}): ${out.take(1500)}")
        return result
    }

    /** Vollstaendige Kapitel ({"title": …, "queries": […]}) und en_query aus einem abgeschnittenen Plan. */
    private fun salvagePlan(out: String): ResearchPlanDto {
        val (chapters, en) = salvagePlanParts(out)
        return ResearchPlanDto(chapters.map { (t, q) -> PlanChapterDto(t, q) }, en)
    }

    /** Passt ein Link (Linktext und Pfad) zum Kapitel: Zahl der Kapitelwoerter, die darin vorkommen. */
    private fun linkScore(url: String, anchor: String, chapterWords: Set<String>): Int {
        val path = url.substringAfter("://").substringAfter('/', "")
        val words = "$anchor $path".lowercase().split(NON_WORD).filter { it.length > 3 }.toSet()
        return chapterWords.count { c -> words.any { w -> sameWord(c, w) } }
    }

    /**
     * Schneeball ueber Wikipedia: die Einzelnachweise der gelesenen Artikel als Links (Adresse, Text des Nachweises).
     * Abwechselnd aus den Artikeln; innerhalb eines Artikels zuerst Nachweise, die Woerter aus [words] nennen,
     * sonst in der Reihenfolge des Artikels (die Einleitung belegt meist das Wichtigste zuerst).
     */
    private suspend fun wikiReferenceLinks(wikiDocs: List<ScrapedDocument>, words: Set<String>, visited: Set<String>): List<Pair<String, String>> {
        if (wikiDocs.isEmpty()) return emptyList()
        val perArticle = coroutineScope {
            wikiDocs.distinctBy { it.url }.take(3).map { d -> async { runCatchingCancellable { jWikiRefs(d.url) }.getOrDefault(emptyList()) } }.awaitAll()
        }.map { refs ->
            refs.filter { it.url !in visited }
                .sortedWith(compareByDescending<DirectFactApis.WikiReference> { linkScore(it.url, it.text, words).coerceAtMost(3) }.thenBy { it.position })
        }
        Log.i("VeritasWikiRefs", "Einzelnachweise: ${perArticle.joinToString { it.size.toString() }}")
        return buildList {
            val m = perArticle.maxOfOrNull { it.size } ?: 0
            for (i in 0 until m) perArticle.forEach { l -> l.getOrNull(i)?.let { add(it.url to it.text.take(160)) } }
        }.distinctBy { it.first }
    }

    /**
     * Google Scholar: Treffer als Links (frei lesbare Datei vor der Seite der Arbeit), mit [citing] auch die
     * Arbeiten, die den besten Treffer zitieren (Schneeball vorwaerts). Leer, wenn Scholar aus ist oder pausiert.
     */
    private suspend fun scholarLinksNow(query: String, lang: LanguageDetector.Language?, citing: Boolean): List<Pair<String, String>> {
        // Der Schalter "Fachliteratur" gilt auch fuer Google Scholar (dessen eigener Schalter steht bei den Suchmaschinen)
        if (!settings.current.useScholar) return emptyList()
        val hits =runCatchingCancellable { webScraper.searchScholar(query, maxResults = 6, lang = lang) }.getOrDefault(emptyList())
        val more = if (!citing) emptyList() else hits.firstOrNull()?.citedByUrl?.let { u ->
            runCatchingCancellable { webScraper.searchScholar("", maxResults = 4, lang = lang, pageUrl = u) }.getOrDefault(emptyList())
        }.orEmpty()
        if (hits.isNotEmpty()) Log.i("VeritasScholar", "Google Scholar: ${hits.size} Treffer, ${more.size} zitierende, ${(hits + more).count { it.fileUrl != null }} mit Datei")
        return (hits + more).map { (it.fileUrl ?: it.url) to it.title }.distinctBy { it.first }
    }

    /** Titel zum Vergleichen: nur Buchstaben und Ziffern, klein. */
    private fun normTitle(t: String): String = t.lowercase().filter { it.isLetterOrDigit() }

    /** Sprache fuer die Literatursuche: null oder "en" heisst englische Arbeiten, sonst nur Arbeiten in dieser Sprache. */
    private fun scholarLang(lang: LanguageDetector.Language?): String? = lang?.code?.let { if (it == "nb") "no" else it }

    /**
     * Geplante Recherche: erst ein Plan mit Kapiteln (den der Nutzer freigeben und aendern kann), dann fuer jedes
     * Kapitel suchen, Seiten und passende Unterseiten derselben Websites lesen, Fakten herausziehen und pruefen, bis
     * das Kapitel seinen Anteil an der Wortzahl hat oder keine neuen Quellen mehr kommen. Jedes Kapitel wird gleich
     * danach geschrieben, so waechst die Arbeit waehrend der Suche. Die Zahl der Versuche je Kapitel folgt der Tiefe.
     */
    private suspend fun plannedResearch(
        question: String,
        questionLang: LanguageDetector.Language?,
        maxRounds: Int,
        profile: DepthProfile,
        useWikipedia: Boolean,
        useArxiv: Boolean,
        visitedUrls: MutableSet<String>,
        scrapedDomains: MutableSet<String>,
        approvePlan: (suspend (ResearchPlan) -> ResearchPlan?)?,
        onStreamToken: (String) -> Unit,
        onChapterCount: (Int) -> Unit,
        emit: (Int, String, String, List<Any>) -> Unit
    ): PlannedResult {
        var lang = questionLang
        val count = length.maxSections
        val topic = topicOf(question)
        // Gegenstand mit eigenem Namen: sein Wiki oder seine Dokumentation zuerst, damit die Kapitel deren Inhalt folgen
        val earlyAnchor = anchorOf(topic)
        val subjectDocs = if (earlyAnchor == null) emptyList() else {
            emit(0, "st_search", "${earlyAnchor.token} wiki", listOf(1))
            subjectSitePages(earlyAnchor, emptyList(), questionLang, visitedUrls,
                topic.lowercase().split(NON_WORD).filter { it.length > 3 }.toSet(), limit = 40) { u, d -> liveDoc(u, d) }
        }
        val sitePages = subjectDocs.map { it.title.substringBefore(" | ").substringBefore(" - ").trim() }
            .filter { it.length in 3..80 }.distinct().take(40)
        emit(0, "st_plan_paper", tr("d_plan_paper", count), emptyList())
        // Abgeschnittenes oder kaputtes JSON: zweiter Versuch mit weniger Kapiteln
        val plan = planChapters(question, count, sitePages).let { p ->
            if (p.chapters.size >= 2 || count <= 4) p else planChapters(question, (count / 2).coerceAtLeast(4), sitePages)
        }
        val mainTerms = questionWords(question).take(3).joinToString(" ")
        // Eigenname der Frage (ein Spiel, Produkt, Ort): jede Suchanfrage nennt ihn, jeder Fakt muss von ihm handeln
        var anchor = anchorOf(topic)
        fun withTopic(q: String): String {
            val a = anchor
            if (a != null && !q.lowercase().contains(a.word)) return "${a.token} $q"
            return if (mainTerms.isBlank() || questionWordHits(question, q) >= 1) q else "$mainTerms $q"
        }
        var chapters = plan.chapters
            .map { c -> c.title.trim().take(80) to c.queries.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(3) }
            .filter { it.first.isNotBlank() }
            .distinctBy { it.first.lowercase() }
            .take(count)
            .map { (t, qs) -> t to qs.ifEmpty { listOf(t) }.map(::withTopic) }
        if (chapters.size < 2) {
            // Plan unbrauchbar: Teilaspekte aus der normalen Zerlegung werden zu Kapiteln
            chapters = planQueries(question, count, detailed = true).queries.map { it.trim() }.filter { it.isNotBlank() }
                .distinct().take(count).map { it to listOf(withTopic(it)) }
                .ifEmpty { listOf(topic to listOf(topic)) }
        }
        // Plan zeigen: Kapitel umbenennen, streichen oder ergaenzen; vom Nutzer geaenderte Suchanfragen uebernehmen
        if (approvePlan != null) {
            onChapterCount(chapters.size)
            emit(0, "st_plan_wait", tr("d_plan_wait"), emptyList())
            val before = chapters.associate { it.first to it.second }
            val approved = approvePlan(ResearchPlan(question, true, chapters.map { PlanItem(it.first, it.second) }))
                ?: throw kotlinx.coroutines.CancellationException("plan rejected")
            chapters = approved.items.map { it.title.trim().take(120) to it.queries }.filter { it.first.isNotBlank() }
                .map { (t, q) ->
                    val cleanedQueries = q.map { it.trim() }.filter { it.isNotBlank() }
                    t to cleanedQueries.ifEmpty { before[t] ?: listOf(withTopic(t)) }
                }
                .ifEmpty { listOf(topic to listOf(topic)) }
        }
        onChapterCount(chapters.size)

        val linkPool = LinkedHashMap<String, String>()
        var pages = 0
        // Seiten in einer anderen Sprache als der Antwort: bleiben im Index, liefern aber keine Fakten
        val foreignUrls = HashSet<String>()
        fun collectLinks(docs: List<ScrapedDocument>) {
            for (d in docs) for ((u, t) in d.links) if (u !in visitedUrls && linkPool.size < 3000) linkPool.putIfAbsent(u, t)
        }
        suspend fun indexDocs(docs: List<ScrapedDocument>, round: Int, l: LanguageDetector.Language?) {
            val kept = docs.filterNot { isLegalPage(it) || isPortalPage(it) || (l != null && LanguageDetector.isOtherLanguage(it.title + " " + it.cleanText.take(3000), l)) }
            if (kept.isEmpty()) return
            collectLinks(kept)
            kept.forEach { scrapedDomains.add(it.domain) }
            pages += kept.size
            emit(round, "st_index", tr("d_index", kept.size), emptyList())
            retriever.indexChunks(kept.flatMap { d ->
                val clean = if (d.sourceType == SourceType.WIKIPEDIA) d.copy(cleanText = WIKI_HEADING.replace(d.cleanText) { m -> m.groupValues[1].trim() + "\n" }) else d
                chunker.chunkDocument(clean)
            })
            pageTopicCache.clear()
            pageAnchorCache.clear()
        }
        suspend fun loadAndIndex(urls: List<Pair<String, String>>, round: Int, info: String, viaLinks: Set<String> = emptySet()) {
            if (urls.isEmpty()) return
            val sem = Semaphore(4)
            val done = AtomicInteger(0)
            emit(round, "st_load", "$info • ${tr("d_load", urls.size)}", listOf(0, urls.size))
            val loaded = coroutineScope {
                urls.map { (u, t) ->
                    async {
                        sem.withPermit {
                            runCatchingCancellable { jPage(u, t) }.getOrNull().also {
                                liveDoc(u, it, u in viaLinks)
                                emit(round, "st_load", HiddenWebScraper.extractDomain(u), listOf(done.incrementAndGet(), urls.size))
                            }
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            indexDocs(loaded, round, lang)
        }
        suspend fun search(queries: List<String>, n: Int): List<Pair<String, String>> = coroutineScope {
            queries.forEach { live(com.veritas.localresearch.domain.LiveKind.SEARCH, it) }
            val lists = queries.map { q -> async { runCatchingCancellable { jSearch(q, maxResults = n, lang = lang) }.getOrDefault(emptyList()) } }.awaitAll()
            buildList {
                val m = lists.maxOfOrNull { it.size } ?: 0
                for (i in 0 until m) lists.forEach { l -> l.getOrNull(i)?.let { add(it.url to it.title) } }
            }.distinctBy { it.first }.filter { it.first !in visitedUrls }
        }

        // Grundlage: Nachschlagewerke und Suche mit dem Thema der Frage (ohne den Arbeitsauftrag davor)
        emit(0, "st_search", topic, listOf(1))
        val startLang = lang
        val englishOk = startLang == null || startLang.code == "en"
        val cfgNow = settings.current
        var scholar: DirectFactApis.ScholarResult? = null
        val base = coroutineScope {
            val scholarJob = if (cfgNow.useScholar) async {
                val sl = scholarLang(startLang)
                runCatchingCancellable {
                    jScholarly(if (sl == null || sl == "en") plan.englishQuery.ifBlank { topic } else topic, sl,
                        maxResults = 4, snowball = 3, apiKey = cfgNow.openAlexKey)
                }.getOrNull()
            } else null
            val jobs = buildList {
                if (useWikipedia) {
                    add(async { runCatchingCancellable { jWiki(mainTerms.ifBlank { topic }, lang = startLang?.wiki ?: I18n.code.let { if (it == "nb") "no" else it }, limit = 2) }.getOrDefault(emptyList()) })
                    if (startLang == null) add(async { runCatchingCancellable { jWiki(plan.englishQuery.ifBlank { topic }, lang = "en", limit = 1) }.getOrDefault(emptyList()) })
                }
                if (englishOk && useArxiv) add(async { runCatchingCancellable { jArxiv(plan.englishQuery.ifBlank { topic }, maxResults = 2) }.getOrDefault(emptyList()) })
            }
            val found = jobs.awaitAll().flatten()
            scholar = scholarJob?.await()
            found + scholar?.docs.orEmpty()
        }.filter { visitedUrls.add(it.url) }
        base.forEach { liveDoc(it.url, it) }
        indexDocs(base + subjectDocs, 0, startLang)
        // Schneeball: Einzelnachweise der Wikipedia-Artikel. Die besten werden gleich gelesen, die uebrigen stehen den
        // Kapiteln als Links offen (ein Nachweis zur Geschichte passt zum Kapitel ueber die Geschichte).
        if (useWikipedia && cfgNow.useWikiRefs) {
            val words = questionWords(question) + chapters.flatMap { (t, qs) -> "$t ${qs.joinToString(" ")}".lowercase().split(NON_WORD) }.filter { it.length > 3 }
            val refs = wikiReferenceLinks(base.filter { it.sourceType == SourceType.WIKIPEDIA }, words, visitedUrls)
            val now = refs.take(profile.pagesFirstRound.coerceAtLeast(4))
            if (now.isNotEmpty()) Log.i("VeritasSnowball", now.joinToString(" | ") { it.first })
            loadAndIndex(now.filter { visitedUrls.add(it.first) }, 0, tr("load_wiki_refs"), viaLinks = now.map { it.first }.toSet())
            for ((u, t) in refs.drop(now.size)) if (linkPool.size < 3000) linkPool.putIfAbsent(u, t)
        }
        // Frei lesbare Volltexte der gefundenen Fachliteratur (PDF)
        scholar?.fullTexts?.take(3)?.let { ft -> loadAndIndex(ft.filter { visitedUrls.add(it.first) }, 0, tr("load_scholar")) }
        // Google Scholar mit zitierenden Arbeiten: die ersten gleich lesen, die uebrigen stehen den Kapiteln offen
        val knownTitles = base.map { normTitle(it.title) }.toSet()
        val gs = scholarLinks(if (englishOk) plan.englishQuery.ifBlank { topic } else topic, startLang, citing = true)
            .filter { normTitle(it.second) !in knownTitles }
        if (gs.isNotEmpty()) {
            loadAndIndex(gs.take(5).filter { visitedUrls.add(it.first) }, 0, "Google Scholar")
            for ((u, t) in gs.drop(5)) if (linkPool.size < 3000) linkPool.putIfAbsent(u, t)
        }
        // Englische Zusatzsuche nur, wenn die Frage englisch ist oder ihre Sprache offen bleibt
        val firstQueries = listOf(topic) + (if (englishOk) listOfNotNull(plan.englishQuery.takeIf { it.isNotBlank() && !it.equals(topic, true) }) else emptyList())
        loadAndIndex(search(firstQueries, 8).take(profile.pagesFirstRound).filter { visitedUrls.add(it.first) }, 0, topic)
        // Sprache der Frage offen (kurze Frage, viele Eigennamen): die der Quellen gilt fuer Suche und Antwort.
        // Schon geladene Seiten in anderen Sprachen liefern dann keine Fakten.
        if (lang == null) sourcesLanguage()?.let { l ->
            lang = l; answerLanguage = l.name
            retriever.getAllChunks().groupBy { it.url }.forEach { (u, cs) ->
                if (LanguageDetector.isOtherLanguage(cs.take(4).joinToString(" ") { it.title + " " + it.rawText }, l)) foreignUrls.add(u)
            }
        }
        // Kein Eigenname in der Frage erkennbar: der Suchbegriff, den die geladenen Seiten am seltensten nennen,
        // wenn er deutlich seltener ist als die anderen ("Waermepumpe" ist haeufig, der Name eines bestimmten Geraets nicht)
        if (anchor == null) anchor = rareAnchor(question)
        anchor?.let { Log.i("VeritasPlan", "Eigenname: ${it.token}") }
        if (subjectHosts.isEmpty()) anchor?.let { a ->
            emit(0, "st_search", "${a.token} wiki", listOf(1))
            val known = retriever.getAllChunks().map { it.url to it.title }.distinctBy { it.first }
            val allWords = chapters.flatMap { (t, qs) -> "$t ${qs.joinToString(" ")}".lowercase().split(NON_WORD) }.filter { it.length > 3 }.toSet()
            val docs = subjectSitePages(a, known, lang, visitedUrls, allWords, limit = 40) { u, d -> liveDoc(u, d) }
            indexDocs(docs, 0, lang)
        }

        // Ein geschriebener Fakt ergibt im Mittel etwa 25 Woerter; etwas mehr je Kapitel, weil nicht jedes voll wird
        val factsNeeded = length.words / 24
        val quota = ((factsNeeded + chapters.size - 1) / chapters.size + 1).coerceAtLeast(3)
        val maxTries = maxRounds.coerceIn(1, 3)
        val perPass = profile.chunksPerPass.coerceAtLeast(3)
        val claimsPerPass = (profile.claimsPerPass + 2).coerceIn(6, 10)
        val fastFacts = reranker?.isReady == true && settings.current.useReranker
        // Mit schneller Satzwahl kostet ein weiterer Versuch nur Suche und Laden: zwei mehr je Kapitel
        val tryLimit = if (fastFacts) maxTries + 2 else maxTries
        val found = chapters.map { ArrayList<VerifiedClaim>() }
        val seenQuotes = ArrayList<String>()
        val extracted = HashSet<Int>()
        val used = LinkedHashMap<Int, RankedChunk>()
        var rejected = 0
        var citation = 0
        val text = StringBuilder()
        var written = 0
        fun isNew(vc: VerifiedClaim) = seenQuotes.none { q -> q.contains(vc.exactQuote) || vc.exactQuote.contains(q) }

        for ((ci, chapter) in chapters.withIndex()) {
            val (title, queries) = chapter
            val round = ci + 1
            val info = tr("chapter_n", ci + 1, chapters.size, title)
            val chapterQuery = withTopic("$title ${queries.first()}")
            val chapterWords = "$title ${queries.joinToString(" ")}".lowercase().split(NON_WORD).filter { it.length > 3 }.toSet()
            val qWordsAll = questionWords(question) + listOfNotNull(anchor?.word)
            val focus = chapterWords.filter { c -> c.length > 4 && c !in QUESTION_FILLER && c !in CHAPTER_FILLER && qWordsAll.none { q -> sameWord(q, c) } }.toSet()
            var nextQueries = queries.map(::withTopic).distinct()
            // Fakten zum Fachgebiet, die den Eigennamen nicht nennen: nur, wenn das Kapitel sonst fast leer bliebe
            val general = ArrayList<VerifiedClaim>()
            var tries = 0
            // Schnelle Satzwahl: ein Abschnitt, der einem frueheren Kapitel nichts brachte, steht diesem wieder offen
            // (die Seite eines Wikis ueber den Anticheat passt nicht zum Kapitel ueber den Aufbau des Spiels)
            val readHere = HashSet<Int>()
            while (found[ci].size < quota && tries < tryLimit) {
                tries++
                // 1. Neue Seiten: Suchtreffer zum Kapitel und passende Unterseiten schon gelesener Websites
                val hits = if (nextQueries.isEmpty()) emptyList() else {
                    emit(round, "st_search", "$info • ${nextQueries.joinToString(" • ")}", listOf(round))
                    search(nextQueries, 6).take(profile.pagesLaterRounds.coerceIn(3, 6))
                }
                // Unterseiten eines Wikis zum Gegenstand zuerst, dann die anderer Websites
                val links = linkPool.entries.asSequence().filter { it.key !in visitedUrls }
                    .map { e -> Triple(e.key, e.value, linkScore(e.key, e.value, chapterWords) * (if (onSubjectSite(e.key)) 3 else 1)) }
                    .filter { it.third >= 1 }.sortedByDescending { it.third }.take(6).map { it.first to it.second }.toList()
                loadAndIndex((hits + links).distinctBy { it.first }.filter { visitedUrls.add(it.first) }, round, info,
                    viaLinks = links.map { it.first }.toSet() - hits.map { it.first }.toSet())

                // 2. Beste, noch nicht gelesene Abschnitte zum Kapitel
                // Erst filtern, dann auf 30 kuerzen: sonst bleiben ab dem dritten Kapitel oft keine Abschnitte uebrig,
                // weil die besten schon gelesen sind, obwohl der Index noch viele ungelesene passende hat
                val done = if (fastFacts) readHere else extracted
                var ranked = retriever.retrieveTopChunks(chapterQuery, topK = (30 + done.size + 60).coerceAtMost(400), maxPerDomain = 400)
                    .filter { it.chunk.chunkId !in done && it.chunk.url !in foreignUrls }
                    .take(30)
                if (reranker?.isReady == true && settings.current.useReranker && ranked.size > 1) {
                    emit(round, "st_rerank", info, emptyList())
                    val s = reranker.score(chapterQuery, ranked.map { "${it.chunk.titleWithSection}. ${it.chunk.rawText}" })
                    if (s != null) {
                        // Abschnitte weit hinter dem besten zum Kapitel (eine Spielanleitung beim Kapitel ueber
                        // Netzwerkprotokolle) gehen nicht an das Modell; mindestens zwei bleiben
                        val best = s.maxOrNull() ?: 0f
                        ranked = ranked.indices.sortedByDescending { s[it] }
                            .filterIndexed { rank, i -> rank < 2 || s[i] >= best - CHAPTER_MARGIN }.map { ranked[it] }
                    }
                }
                // Mit Reranker waehlt er die Fakten als woertliche Saetze (Sekunden statt Minuten je Kapitel), dafuer
                // werden mehr Abschnitte gelesen; ohne Reranker zieht das Sprachmodell die Fakten heraus
                val pick = ranked.take(if (fastFacts) 20 else perPass * 2)
                nextQueries = if (tries == 1) listOf(withTopic(title)).filter { q -> queries.none { it.equals(q, ignoreCase = true) } } else emptyList()
                if (pick.isEmpty()) continue
                pick.forEach { extracted.add(it.chunk.chunkId); readHere.add(it.chunk.chunkId); used[it.chunk.chunkId] = it }

                // 3. Fakten mit woertlichem Beleg, gegen den Abschnitt geprueft
                val chunkMap = pick.associate { it.chunk.chunkId to it.chunk }
                val ver = if (fastFacts) {
                    emit(round, "st_extract", info, emptyList())
                    val sentences = extractiveClaims(chapterQuery, pick.map { it.chunk }, quota - found[ci].size,
                        seenQuotes.toList(), margin = SENTENCE_MARGIN, loose = true, focusWords = focus.takeIf { ci > 0 })
                    emit(round, "st_verify", info, emptyList())
                    verifier.verifyClaims(sentences, chunkMap, retriever.getAllChunks(), retriever.sameTopicThreshold)
                } else {
                    val passes = pick.map { it.chunk }.chunked(perPass)
                    val raw = passes.flatMapIndexed { pi, g ->
                        emit(round, "st_extract_n", info, listOf(pi + 1, passes.size))
                        extractClaimsWithQuotes("$question\n($title)", g, claimsPerPass).claims
                    }
                    emit(round, "st_verify", info, emptyList())
                    verifier.verifyClaims(raw, chunkMap, retriever.getAllChunks(), retriever.sameTopicThreshold)
                }
                ver.rejections.forEach { Log.i("VeritasReject", it.take(400)) }
                liveClaims(emptyList(), ver.rejections)
                rejected += ver.rejectedCount
                val fresh = ArrayList<VerifiedClaim>()
                fun take(list: List<VerifiedClaim>) = list.forEach { vc ->
                    val l = lang
                    val reason = when {
                        !onQuestionTopic(question, vc) -> "themenfremd"
                        // Woertliche Saetze einer anderssprachigen Seite: der Text der Arbeit bliebe nicht in einer Sprache
                        l != null && LanguageDetector.isOtherLanguage(vc.exactQuote, l) -> "andere Sprache"
                        else -> null
                    }
                    if (reason != null) {
                        rejected++
                        Log.i("VeritasReject", "$reason: ${vc.claim.take(200)}")
                        liveClaims(emptyList(), listOf("$reason: ${vc.claim}"))
                    } else if (isNew(vc) && fresh.none { it.exactQuote == vc.exactQuote } && general.none { it.exactQuote == vc.exactQuote }) {
                        if (anchor != null && !aboutAnchor(anchor!!, vc)) {
                            general.add(vc)
                        } else {
                            fresh.add(vc); seenQuotes.add(vc.exactQuote)
                            liveClaims(listOf(vc), emptyList())
                        }
                    }
                }
                take(ver.verifiedClaims)
                // Liefert das Modell zu wenig, kommen woertliche Saetze aus denselben Abschnitten dazu
                val missing = (quota - found[ci].size - fresh.size).coerceAtMost(pick.size * 2)
                if (missing > 0 && !fastFacts) {
                    val extra = extractiveClaims(chapterQuery, pick.map { it.chunk }, missing, seenQuotes.toList())
                    if (extra.isNotEmpty()) take(verifier.verifyClaims(extra, chunkMap, retriever.getAllChunks(), retriever.sameTopicThreshold).verifiedClaims)
                }
                found[ci].addAll(fresh)
            }
            // Fast leeres Kapitel: einige allgemeine Fakten zum Fachgebiet, damit es nicht ganz wegfaellt
            val floor = (quota / 3).coerceAtLeast(2)
            if (found[ci].size < floor && general.isNotEmpty()) {
                general.filter(::isNew).take(floor - found[ci].size).forEach { vc ->
                    found[ci].add(vc); seenQuotes.add(vc.exactQuote); liveClaims(listOf(vc), emptyList())
                }
            }
            rejected += general.size - general.count { g -> found[ci].any { it.exactQuote == g.exactQuote } }
            Log.i("VeritasPlan", "Kapitel ${ci + 1}/${chapters.size} \"$title\": ${found[ci].size} Fakten nach $tries Versuchen")

            // 4. Kapitel gleich schreiben: die Arbeit waechst waehrend der Suche
            val numbered = found[ci].map { vc -> vc.copy(citationIndex = ++citation) }
            found[ci].clear(); found[ci].addAll(numbered)
            if (numbered.isNotEmpty()) {
                written++
                emit(round, "st_write_ch", info, emptyList())
                text.append(writeChapter(question, title, numbered, onStreamToken)).append("\n\n")
            }
        }
        return PlannedResult(chapters.mapIndexed { i, c -> c.first to found[i].toList() }, rejected, used.values.toList(), pages,
            chapters.size, text.toString().trim().ifBlank { null })
    }

    /** Eigenname der Frage: [word] klein und ohne Endung (fuer die Suche im Text), [token] wie geschrieben (fuer Suchanfragen). */
    private class Anchor(val word: String, val token: String)

    /**
     * Eigenname im Thema: eine Webadresse ("example.io"), ein Wort mit Ziffern ("Win11"), BinnenMajuskel ("ExampleGame")
     * oder ein grossgeschriebenes Wort mitten im englischen Satz. Deutsche Substantive zaehlen nicht (alle gross).
     */
    private fun anchorOf(topic: String): Anchor? {
        val tokens = topic.split(Regex("\\s+")).map { it.trim(',', ';', ':', '"', '\'', '(', ')', '?', '!') }.filter { it.isNotEmpty() }
        val german = answerLanguage == LanguageDetector.GERMAN.name
        for ((i, t) in tokens.withIndex()) {
            val domain = Regex("^[\\w-]+\\.(?:io|com|net|org|gg|app|dev|co|de|ch|at|tv|me|ai|xyz|game|games)$", RegexOption.IGNORE_CASE).matches(t)
            val core = if (domain) {
                t.substringBefore('.').lowercase()
            } else {
                t.lowercase().split(NON_WORD).filter { it.length > 2 }.maxByOrNull { it.length } ?: continue
            }
            if (core.length < 4) continue
            val digits = t.any { it.isDigit() } && t.any { it.isLetter() }
            val camel = Regex("[a-z][A-Z]").containsMatchIn(t)
            // Grossschreibung als Eigenname nur in englischen Saetzen; kurze Fragen ("Solarstrom Speicher") erkennt die
            // Spracherkennung oft nicht, dort zaehlt sie nicht
            val capital = !german && tokens.size >= 3 && i > 0 && t.first().isUpperCase() && t.drop(1).any { it.isLowerCase() }
            if (domain || digits || camel || capital) return Anchor(core, t)
        }
        return null
    }

    /** Suchbegriff, den die geladenen Seiten deutlich seltener nennen als die anderen; null, wenn keiner heraussticht. */
    private fun rareAnchor(question: String): Anchor? {
        val qWords = questionWords(question).toList()
        if (qWords.size < 2) return null
        val pages = retriever.getAllChunks().groupBy { it.url }.values.map { cs -> cs.joinToString(" ") { "${it.title} ${it.rawText}" }.lowercase() }
        if (pages.size < 4) return null
        val df = qWords.associateWith { q -> pages.count { p -> p.split(NON_WORD).any { w -> w.length > 4 && sameWord(q, w) } } }
        val max = df.values.maxOrNull() ?: return null
        val rare = df.filter { it.value > 0 }.minByOrNull { it.value } ?: return null
        return if (rare.value * 3 <= max) Anchor(rare.key, rare.key) else null
    }

    private val pageAnchorCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Fakt handelt vom Eigennamen: er steht in Aussage, Zitat oder Seitentitel, oder die Seite nennt ihn mindestens zweimal. */
    private fun aboutAnchor(a: Anchor, vc: VerifiedClaim): Boolean {
        if (onSubjectSite(vc.chunk.url)) return true
        val t = "${vc.claim} ${vc.exactQuote} ${vc.chunk.title}".lowercase()
        // Auch getrennt geschrieben: "Example Game" fuer "examplegame"
        if (t.contains(a.word) || t.filter { it.isLetterOrDigit() }.contains(a.word.filter { it.isLetterOrDigit() })) return true
        val n = pageAnchorCache.getOrPut(vc.chunk.url + "\u0000" + a.word) {
            retriever.getAllChunks().filter { it.url == vc.chunk.url }.sumOf { c ->
                Regex(Regex.escape(a.word)).findAll("${c.title} ${c.rawText}".lowercase()).count()
            }
        }
        return n >= 2
    }

    /**
     * Schreibt ein Kapitel der geplanten Recherche: die Ueberschrift, dann Absaetze aus hoechstens acht Fakten (so bleibt
     * jeder Prompt im Kontextfenster, und jeder Fakt bekommt einen eigenen Satz).
     */
    private suspend fun writeChapter(
        question: String,
        title: String,
        facts: List<VerifiedClaim>,
        onStreamToken: (String) -> Unit
    ): String {
        val answer = StringBuilder()
        val heading = "## $title\n"
        answer.append(heading)
        onStreamToken(heading)
        val de = germanPrompts
        val batches = facts.chunked(8)
        for ((bi, batch) in batches.withIndex()) {
            val sys = if (de) """
                Du schreibst einen Absatz eines Kapitels einer wissenschaftlichen Arbeit auf ${langName()}, ausschließlich aus den gelieferten GEPRÜFTEN FAKTEN.
                - Verwende jeden Fakt, jeweils in einem eigenen Satz mit seiner Quellennummer einzeln dahinter: [3].
                - Bleib konkret: übernimm Namen, Zahlen, Versionen und Einzelheiten aus den Fakten, keine allgemeinen Floskeln.
                - Schreibe keine Zitate ab und keine Kennzeichnungen wie „Quelle“ oder „Beleg“.
                - Kein eigenes Vorwissen, keine neuen Zahlen oder Jahreszahlen.
                - Keine Überschrift, keine Einleitung zur Gesamtfrage, kein Fazit.
                - Ordne die Sätze so, dass ein zusammenhängender Absatz entsteht.
            """.trimIndent() else """
                You write one paragraph of a chapter of a scientific paper in ${langName()}, using only the VERIFIED FACTS provided.
                - Use every fact, each in its own sentence with its source number right after it: [3].
                - Be specific: keep names, numbers, versions and details from the facts, no generic filler.
                - Do not copy quotes and do not write labels such as "source" or "evidence".
                - No prior knowledge, no new numbers or years.
                - No heading, no introduction to the whole question, no conclusion.
                - Order the sentences so that they form one coherent paragraph.
                - Write every word in ${langName()}.
            """.trimIndent()
            val part = if (batches.size > 1) (if (de) " (Absatz ${bi + 1} von ${batches.size})" else " (paragraph ${bi + 1} of ${batches.size})") else ""
            val usr = if (de) "Frage: $question\nKapitel: $title$part\n\nGEPRÜFTE FAKTEN:\n${batch.joinToString("\n") { factLine(it) }}\n\nSchreibe jetzt den Absatz:"
                else "Question: $question\nChapter: $title$part\n\nVERIFIED FACTS:\n${batch.joinToString("\n") { factLine(it) }}\n\nWrite the paragraph now:"
            val raw = gen(sys, usr, null, temperature = 0.1f, maxTokens = (90 * batch.size + 60).coerceAtMost(1100),
                onToken = onStreamToken).trim()
            Log.i("VeritasPlan", "Schreiben \"$title\" ${bi + 1}/${batches.size}: ${batch.size} Fakten, Prompt ${usr.length} Zeichen, " +
                "Text ${raw.length} Zeichen: ${raw.take(120)}")
            answer.append(cutSectionText(raw)).append("\n\n")
            onStreamToken("\n\n")
        }
        return answer.toString().trim()
    }

    companion object {
        private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
            Result.success(block())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }

        /**
         * Abschnittstext ohne eigene Ueberschrift; beginnt das Modell darin schon den naechsten Abschnitt ("… nicht.## Kosten"),
         * endet der Text davor. Ein einzelnes '#' mitten im Satz ("C# ", "F# ") schneidet NICHT ab.
         */
        internal fun cutSectionText(raw: String): String {
            val t = MARKER_ECHO.replace(raw, "").lines().dropWhile { it.isBlank() || it.trimStart().startsWith("#") }.joinToString("\n").trim()
            val k = INLINE_HEADING.find(t)?.range?.first ?: return t
            return t.substring(0, k).trim()
        }

        private val INLINE_HEADING = Regex("(?m)^#{1,6}\\s|#{2,6}\\s")

        /** Hinweise auf ein Wiki oder eine Dokumentation im Host bzw. Titel. */
        private val SITE_HOST = Regex("(?:^|[.-])(?:wiki|fandom|docs?|documentation|wikidot|miraheze|gitbook|readthedocs)(?:$|[.-])|wiki")
        private val SITE_TITLE = Regex("(?i)\\b(?:wiki|fandom|docs|documentation|dokumentation|handbook|handbuch)\\b")
        /** Teile eines Hostnamens, die keinen Namen tragen. */
        private val SITE_WORDS = setOf("wiki", "fandom", "docs", "documentation", "wikidot", "miraheze", "gitbook", "readthedocs", "github", "official")

        /** Kennzeichnung aus der Faktenliste, die das Modell in den Text uebernimmt ("as confirmed by several sources"). */
        private val MARKER_ECHO = Regex("(?i),?\\s*\\(?(?:as |wie )?(?:confirmed by several sources|mehrfach belegt)\\)?")

        private val OVERVIEW = Regex("(?i)zusammenfass|fasse\\b.*\\bzusammen|überblick|ueberblick|worum geht|wovon handel|" +
            "hauptaussage|kernaussage|kernthese|inhaltsangabe|summar|overview|main points|key points|key takeaways|what is (?:it|this|that|the)(?: \\w+)? about")

        /** Fragt nach Inhalt oder Zusammenfassung der Dokumente insgesamt statt nach einem bestimmten Punkt. */
        fun isOverviewQuestion(question: String): Boolean = OVERVIEW.containsMatchIn(question)

        /** Abstand der Reranker-Bewertung zum besten Abschnitt, ab dem ein Abschnitt eigener Dokumente wegfaellt. */
        private const val RELEVANCE_MARGIN = 1.8f

        /** Wie RELEVANCE_MARGIN, fuer die Abschnitte eines Kapitels der geplanten Recherche (Webseiten streuen mehr). */
        private const val CHAPTER_MARGIN = 2.5f

        /** Woerter aus Kapitelueberschriften, die nichts ueber den Inhalt sagen. */
        private val CHAPTER_FILLER = setOf("einleitung", "einführung", "grundlagen", "überblick", "aktuelle", "entwicklungen",
            "offene", "fragen", "ausblick", "fazit", "introduction", "overview", "current", "developments", "trends", "future",
            "directions", "questions", "research", "analysis", "conclusion", "background", "basics", "methodology", "implications")

        /** Abstand einzelner Saetze zum besten Satz eines Kapitels (Saetze streuen staerker als Abschnitte). */
        private const val SENTENCE_MARGIN = 3.5f

        /** "Kapitel 3", "Chapter 12", "Abschnitt 4" in der Frage. */
        private val CHAPTER_REF = Regex("(?i)\\b(?:kapitel|teil|abschnitt|chapter|part|section|lektion|unit)\\s+(\\d{1,3})\\b")

        /** Woerter von Ueberblicksfragen, die kein Thema nennen. */
        private val OVERVIEW_FILLER = setOf(
            "dokument", "dokuments", "dokumente", "dokumenten", "buches", "texts", "textes", "kapitel", "kapitels", "abschnitt",
            "abschnitts", "inhalt", "inhalte", "inhalts", "zusammen", "wichtigsten", "wesentlichen", "kurz", "kurze", "bitte",
            "document", "chapter", "section", "about", "content", "contents", "briefly", "please", "paper", "artikel", "article",
            "datei", "lehrbuch", "skript", "studie", "bericht", "worum", "wovon", "handelt", "dreht", "insgesamt"
        )

        // Bausteine eines Kapitelplans im JSON (geschweifte Klammern escapt, sonst lehnt Android-ICU das Muster ab)
        private const val JSON_STR = "\"((?:[^\"\\\\]|\\\\.)*)\""
        private val PLAN_CHAPTER = Regex("\\{\\s*\"title\"\\s*:\\s*$JSON_STR\\s*,\\s*\"queries\"\\s*:\\s*\\[((?:\\s*\"(?:[^\"\\\\]|\\\\.)*\"\\s*,?)*)\\s*\\]\\s*\\}")
        private val PLAN_STRING = Regex(JSON_STR)
        private val PLAN_EN_QUERY = Regex("\"en_query\"\\s*:\\s*$JSON_STR")

        private fun jsonString(raw: String): String? =
            runCatching { Json.decodeFromString<String>("\"$raw\"") }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }

        /** Vollstaendige Kapitel (Titel, Suchanfragen) und en_query aus einem abgeschnittenen JSON-Plan. */
        internal fun salvagePlanParts(out: String): Pair<List<Pair<String, List<String>>>, String> {
            val chapters = PLAN_CHAPTER.findAll(out).mapNotNull { m ->
                val title = jsonString(m.groupValues[1]) ?: return@mapNotNull null
                title to PLAN_STRING.findAll(m.groupValues[2]).mapNotNull { jsonString(it.groupValues[1]) }.toList()
            }.toList()
            return chapters to (PLAN_EN_QUERY.find(out)?.let { jsonString(it.groupValues[1]) }.orEmpty())
        }

        private val WIKI_HEADING = Regex("(?m)^\\s*={2,4}\\s*(.+?)\\s*={2,4}\\s*$")
        val GENERIC_HEADINGS = setOf("literatur", "weblinks", "einzelnachweise", "siehe auch", "anmerkungen", "quellen",
            "references", "external links", "see also", "further reading", "notes", "bibliography", "weiterführende literatur")
        val SENTENCE_END = Regex("(?<=\\p{L}{2}[.!?]|[\\])\\d][.!?])\\s+(?=\\p{Lu})|(?<=[。！？])\\s*(?=\\S)|" +
            "(?<=[.!?؟।])\\s+(?=[\\u0600-\\u06FF\\u0590-\\u05FF\\u0900-\\u097F\\u0E00-\\u0E7F\\u3400-\\u9FFF\\u3040-\\u30FF\\uAC00-\\uD7AF])|\\n+")
        val SPACES = Regex("\\s+")
        val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
        /** Fussnoten, Literaturangaben, Links: keine Aussagen. */
        val NOT_A_STATEMENT = Regex("\\[\\d+]|https?://|www\\.|ISBN|\\bS\\. \\d|\\bpp?\\. \\d|\\bVgl\\.|\\bHrsg\\.|\\b(?:Ihre?[mnrs]?|Ihnen)\\b|\\b(?:Klicken|Kontaktieren|Melden Sie|Erfahren Sie)\\b")
        val QUESTION_FILLER = setOf("sowie", "wieder", "welche", "welcher", "welches", "werden", "durch", "einer", "eines",
            "zwischen", "aktuell", "heute", "gibt", "which", "where", "about", "their", "there", "these")
        /** Klammer zu ohne Klammer auf davor: Satz beginnt mitten in einer Klammer. */
        val WS_RUN = Regex("\\s+")
        val OPEN_FRAGMENT = Regex("^[^(]*\\)")

        /** Seitenbausteine: Nutzungsbedingungen, Lizenz- und Datenschutzhinweise, Selbstbeschreibung der Website. */
        val BOILERPLATE = Regex("(?i)terms of (?:service|use)|privacy policy|cookie (?:policy|settings|consent|notice)|all rights reserved|your use of|subject to our|" +
            "this (?:page|website|site|wiki) (?:is|was|contains|provides)|see this page|(?:is|are) a (?:publicly accessible|public|online)[^.]{0,40}(?:wiki|website|collaboration)|" +
            "\\bwiki is\\b|editable website|revert war|\\bvandalism\\b|feel free to|cross-references?\\b|sign up|subscribe|newsletter|click here|read more|" +
            "\\bprovided as is\\b|without (?:any )?warrant|merchantability|fitness for a particular|limitation of liability|indemnif|you agree|we reserve the right|" +
            "virtual (?:items|currency)|free[- ]trial|your subscription|\\b(?:wiki|forum|site) moderators?\\b|\\bfandom\\b|not necessarily (?:been )?reviewed|" +
            "grant (?:this|a|the) licen[cs]e|necessary rights|cannot guarantee the (?:validity|accuracy)|" +
            "nutzungsbedingungen|datenschutzerklärung|alle rechte vorbehalten|diese (?:seite|website) (?:ist|enthält|bietet)|hier klicken|weiterlesen|" +
            "ohne (?:jede )?gewähr|haftungsausschluss|" +
            // Cookie- und Werbehinweise ("We use this information to enhance content, advertising …")
            "\\bwe (?:and our partners )?(?:use|collect|share) (?:this|your|the|such) (?:information|data)\\b|\\bwe use cookies\\b|" +
            "\\b(?:enhance|personali[sz]e) (?:content|ads|advertising)\\b|\\badvertising partners\\b|\\bpersonali[sz]ed (?:ads|advertising)\\b")

        /** Rechtstexte als ganze Seite: AGB, Lizenz, Datenschutz, Haftungsausschluss. */
        val LEGAL_PAGE = Regex("(?i)/(?:terms|tos|legal|eula|licen[cs]e|privacy|disclaimer|polic(?:y|ies)|agb|impressum|datenschutz)(?:[-_/.?#]|$)")
        val LEGAL_TITLE = Regex("(?i)terms of (?:service|use)|privacy policy|end[- ]user licen[cs]e|\\beula\\b|disclaimer|nutzungsbedingungen|datenschutzerklärung|\\bagb\\b|impressum")

        fun isLegalPage(d: ScrapedDocument): Boolean =
            d.sourceType != SourceType.WIKIPEDIA && (LEGAL_PAGE.containsMatchIn(d.url) || LEGAL_TITLE.containsMatchIn(d.title))

        private const val ADJ_EN = "(?:very|really|term|research|short|long|brief|detailed|comprehensive|in-depth|thorough|deep|full|complete|extensive|scientific|academic|critical|technical|good|well-structured)"
        private const val DOC_EN = "(?:analysis|essay|report|overview|summary|paper|article|text|explanation|research|study|review|thesis|guide|breakdown|deep dive)"
        private const val ADJ_DE = "(?:kurze[nmrs]?|lange[nmrs]?|ausführliche[nmrs]?|detaillierte[nmrs]?|umfassende[nmrs]?|wissenschaftliche[nmrs]?|tiefgehende[nmrs]?|kritische[nmrs]?|gute[nmrs]?)"
        private const val DOC_DE = "(?:analyse|aufsatz|bericht|überblick|zusammenfassung|text|\\p{L}*arbeit|erklärung|essay|artikel|recherche|ausarbeitung)"

        /** Arbeitsauftrag vor dem eigentlichen Thema: "write me a detailed analysis about …", "Schreibe eine wissenschaftliche Arbeit über …". */
        private val REQUEST_PREFIX = listOf(
            Regex("(?i)^(?:please\\s+)?(?:(?:can|could|would) you\\s+(?:please\\s+)?)?(?:write|give|create|make|draft|prepare|compose|produce|do|generate)(?:\\s+(?:me|us))?\\s+(?:an?\\s+|the\\s+)?(?:$ADJ_EN[\\s,]+(?:and\\s+)?)*$DOC_EN\\s+(?:about|on|of|regarding|concerning|into|for)\\s+(?:the\\s+topic\\s+)?"),
            Regex("(?i)^(?:please\\s+)?(?:(?:can|could|would) you\\s+(?:please\\s+)?)?(?:explain|describe|analy[sz]e|summari[sz]e|research|investigate|discuss|tell me about|i want to know about|i'd like to know about)(?:\\s+(?:to\\s+)?me)?\\s+"),
            Regex("(?i)^(?:bitte\\s+)?(?:schreib(?:e)?|erstell(?:e)?|verfass(?:e)?|mach(?:e)?|gib)(?:\\s+mir)?(?:\\s+bitte)?\\s+(?:eine?n?\\s+)?(?:$ADJ_DE[\\s,]+(?:und\\s+)?)*$DOC_DE\\s+(?:über|zu|zum|zur|von|zu dem thema)\\s+"),
            Regex("(?i)^(?:bitte\\s+)?(?:erklär(?:e)?|beschreib(?:e)?|analysier(?:e)?|recherchier(?:e)?|untersuch(?:e)?)(?:\\s+mir)?(?:\\s+bitte)?\\s+")
        )

        /**
         * Thema der Frage ohne den Arbeitsauftrag davor. Gesucht wird nach dem Thema; "detailed analysis" in der
         * Suchanfrage bringt Anleitungen zum Schreiben einer Analyse statt Seiten ueber das Thema.
         */
        fun topicOf(question: String): String {
            var t = question.trim()
            for (r in REQUEST_PREFIX) {
                val m = r.find(t) ?: continue
                val rest = t.substring(m.range.last + 1).trim()
                if (rest.length >= 3) { t = rest; break }
            }
            return t.trimEnd('?', '.', '!', ' ')
                .replace(Regex("(?i)[,\\s]+(?:please|bitte)$"), "")
                .trimEnd(',', ';', '?', '.', '!', ' ')
                .trim()
                .ifBlank { question.trim() }
        }

        /** Ein Satz, der nichts ueber das Thema sagt, sondern ueber die Website, auf der er steht. */
        fun isBoilerplate(sentence: String): Boolean =
            BOILERPLATE.containsMatchIn(sentence) || com.veritas.localresearch.verification.DeterministicVerifier.PROMO_REGEX.containsMatchIn(sentence) ||
                // Einleitung einer Liste ("… several ways to play:"): der Inhalt steht erst danach
                sentence.trimEnd().endsWith(":")

        private val PORTAL_HINT = Regex("(?i)\\bunblocked\\b|\\b(?:free )?online games\\b|\\bio games\\b|\\bplay (?:now|for free|online)\\b|\\bmore games\\b|\\bsimilar games\\b")

        /**
         * Seite eines Spieleportals oder Werbeseite: der Titel nennt ein Portal ("… Unblocked", "Play Online") oder der
         * Text enthaelt viele Werbesaetze. Solche Seiten liefern keine Fakten.
         */
        fun isPortalPage(d: ScrapedDocument): Boolean {
            if (d.sourceType == SourceType.WIKIPEDIA) return false
            if (PORTAL_HINT.containsMatchIn(d.title)) return true
            val text = d.cleanText.take(20_000)
            val promo = com.veritas.localresearch.verification.DeterministicVerifier.PROMO_REGEX.findAll(text).count()
            return promo >= 4 || (promo >= 2 && PORTAL_HINT.findAll(text).count() >= 3)
        }
    }
}
