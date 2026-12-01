package com.veritas.localresearch.llm

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.coroutines.coroutineContext
import kotlin.math.sqrt

class OnnxEmbedder {

    private data class ModelState(
        val env: OrtEnvironment,
        val session: OrtSession,
        val tokenizer: EmbeddingTokenizer,
        val usesE5Prefixes: Boolean,
        val padId: Long,
        val sameTopicThreshold: Float,
        val modelTag: String
    )

    private val lock = ReentrantLock()
    private val closed = AtomicBoolean(false)

    @Volatile
    private var state: ModelState? = null

    /** Kosinus-Schwelle fuer "gleiches Thema"; e5 liefert insgesamt hoehere Aehnlichkeiten als MiniLM. */
    val sameTopicThreshold: Float get() = state?.sameTopicThreshold ?: 0.74f

    /** Kennung des geladenen Modells; gespeicherte Vektoren gelten nur fuer dieselbe Kennung. */
    val modelTag: String get() = state?.modelTag.orEmpty()

    val isReady: Boolean get() = !closed.get() && state != null

    suspend fun load(modelFile: File, vocabFile: File): Boolean = withContext(Dispatchers.IO) {
        if (closed.get() || !modelFile.exists() || !vocabFile.exists()) return@withContext false
        lock.withLock {
            if (closed.get()) return@withLock false
            closeInternalLocked()
            if (!modelFile.exists() || !vocabFile.exists()) return@withLock false
            var createdSession: OrtSession? = null
            try {
                val e = OrtEnvironment.getEnvironment()
                runCatching { e.setTelemetry(false) }
                val cores = Runtime.getRuntime().availableProcessors()
                val android = System.getProperty("java.vendor").orEmpty().contains("Android", ignoreCase = true)
                val threads = if (android) (cores / 2).coerceIn(2, 4) else (cores - 2).coerceIn(2, 8)
                createdSession = OrtSession.SessionOptions().use { opts ->
                    opts.setIntraOpNumThreads(threads)
                    opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    e.createSession(modelFile.absolutePath, opts)
                }
                val multilingual = vocabFile.name.endsWith(".json")
                val tok: EmbeddingTokenizer = if (multilingual) UnigramTokenizer(vocabFile) else WordPieceTokenizer(vocabFile)
                val isE5 = multilingual && modelFile.name.contains("e5", ignoreCase = true)
                state = ModelState(
                    env = e,
                    session = createdSession,
                    tokenizer = tok,
                    usesE5Prefixes = isE5,
                    padId = tok.padId,
                    sameTopicThreshold = if (isE5) 0.88f else 0.74f,
                    modelTag = "${modelFile.name}:${modelFile.length()}:${vocabFile.length()}"
                )
                true
            } catch (e: CancellationException) {
                runCatching { createdSession?.close() }
                closeInternalLocked()
                throw e
            } catch (_: Throwable) {
                runCatching { createdSession?.close() }
                closeInternalLocked()
                false
            }
        }
    }

    suspend fun embed(text: String, isQuery: Boolean = true): FloatArray? =
        embedBatch(listOf(text), batchSize = 1, isQuery = isQuery).firstOrNull()

    suspend fun embedBatch(
        texts: List<String>,
        batchSize: Int = 16,
        isQuery: Boolean = false,
        onProgress: ((done: Int, total: Int) -> Unit)? = null
    ): List<FloatArray?> = withContext(Dispatchers.Default) {
        val snap = state
        if (texts.isEmpty() || closed.get() || snap == null) return@withContext List(texts.size) { null }
        val results = arrayOfNulls<FloatArray>(texts.size)

        // Tokenisierung ausserhalb des Session-Locks mit konsistentem Modell-Snapshot
        val prefix = if (!snap.usesE5Prefixes) "" else if (isQuery) "query: " else "passage: "
        val encodedAll = texts.map { snap.tokenizer.tokenize(prefix + it, maxLength = 256) }

        val safeBatch = batchSize.coerceAtLeast(1)
        var offset = 0
        while (offset < encodedAll.size) {
            coroutineContext.ensureActive()
            val end = (offset + safeBatch).coerceAtMost(encodedAll.size)
            val slice = encodedAll.subList(offset, end)
            val batchVectors = runBatchLocked(snap, slice)
            for (i in batchVectors.indices) {
                results[offset + i] = batchVectors[i]
            }
            offset = end
            onProgress?.invoke(offset, encodedAll.size)
        }
        results.toList()
    }

