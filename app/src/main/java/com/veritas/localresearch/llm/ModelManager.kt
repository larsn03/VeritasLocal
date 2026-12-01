package com.veritas.localresearch.llm

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import com.veritas.localresearch.i18n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

data class ModelPreset(
    val id: String,
    val displayName: String,
    /** Schluessel der Kurzbeschreibung in den Sprachtabellen. */
    val noteKey: String = "",
    val fileName: String,
    val downloadUrl: String,
    val approxSizeMb: Int,
    val minRamGb: Int,
    val isEmbedding: Boolean = false,
    val extraVocabUrl: String? = null,
    /** Dateiname des Tokenizers (vocab.txt fuer WordPiece, tokenizer.json fuer SentencePiece). */
    val vocabFileName: String = "minilm_vocab.txt",
    val isReranker: Boolean = false,
    /** Optionaler erwarteter SHA-256-Hash (Hex, kleingeschrieben) zur Integritaetspruefung. */
    val expectedSha256: String? = null,
    val expectedVocabSha256: String? = null
) {
    val label: String get() = if (noteKey.isEmpty()) displayName else "$displayName • ${tr(noteKey)}"
}

class ModelManager(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(false)
        .build()

    val modelsDir: File = File(context.filesDir, "models").apply {
        mkdirs()
        // Reste abgebrochener Downloads (Prozess beendet): Teildateien werden nie fortgesetzt, nach sechs Stunden weg
        val cutoff = System.currentTimeMillis() - 6 * 3600_000L
        listFiles { f -> f.isFile && f.name.endsWith(".part") && f.lastModified() < cutoff }?.forEach { it.delete() }
    }

    val presets: List<ModelPreset> = listOf(
        ModelPreset(
            id = "qwen3-0.6b",
            displayName = "Qwen3 0.6B (Q4_K_M)",
            noteKey = "m_qwen06",
            fileName = "Qwen3-0.6B-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/unsloth/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_K_M.gguf",
            approxSizeMb = 400,
            minRamGb = 3
        ),
        ModelPreset(
            id = "qwen3-1.7b",
            displayName = "Qwen3 1.7B (Q4_K_M)",
            noteKey = "m_qwen17",
            fileName = "Qwen3-1.7B-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/unsloth/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_K_M.gguf",
            approxSizeMb = 1110,
            minRamGb = 6
        ),
        ModelPreset(
            id = "qwen3-4b",
            displayName = "Qwen3 4B (Q4_K_M)",
            noteKey = "m_qwen4",
            fileName = "Qwen3-4B-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf",
            approxSizeMb = 2500,
            minRamGb = 8
        ),
        ModelPreset(
            id = "qwen3.5-2b",
            displayName = "Qwen3.5 2B (Q4_K_M)",
            noteKey = "m_qwen35_2",
            fileName = "Qwen3.5-2B-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf",
            approxSizeMb = 1280,
            minRamGb = 6
        ),
        ModelPreset(
            id = "qwen3.5-4b",
            displayName = "Qwen3.5 4B (Q4_K_M)",
            noteKey = "m_qwen35_4",
            fileName = "Qwen3.5-4B-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf",
            approxSizeMb = 2741,
            minRamGb = 8
        ),
        ModelPreset(
            id = "nemotron3-nano-4b",
            displayName = "NVIDIA Nemotron 3 Nano 4B (Q4_K_M)",
            noteKey = "m_nemotron",
            fileName = "NVIDIA-Nemotron3-Nano-4B-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/nvidia/NVIDIA-Nemotron-3-Nano-4B-GGUF/resolve/main/NVIDIA-Nemotron3-Nano-4B-Q4_K_M.gguf",
            approxSizeMb = 2837,
            minRamGb = 8
        ),
        ModelPreset(
            id = "lfm3-1.7b",
            displayName = "Liquid LFM3 1.7B (Q4_K_M)",
            noteKey = "m_lfm",
            fileName = "LFM3-1.7B-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/main/LFM3-1.7B-Q4_K_M.gguf",
            approxSizeMb = 1100,
            minRamGb = 4
        ),
        ModelPreset(
            id = "e5-small-onnx",
            displayName = "multilingual-e5-small (ONNX Quantized)",
            noteKey = "m_e5s",
            fileName = "multilingual_e5_small_qint8.onnx",
            downloadUrl = "https://huggingface.co/Xenova/multilingual-e5-small/resolve/main/onnx/model_quantized.onnx",
            approxSizeMb = 135,
            minRamGb = 4,
            isEmbedding = true,
            extraVocabUrl = "https://huggingface.co/Xenova/multilingual-e5-small/resolve/main/tokenizer.json",
            vocabFileName = "e5_tokenizer.json"
        ),
        ModelPreset(
            id = "e5-base-onnx",
            displayName = "multilingual-e5-base (ONNX Quantized)",
            noteKey = "m_e5b",
            fileName = "multilingual_e5_base_qint8.onnx",
            downloadUrl = "https://huggingface.co/Xenova/multilingual-e5-base/resolve/main/onnx/model_quantized.onnx",
            approxSizeMb = 280,
            minRamGb = 6,
            isEmbedding = true,
            extraVocabUrl = "https://huggingface.co/Xenova/multilingual-e5-base/resolve/main/tokenizer.json",
            vocabFileName = "e5_base_tokenizer.json"
        ),
        ModelPreset(
            id = "mmarco-reranker-onnx",
            displayName = "mmarco-mMiniLMv2-L12 (ONNX int8)",
            noteKey = "m_mmarco",
            fileName = "mmarco_reranker_qint8.onnx",
            downloadUrl = if (isArm64) {
                "https://huggingface.co/cross-encoder/mmarco-mMiniLMv2-L12-H384-v1/resolve/main/onnx/model_qint8_arm64.onnx"
            } else {
                "https://huggingface.co/cross-encoder/mmarco-mMiniLMv2-L12-H384-v1/resolve/main/onnx/model_quint8_avx2.onnx"
            },
            approxSizeMb = 136,
            minRamGb = 4,
            extraVocabUrl = "https://huggingface.co/cross-encoder/mmarco-mMiniLMv2-L12-H384-v1/resolve/main/tokenizer.json",
            vocabFileName = "mmarco_tokenizer.json",
            isReranker = true
        ),
        ModelPreset(
            id = "minilm-onnx",
            displayName = "all-MiniLM-L6-v2 (ONNX Quantized)",
            noteKey = "m_minilm",
            fileName = "minilm_l6_v2_qint8.onnx",
            downloadUrl = "https://huggingface.co/Xenova/all-MiniLM-L6-v2/resolve/main/onnx/model_quantized.onnx",
            approxSizeMb = 23,
            minRamGb = 4,
            isEmbedding = true,
            extraVocabUrl = "https://huggingface.co/Xenova/all-MiniLM-L6-v2/resolve/main/vocab.txt"
        )
    )

    fun getDeviceTotalRamGb(): Int {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return ((info.totalMem / (1024.0 * 1024.0 * 1024.0)) + 0.5).toInt()
    }

    fun getFile(preset: ModelPreset): File = File(modelsDir, preset.fileName)
    fun getVocabFile(preset: ModelPreset): File = File(modelsDir, preset.vocabFileName)

    fun isPresetInstalled(preset: ModelPreset): Boolean {
        val mainOk = getFile(preset).let { it.exists() && it.length() > 0L }
        if (!mainOk) return false
        return if (preset.extraVocabUrl != null) {
            getVocabFile(preset).let { it.exists() && it.length() > 0L }
        } else {
            true
        }
    }

    fun listLocalGgufFiles(): List<File> =
        modelsDir.listFiles { f -> f.isFile && f.extension.equals("gguf", ignoreCase = true) }
            ?.sortedBy { it.name.lowercase(Locale.ROOT) }
            .orEmpty()

    suspend fun downloadPreset(
        preset: ModelPreset,
        onProgress: (Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val neededBytes = preset.approxSizeMb.toLong() * 1024L * 1024L
            if (modelsDir.usableSpace in 1 until neededBytes) {
                throw IOException("Not enough free storage space (~${preset.approxSizeMb} MB required)")
            }
            // Vocab zuerst laden, damit niemals ein .onnx ohne zugehoeriges vocab.txt als installiert gilt.
            if (preset.extraVocabUrl != null) {
                downloadUrlToFile(preset.extraVocabUrl, getVocabFile(preset), preset.expectedVocabSha256) {}
            }
            val target = getFile(preset)
            downloadUrlToFile(preset.downloadUrl, target, preset.expectedSha256, onProgress)
            Result.success(target)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun importLocalGguf(uri: Uri, targetName: String): Result<File> = withContext(Dispatchers.IO) {
        val sanitizedBase = File(targetName).name
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .ifBlank { "imported_${System.currentTimeMillis()}.gguf" }
        val safeName = if (sanitizedBase.endsWith(".gguf", ignoreCase = true)) {
            sanitizedBase
        } else {
            "$sanitizedBase.gguf"
        }
        val dest = File(modelsDir, safeName)
        val tmp = File(modelsDir, "$safeName.${UUID.randomUUID()}.part")
        try {
            var totalBytes = 0L
            val magic = ByteArray(4)
            var magicRead = 0
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n == -1) break
                        if (magicRead < 4) {
                            val take = minOf(4 - magicRead, n)
                            System.arraycopy(buffer, 0, magic, magicRead, take)
                            magicRead += take
                        }
                        out.write(buffer, 0, n)
                        totalBytes += n
                    }
                }
            } ?: error(tr("model_unreadable"))
            if (totalBytes < 4 || !isGgufMagic(magic)) {
                throw IOException("Invalid GGUF file (missing GGUF header)")
            }
            moveFileAtomically(tmp, dest)
            Result.success(dest)
        } catch (e: CancellationException) {
            tmp.delete()
            throw e
        } catch (e: Exception) {
            tmp.delete()
            Result.failure(e)
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    private suspend fun downloadUrlToFile(
        url: String,
        target: File,
        expectedSha256: String?,
        onProgress: (Float) -> Unit
    ) {
        require(url.startsWith("https://")) { "Model downloads require HTTPS" }
        val tmp = File(target.parentFile, "${target.name}.${UUID.randomUUID()}.part")
        val req = Request.Builder().url(url).build()
        val call = client.newCall(req)
        // Beim Abbruch der Coroutine sofort den HTTP-Aufruf abbrechen, sonst blockiert read() bis zum Netz-Timeout
        val cancelReg = coroutineContext.job.invokeOnCompletion(onCancelling = true) { cause ->
            if (cause != null) call.cancel()
        }
        try {
            val isGguf = target.extension.equals("gguf", ignoreCase = true)
            val digest = MessageDigest.getInstance("SHA-256")
            var serverSha256: String? = null
            val magic = ByteArray(4)
            var magicRead = 0
            call.execute().use { resp ->
                if (!resp.isSuccessful) error(tr("dl_http", resp.code, url))
                // Hugging Face LFS liefert den SHA-256-Hash des Ziels im X-Linked-Etag-Header
                // (steht auf der Weiterleitung von /resolve/ zum CDN, nicht auf der Antwort des CDN)
                val linkedEtag = generateSequence(resp) { it.priorResponse }
                    .firstNotNullOfOrNull { it.header("X-Linked-Etag") }?.trim('"')?.removePrefix("W/")?.trim('"')
                if (linkedEtag != null && SHA256_HEX.matches(linkedEtag)) {
                    serverSha256 = linkedEtag.lowercase(Locale.ROOT)
                }
                val body = resp.body ?: error(tr("dl_empty_body"))
                val total = body.contentLength()
                if (total > 0 && modelsDir.usableSpace in 1 until total) {
                    throw IOException("Not enough free storage space")
                }
                body.byteStream().use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        var readTotal = 0L
                        var lastReported = 0f
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buffer)
                            if (n == -1) break
                            if (magicRead < 4) {
                                val take = minOf(4 - magicRead, n)
                                System.arraycopy(buffer, 0, magic, magicRead, take)
                                magicRead += take
                            }
                            digest.update(buffer, 0, n)
                            out.write(buffer, 0, n)
                            readTotal += n
                            if (total > 0) {
                                val pct = (readTotal.toFloat() / total).coerceIn(0f, 1f)
                                if (pct - lastReported >= 0.01f || pct >= 1f) {
                                    lastReported = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        if (total > 0 && readTotal != total) error(tr("dl_incomplete", readTotal, total))
                    }
                }
            }
            if (tmp.length() == 0L) error(tr("dl_empty", url))
            if (isGguf && (magicRead < 4 || !isGgufMagic(magic))) {
                throw IOException("Downloaded file is not a valid GGUF binary")
            }
            val actualHex = digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
            val verifyHash = expectedSha256?.lowercase(Locale.ROOT) ?: serverSha256
            if (verifyHash != null && actualHex != verifyHash) {
                throw IOException("SHA-256 mismatch for ${target.name} (expected $verifyHash, got $actualHex)")
            }
            moveFileAtomically(tmp, target)
            onProgress(1f)
        } catch (e: CancellationException) {
            call.cancel()
            tmp.delete()
            throw e
        } catch (e: Exception) {
            tmp.delete()
            // Wurde der Aufruf wegen eines Coroutine-Abbruchs abgebrochen, kommt eine IOException: als Abbruch weitergeben
            if (!coroutineContext.isActive) throw CancellationException("download cancelled").also { it.initCause(e) }
            throw e
        } finally {
            cancelReg.dispose()
        }
    }

    private fun moveFileAtomically(tmp: File, target: File) {
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                // Ausweichweg: erst in eine Temp-Datei im selben Ordner kopieren, dann umbenennen. So bleibt nie eine
                // halb geschriebene Zieldatei zurueck; scheitert es, wird die Temp-Datei geloescht.
                val copy = File(target.parentFile, "${target.name}.${UUID.randomUUID()}.part")
                try {
                    tmp.copyTo(copy, overwrite = true)
                    try {
                        Files.move(copy.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    } catch (_: Exception) {
                        if (!copy.renameTo(target)) {
                            target.delete()
                            if (!copy.renameTo(target)) throw IOException("Cannot move file to ${target.name}")
                        }
                    }
                    tmp.delete()
                } catch (e: Exception) {
                    copy.delete()
                    throw e
                }
            }
        }
    }

    companion object {
        private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")
        private val isArm64: Boolean = run {
            val arch = System.getProperty("os.arch").orEmpty().lowercase(Locale.ROOT)
            arch.contains("aarch64") || arch.contains("arm64") ||
                (System.getProperty("java.vendor").orEmpty().contains("Android", ignoreCase = true) && arch.startsWith("arm"))
        }

        private fun isGgufMagic(b: ByteArray): Boolean =
            b.size >= 4 && b[0] == 'G'.code.toByte() && b[1] == 'G'.code.toByte() &&
                b[2] == 'U'.code.toByte() && b[3] == 'F'.code.toByte()
    }
}
