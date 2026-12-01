package com.veritas.localresearch.docs

import android.content.Context
import com.veritas.localresearch.i18n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Texterkennung (Tesseract) fuer PDF-Seiten ohne Textebene und fuer Bilder. Die Umsetzung haengt von der
 * Plattform ab (Android: Tesseract4Android mit PdfRenderer, Desktop: Tess4J mit PDFBox) und wird beim Start gesetzt.
 */
interface OcrEngine {
    /** Text der Seiten [pages] (0-basiert, null = alle), hoechstens [maxPages]. Null, wenn Tesseract nicht startet. */
    suspend fun pdfPages(bytes: ByteArray, tessdataParent: File, langs: String, pages: List<Int>?, maxPages: Int,
                         onPage: (Int, Int) -> Unit): Map<Int, String>?

    /** Text eines Bildes (JPG, PNG, WebP, BMP); null, wenn das Bild nicht lesbar ist. */
    suspend fun image(bytes: ByteArray, tessdataParent: File, langs: String): String?
}

object Ocr {
    @Volatile var engine: OcrEngine? = null

    const val MAX_PAGES = 2000

    private val downloadMutex = Mutex()
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .build()
    }

    /** Sprachen der Texterkennung: Sprache der Oberflaeche und Englisch, z. B. "deu+eng" oder "jpn+eng". */
    val LANGS: String get() = listOf(com.veritas.localresearch.i18n.I18n.current.ocr, "eng").distinct().joinToString("+")

    /** Schnelle Tesseract-Sprachdaten (Apache-2.0), je Sprache wenige MB. */
    private val FILES: List<Pair<String, String>> get() = LANGS.split('+').map {
        "$it.traineddata" to "https://github.com/tesseract-ocr/tessdata_fast/raw/main/$it.traineddata"
    }

    /** Ordner, der den Unterordner tessdata enthaelt. */
    fun dataParent(context: Context): File = File(context.filesDir, "ocr")

    /** Sprachdaten beim ersten Bedarf laden. Liefert den Ordner oder einen Fehler mit Grund. */
    suspend fun ensureData(context: Context, onStatus: (String) -> Unit): Result<File> = withContext(Dispatchers.IO) {
        downloadMutex.withLock {
            try {
                val dir = File(dataParent(context), "tessdata").apply { mkdirs() }
                for ((name, url) in FILES) {
                    val f = File(dir, name)
                    if (f.isFile && f.length() > 100_000) continue
                    onStatus(tr("ocr_lang_dl", name))
                    val req = Request.Builder().url(url)
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36")
                        .build()
                    val tmp = File(dir, "$name.${UUID.randomUUID()}.part")
                    val call = client.newCall(req)
                    try {
                        coroutineScope {
                            // Abbruch der Koroutine bricht auch den blockierenden Abruf ab (sonst bis zum Lese-Timeout)
                            val watcher = launch { try { awaitCancellation() } finally { call.cancel() } }
                            try {
                                download(call, tmp, f)
                            } finally {
                                watcher.cancel()
                            }
                        }
                    } catch (e: Throwable) {
                        tmp.delete()
                        throw e
                    }
                }
                Result.success(dataParent(context))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Abgebrochener Abruf meldet IOException("Canceled"): als Abbruch weiterreichen
                coroutineContext.ensureActive()
                Result.failure(e)
            }
        }
    }

    private suspend fun download(call: okhttp3.Call, tmp: File, f: File) {
        call.execute().use { resp ->
            if (!resp.isSuccessful) error(tr("ocr_lang_fail", resp.code))
            val body = resp.body ?: error(tr("ocr_lang_incomplete"))
            body.byteStream().use { inp ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            if (tmp.length() < 100_000) error(tr("ocr_lang_incomplete"))
            try {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}