    private fun runBatchLocked(expectedState: ModelState, batch: List<TokenizedInput>): List<FloatArray?> {
        lock.withLock {
            if (closed.get() || state !== expectedState) return List(batch.size) { null }
            val s = expectedState.session
            val e = expectedState.env

            val bSize = batch.size
            val maxLen = batch.maxOf { it.inputIds.size }.coerceAtLeast(1)
            val total = bSize * maxLen

            // Korrekte Padding-Token-ID: 1L (<pad>) fuer XLM-R/E5, 0L ([PAD]) fuer BERT/MiniLM
            val flatIds = LongArray(total) { expectedState.padId }
            val flatMask = LongArray(total)
            val needTypes = "token_type_ids" in s.inputNames
            val flatTypes = if (needTypes) LongArray(total) else null

            for (b in 0 until bSize) {
                val item = batch[b]
                val base = b * maxLen
                System.arraycopy(item.inputIds, 0, flatIds, base, item.inputIds.size)
                System.arraycopy(item.attentionMask, 0, flatMask, base, item.attentionMask.size)
                if (flatTypes != null) {
                    System.arraycopy(item.tokenTypeIds, 0, flatTypes, base, item.tokenTypeIds.size)
                }
            }

            val shape = longArrayOf(bSize.toLong(), maxLen.toLong())
            val tensors = ArrayList<OnnxTensor>(3)
            return try {
                val inputIdsTensor = OnnxTensor.createTensor(e, LongBuffer.wrap(flatIds), shape).also(tensors::add)
                val maskTensor = OnnxTensor.createTensor(e, LongBuffer.wrap(flatMask), shape).also(tensors::add)
                val inputs = buildMap<String, OnnxTensor> {
                    put("input_ids", inputIdsTensor)
                    put("attention_mask", maskTensor)
                    if (flatTypes != null) {
                        put("token_type_ids", OnnxTensor.createTensor(e, LongBuffer.wrap(flatTypes), shape).also(tensors::add))
                    }
                }
                s.run(inputs).use { ortRes ->
                    when (val raw = ortRes[0].value) {
                        is Array<*> -> {
                            val first = raw.firstOrNull()
                            when (first) {
                                is Array<*> -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val tensor3d = raw as Array<Array<FloatArray>>
                                    List(bSize) { b ->
                                        meanPoolAndNormalize(tensor3d[b], batch[b].attentionMask)
                                    }
                                }
                                is FloatArray -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val tensor2d = raw as Array<FloatArray>
                                    List(bSize) { b -> l2Normalize(tensor2d[b].copyOf()) }
                                }
                                else -> List(bSize) { null }
                            }
                        }
                        else -> List(bSize) { null }
                    }
                }
            } catch (_: Exception) {
                List(bSize) { null }
            } finally {
                for (t in tensors) runCatching { t.close() }
            }
        }
    }

    private fun meanPoolAndNormalize(tokens: Array<FloatArray>, mask: LongArray): FloatArray {
        val dim = tokens.firstOrNull()?.size ?: return FloatArray(0)
        val pooled = FloatArray(dim)
        var validTokens = 0f

        val limit = minOf(tokens.size, mask.size)
        for (i in 0 until limit) {
            if (mask[i] == 1L) {
                validTokens += 1f
                val vec = tokens[i]
                for (d in 0 until dim) pooled[d] += vec[d]
            }
        }
        if (validTokens > 0f) {
            for (d in 0 until dim) pooled[d] /= validTokens
        }
        return l2Normalize(pooled)
    }

    private fun l2Normalize(vec: FloatArray): FloatArray {
        var normSq = 0f
        for (v in vec) normSq += v * v
        val norm = sqrt(normSq).coerceAtLeast(1e-9f)
        for (d in vec.indices) vec[d] /= norm
        return vec
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        thread(name = "onnx-cleanup", isDaemon = false) {
            lock.withLock {
                closeInternalLocked()
            }
        }
    }

    private fun closeInternalLocked() {
        val old = state
        state = null
        runCatching { old?.session?.close() }
    }

    companion object {
        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            if (a.size != b.size || a.isEmpty()) return 0f
            var dot = 0f
            for (i in a.indices) dot += a[i] * b[i]
            return dot // Bereits L2-normalisiert
        }
    }
}
