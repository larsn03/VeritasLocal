package com.veritas.localresearch.docs

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import com.googlecode.tesseract.android.TessBaseAPI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.coroutines.coroutineContext

/** Android: Seiten mit dem PdfRenderer des Systems als Bild (etwa 200 dpi), Erkennung mit Tesseract4Android. */
class AndroidOcr(private val context: Context) : OcrEngine {

    /**
     * Tesseract fuer die Dauer von [block]; ein Abbruch der Koroutine stoppt auch eine laufende Seite (Tesseract
     * blockiert sonst bis zum Seitenende). Null, wenn die Sprachdaten nicht laden.
     */
    private suspend fun <T> withTess(tessdataParent: File, langs: String, block: suspend (TessBaseAPI) -> T): T? = coroutineScope {
        val tess = TessBaseAPI()
        val lock = Any()
        var alive = true
        val watcher = launch(Dispatchers.Default) {
            try { awaitCancellation() } finally { synchronized(lock) { if (alive) tess.stop() } }
        }
        try {
            if (!tess.init(tessdataParent.absolutePath, langs)) null
            else {
                tess.setVariable("user_defined_dpi", "200")
                block(tess)
            }
        } finally {
            watcher.cancel()
            synchronized(lock) { alive = false; tess.recycle() }
        }
    }

    override suspend fun pdfPages(bytes: ByteArray, tessdataParent: File, langs: String, pages: List<Int>?, maxPages: Int,
                                  onPage: (Int, Int) -> Unit): Map<Int, String>? = withContext(Dispatchers.Default) {
        val tmp = File(context.cacheDir, "ocr-${System.nanoTime()}.pdf")
        try {
            tmp.writeBytes(bytes)
            ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    val todo = (pages ?: (0 until renderer.pageCount).toList()).filter { it in 0 until renderer.pageCount }.take(maxPages)
                    withTess(tessdataParent, langs) { tess ->
                        val out = HashMap<Int, String>()
                        todo.forEachIndexed { k, i ->
                            coroutineContext.ensureActive()
                            onPage(k + 1, todo.size)
                            renderer.openPage(i).use { page ->
                                val scale = (200f / 72f).coerceAtMost(2600f / maxOf(page.width, page.height))
                                val bmp = Bitmap.createBitmap((page.width * scale).toInt().coerceAtLeast(1),
                                    (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                                try {
                                    bmp.eraseColor(Color.WHITE)
                                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    tess.setImage(bmp)
                                    val text = tess.utF8Text.orEmpty()
                                    // Gestoppte Seite liefert Bruchstuecke: nicht uebernehmen
                                    coroutineContext.ensureActive()
                                    out[i] = text
                                    tess.clear()
                                } finally {
                                    bmp.recycle()
                                }
                            }
                        }
                        out
                    }
                }
            }
        } finally {
            tmp.delete()
        }
    }

    override suspend fun image(bytes: ByteArray, tessdataParent: File, langs: String): String? = withContext(Dispatchers.Default) {
        // Grosse Fotos verkleinern: hoechstens ~2600 px laengste Kante (~27 MB statt ~108 MB)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return@withContext null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2600) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return@withContext null
        // Hochkant-Fotos liegen oft quer in der Datei, nur mit EXIF-Drehung; Tesseract liest gedrehten Text kaum
        val degrees = runCatching {
            when (ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }.getOrDefault(0f)
        val bmp = if (degrees == 0f) decoded else try {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, Matrix().apply { postRotate(degrees) }, true)
                .also { if (it !== decoded) decoded.recycle() }
        } catch (_: OutOfMemoryError) {
            decoded
        }
        try {
            withTess(tessdataParent, langs) { tess ->
                tess.setImage(bmp)
                val text = tess.utF8Text.orEmpty()
                coroutineContext.ensureActive()
                text
            }
        } finally {
            bmp.recycle()
        }
    }
}
