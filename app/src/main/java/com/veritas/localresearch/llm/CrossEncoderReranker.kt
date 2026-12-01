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

/**
 * Cross-Encoder-Reranker (cross-encoder/mmarco-mMiniLMv2-L12-H384-v1, mehrsprachig inkl. Deutsch):
 * bewertet Frage und Abschnitt gemeinsam statt getrennt wie das Embedding und sortiert die Kandidaten
 * der hybriden Suche neu. Paarformat von XLM-R: <s> Frage </s></s> Abschnitt </s>, Ausgabe ein Logit je Paar.
 */
class CrossEncoderReranker {

    private data class RerankerState(
        val env: OrtEnvironment,
        val session: OrtSession,
        val tokenizer: UnigramTokenizer
    )

    private val lock = ReentrantLock()
    private val closed = AtomicBoolean(false)
    @Volatile private var state: RerankerState? = null

    val isReady: Boolean get() = !closed.get() && state != null

    suspend fun load(modelFile: File, tokenizerJson: File): Boolean = withContext(Dispatchers.IO) {
        if (closed.get() || !modelFile.exists() || !tokenizerJson.exists()) return@withContext false
        lock.withLock {
            if (closed.get()) return@withLock false
            unloadLocked()
            var createdSession: OrtSession? = null
            try {
                val e = OrtEnvironment.getEnvironment()
                runCatching { e.setTelemetry(false) }
                createdSession = OrtSession.SessionOptions().use { opts ->
                    opts.setIntraOpNumThreads((Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4))
                    opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    e.createSession(modelFile.absolutePath, opts)
                }
                val tok = UnigramTokenizer(tokenizerJson)
                state = RerankerState(e, createdSession, tok)
                true
            } catch (e: CancellationException) {
                runCatching { createdSession?.close() }
                unloadLocked()
                throw e
            } catch (_: Throwable) {
                runCatching { createdSession?.close() }
                unloadLocked()
                false
            }
        }
    }

    /** Logits je Text (hoeher = relevanter), in der Reihenfolge von [passages]; null, wenn nicht geladen. */
    suspend fun score(query: String, passages: List<String>, batchSize: Int = 8): FloatArray? =
        withContext(Dispatchers.Default) {
            val snap = state ?: return@withContext null
            if (closed.get()) return@withContext null
            if (passages.isEmpty()) return@withContext FloatArray(0)
            val safeBatch = batchSize.coerceAtLeast(1)
            val q = snap.tokenizer.encode(clean(query)).take(MAX_QUERY_TOKENS)
            val pairs = passages.map { p ->
                val d = snap.tokenizer.encode(clean(p)).take((MAX_LEN - q.size - 4).coerceAtLeast(0))
                LongArray(q.size + d.size + 4).also { ids ->
                    var i = 0
                    ids[i++] = BOS
                    for (t in q) ids[i++] = t.toLong()
                    ids[i++] = EOS; ids[i++] = EOS
                    for (t in d) ids[i++] = t.toLong()
                    ids[i] = EOS
                }
            }
            val out = FloatArray(passages.size)
            var off = 0
            while (off < pairs.size) {
                coroutineContext.ensureActive()
                val end = minOf(pairs.size, off + safeBatch)
                val r = runBatch(snap, pairs.subList(off, end)) ?: return@withContext null
                r.copyInto(out, off)
                off = end
            }
            out
        }

    private fun runBatch(expected: RerankerState, batch: List<LongArray>): FloatArray? = lock.withLock {
        if (closed.get() || state !== expected) return null
        val s = expected.session
        val e = expected.env
        val maxLen = batch.maxOf { it.size }.coerceAtLeast(1)
        val ids = LongArray(batch.size * maxLen) { PAD }
        val mask = LongArray(batch.size * maxLen)
        for ((b, seq) in batch.withIndex()) {
            System.arraycopy(seq, 0, ids, b * maxLen, seq.size)
            for (i in seq.indices) mask[b * maxLen + i] = 1L
        }
        val shape = longArrayOf(batch.size.toLong(), maxLen.toLong())
        val tensors = ArrayList<OnnxTensor>(3)
        try {
            val tIds = OnnxTensor.createTensor(e, LongBuffer.wrap(ids), shape).also(tensors::add)
            val tMask = OnnxTensor.createTensor(e, LongBuffer.wrap(mask), shape).also(tensors::add)
            val inputs = buildMap<String, OnnxTensor> {
                put("input_ids", tIds)
                put("attention_mask", tMask)
                if ("token_type_ids" in s.inputNames) {
                    put("token_type_ids", OnnxTensor.createTensor(e, LongBuffer.wrap(LongArray(ids.size)), shape).also(tensors::add))
                }
            }
            s.run(inputs).use { res ->
                @Suppress("UNCHECKED_CAST")
                val logits = res[0].value as Array<FloatArray>
                FloatArray(batch.size) { logits[it][0] }
            }
        } catch (_: Throwable) {
            null
        } finally {
            for (t in tensors) runCatching { t.close() }
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        thread(name = "reranker-cleanup", isDaemon = false) {
            lock.withLock { unloadLocked() }
        }
    }

    private fun unloadLocked() {
        val old = state
        state = null
        runCatching { old?.session?.close() }
    }

    private companion object {
        const val BOS = 0L
        const val PAD = 1L
        const val EOS = 2L
        const val MAX_LEN = 320
        const val MAX_QUERY_TOKENS = 48
        val SPACES = Regex("\\s+")
        fun clean(s: String) = s.replace(SPACES, " ").trim()
    }
}
