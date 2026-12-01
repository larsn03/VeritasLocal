package com.veritas.localresearch.rag

import com.veritas.localresearch.domain.RankedChunk
import com.veritas.localresearch.domain.TextChunk
import com.veritas.localresearch.llm.OnnxEmbedder

class HybridRetriever(
    private val ftsStore: Fts5ChunkStore,
    private val embedder: OnnxEmbedder
) {
    private val lock = Any()
    private val allChunks = LinkedHashMap<Int, TextChunk>()
    private var cachedQueryText: String? = null
    private var cachedQueryTag: String = ""
    private var cachedQueryVec: FloatArray? = null

    fun clear() {
        synchronized(lock) {
            allChunks.clear()
            cachedQueryText = null
            cachedQueryTag = ""
            cachedQueryVec = null
        }
        ftsStore.clearSession()
    }

    /** Vektoren fuer Abschnitte (leer, wenn kein Embedding-Modell geladen ist). */
    suspend fun embedChunks(chunks: List<TextChunk>, onProgress: ((Int, Int) -> Unit)? = null): List<FloatArray?> =
        if (embedder.isReady) embedder.embedBatch(chunks.map { "${it.titleWithSection}. ${it.rawText}" }, batchSize = 16, onProgress = onProgress)
        else List(chunks.size) { null }

    val embedderTag: String get() = if (embedder.isReady) embedder.modelTag else ""

    /** [precomputed]: schon berechnete Vektoren in derselben Reihenfolge (eigene Dokumente). */
    suspend fun indexChunks(newChunks: List<TextChunk>, precomputed: List<FloatArray?>? = null) {
        if (newChunks.isEmpty()) return
        val vectors = precomputed?.takeIf { it.size == newChunks.size } ?: embedChunks(newChunks)
        val enriched = newChunks.mapIndexed { idx, chunk ->
            chunk.copy(embedding = vectors.getOrNull(idx))
        }
        synchronized(lock) {
            enriched.forEach { allChunks[it.chunkId] = it }
        }
        ftsStore.insertChunks(enriched)
    }

    fun getChunkById(id: Int): TextChunk? = synchronized(lock) { allChunks[id] }
    fun getAllChunks(): List<TextChunk> = synchronized(lock) { allChunks.values.toList() }
    fun totalChunks(): Int = synchronized(lock) { allChunks.size }

    val sameTopicThreshold: Float get() = embedder.sameTopicThreshold

    suspend fun retrieveTopChunks(
        query: String,
        topK: Int = 8,
        maxPerDomain: Int = 2,
        capFor: ((TextChunk) -> Int)? = null
    ): List<RankedChunk> {
        val pool = maxOf(40, topK + 10)
        val chunkSnapshot = synchronized(lock) { allChunks.values.toList() }
        if (chunkSnapshot.isEmpty()) return emptyList()
        val chunkById = chunkSnapshot.associateBy { it.chunkId }

        // 1. BM25 Ranking via In-Memory Index
        val bm25Ids = ftsStore.searchBm25(query, limit = pool)
        val bm25RankMap = bm25Ids.withIndex().associate { (idx, id) -> id to (idx + 1) }

        // 2. Semantisches Ranking via ONNX Cosine Similarity im RAM (Query-Vektor + Modellkennung gecacht)
        val currentTag = embedderTag
        val queryVec = if (embedder.isReady) {
            val cached = synchronized(lock) {
                if (cachedQueryText == query && cachedQueryTag == currentTag) cachedQueryVec else null
            }
            cached ?: embedder.embed(query)?.also {
                synchronized(lock) {
                    cachedQueryText = query
                    cachedQueryTag = currentTag
                    cachedQueryVec = it
                }
            }
        } else {
            null
        }
        // Nur Chunks mit echtem Embedding und positiver Aehnlichkeit erhalten einen semantischen Rang
        val semanticScored = if (queryVec != null) {
            chunkSnapshot
                .mapNotNull { c ->
                    val vec = c.embedding ?: return@mapNotNull null
                    val sim = OnnxEmbedder.cosineSimilarity(queryVec, vec)
                    if (sim > 0f) c.chunkId to sim else null
                }
                .sortedByDescending { it.second }
                .take(pool)
        } else {
            emptyList()
        }
        val semanticRankMap = semanticScored.withIndex().associate { (idx, pair) -> pair.first to (idx + 1) }
        val semanticScoreMap = semanticScored.toMap()

        // 3. Cross-Source-Korrelation (Tokens einmal vorab berechnen statt O(N^2) Regex)
        val candidateIds = (bm25Ids + semanticScored.take(pool - 5).map { it.first }).distinct()
        val candidates = candidateIds.mapNotNull { chunkById[it] }
        val keyTokensById = candidates.associate { c -> c.chunkId to extractKeyTokens(c.rawText) }

        val rrfK = 60f
        val scored = candidates.map { chunk ->
            val bm25Rank = bm25RankMap[chunk.chunkId]
            val semRank = semanticRankMap[chunk.chunkId]
            val semScore = semanticScoreMap[chunk.chunkId] ?: 0f

            val rrfBm25 = bm25Rank?.let { 1f / (rrfK + it) } ?: 0f
            val rrfSem = semRank?.let { 1f / (rrfK + it) } ?: 0f

            val corroboratingDomains = countCorroboratingDomains(chunk, candidates, keyTokensById)
            val crossBoost = 1f + (corroboratingDomains * 0.18f).coerceAtMost(0.45f)

            RankedChunk(
                chunk = chunk,
                bm25Rank = bm25Rank,
                semanticScore = semScore,
                crossSourceDomains = corroboratingDomains,
                finalScore = (rrfBm25 + rrfSem * 1.15f) * crossBoost
            )
        }.sortedByDescending { it.finalScore }

        // 4. Strenge Kontext-Diaet: Max. `maxPerDomain` Chunks derselben Domain
        val domainCounts = HashMap<String, Int>()
        val selected = mutableListOf<RankedChunk>()
        for (item in scored) {
            val count = domainCounts.getOrDefault(item.chunk.domain, 0)
            if (count < (capFor?.invoke(item.chunk) ?: maxPerDomain)) {
                selected.add(item)
                domainCounts[item.chunk.domain] = count + 1
                if (selected.size >= topK) break
            }
        }
        return selected
    }

    private fun countCorroboratingDomains(
        target: TextChunk,
        pool: List<TextChunk>,
        keyTokensById: Map<Int, Set<String>>
    ): Int {
        val targetTokens = keyTokensById[target.chunkId].orEmpty()
        val targetBase = baseDomain(target.domain)
        val matchedDomains = HashSet<String>()

        for (other in pool) {
            val otherBase = baseDomain(other.domain)
            if (otherBase == targetBase) continue
            val targetVec = target.embedding
            val otherVec = other.embedding
            val isSimilar = if (targetVec != null && otherVec != null) {
                OnnxEmbedder.cosineSimilarity(targetVec, otherVec) >= embedder.sameTopicThreshold - 0.02f
            } else {
                val otherTokens = keyTokensById[other.chunkId].orEmpty()
                val overlap = targetTokens.intersect(otherTokens).size
                val union = (targetTokens.size + otherTokens.size - overlap).coerceAtLeast(1)
                overlap >= 4 && (overlap.toFloat() / union) >= 0.18f
            }
            if (isSimilar) matchedDomains.add(otherBase)
        }
        return matchedDomains.size
    }

    private fun baseDomain(domain: String): String {
        val clean = domain.lowercase().trim().removePrefix("www.")
        val parts = clean.split('.')
        return if (parts.size >= 3) parts.takeLast(2).joinToString(".") else clean
    }

    private fun extractKeyTokens(text: String): Set<String> =
        WORD_REGEX.findAll(text.lowercase())
            .map { it.value }
            .filter { it.length >= 4 && it !in STOPWORDS }
            .toSet()

    private companion object {
        val WORD_REGEX = Regex("[\\p{L}\\p{N}]+")
        val STOPWORDS = setOf(
            "dass", "eine", "einer", "einem", "einen", "eines", "sind", "wird", "werden", "wurde", "wurden", "auch", "sich",
            "oder", "aber", "nicht", "noch", "dies", "diese", "dieser", "dieses", "durch", "über", "unter", "nach", "beim",
            "sowie", "kann", "können", "haben", "sein", "seine", "ihre", "mehr", "sehr",
            "that", "this", "with", "from", "have", "been", "were", "their", "there", "which", "about", "into", "also", "they", "more"
        )
    }
}
