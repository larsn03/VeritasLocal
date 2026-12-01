package com.veritas.localresearch.docs

import kotlinx.coroutines.Dispatchers
import com.veritas.localresearch.i18n.tr
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import net.sourceforge.tess4j.Tesseract
import net.sourceforge.tess4j.TesseractException
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.coroutines.coroutineContext

/**
 * Desktop: Seiten mit PDFBox als Graustufenbild (200 dpi), Erkennung mit Tesseract ueber Tess4J. Unter Windows
 * bringt Tess4J die Bibliotheken mit, unter Linux wird libtesseract des Systems genutzt (Paket tesseract-ocr).
 */
class DesktopOcr : OcrEngine {

    private fun tesseract(tessdataParent: File, langs: String) = Tesseract().apply {
        setDatapath(File(tessdataParent, "tessdata").absolutePath)
        setLanguage(langs)
        // Seiten werden mit 200 dpi gerendert; Fotos ohne Angabe bekommen denselben Wert
        setVariable("user_defined_dpi", "200")
    }

    private inline fun <T> native(block: () -> T): T = try {
        block()
    } catch (e: UnsatisfiedLinkError) {
        error(tr("ocr_missing"))
    }

    override suspend fun pdfPages(bytes: ByteArray, tessdataParent: File, langs: String, pages: List<Int>?, maxPages: Int,
                                  onPage: (Int, Int) -> Unit): Map<Int, String>? = withContext(Dispatchers.Default) {
        PDDocument.load(bytes).use { doc ->
            val renderer = PDFRenderer(doc)
            val todo = (pages ?: (0 until doc.numberOfPages).toList()).filter { it < doc.numberOfPages }.take(maxPages)
            val tess = native { tesseract(tessdataParent, langs) }
            val out = HashMap<Int, String>()
            todo.forEachIndexed { k, i ->
                coroutineContext.ensureActive()
                onPage(k + 1, todo.size)
                // Grossformate (Plaene, Plakate) kleiner rendern: hoechstens ~2600 px an der laengsten Kante wie unter Android.
                // Eine kaputte Seite ueberspringen, die anderen trotzdem lesen.
                val img = try {
                    val box = doc.getPage(i).cropBox
                    val longest = maxOf(box.width, box.height).coerceAtLeast(1f)
                    renderer.renderImageWithDPI(i, minOf(200f, 2600f * 72f / longest), ImageType.GRAY)
                } catch (e: Exception) {
                    return@forEachIndexed
                }
                val text = try {
                    native { tess.doOCR(img) }
                } catch (e: TesseractException) {
                    return@forEachIndexed
                }
                out[i] = text.orEmpty()
            }
            out
        }
    }

    override suspend fun image(bytes: ByteArray, tessdataParent: File, langs: String): String? = withContext(Dispatchers.Default) {
        val img = ImageIO.read(ByteArrayInputStream(bytes)) ?: return@withContext null
        native { tesseract(tessdataParent, langs).doOCR(img) }
    }
}
