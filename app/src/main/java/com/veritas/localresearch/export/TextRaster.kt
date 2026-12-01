package com.veritas.localresearch.export

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import kotlin.math.ceil

/**
 * Text in Schriften, die PdfBox nicht einbetten oder nicht formen kann (Chinesisch, Japanisch, Koreanisch, Arabisch,
 * Hebraeisch, indische Schriften, Thai): das System setzt ihn mit seinen Schriften samt Verbindungen und Leserichtung,
 * die PDF-Datei bekommt ihn als Bild in vierfacher Aufloesung.
 */
object TextRaster {
    private const val SCALE = 4f

    private fun paint(size: Float, bold: Boolean, italic: Boolean, color: Int = 0) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size * SCALE
        typeface = Typeface.create(Typeface.SERIF, when {
            bold && italic -> Typeface.BOLD_ITALIC
            bold -> Typeface.BOLD
            italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        })
        this.color = 0xFF000000.toInt() or (color and 0xFFFFFF)
    }

    /** Breite in Punkt. */
    fun measure(text: String, size: Float, bold: Boolean, italic: Boolean): Float =
        paint(size, bold, italic).measureText(text) / SCALE

    /** Bild des Textes; [descent] in Punkt unter der Grundlinie. Null, wenn nichts zu zeichnen ist. */
    fun image(doc: PDDocument, text: String, size: Float, bold: Boolean, italic: Boolean, color: Int, rtl: Boolean = false): Raster? {
        val p = paint(size, bold, italic, color)
        val fm = p.fontMetrics
        val w = ceil(p.measureText(text)).toInt()
        // top/bottom statt ascent/descent: hohe Akzente und Zeichen ueber und unter der Zeile (Thai, Devanagari) passen ganz hinein
        val h = ceil(fm.bottom - fm.top).toInt()
        if (w <= 0 || h <= 0) return null
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        return try {
            // drawTextRun mit isRtl: Absatzrichtung rechts-nach-links ordnet Zahlen und lateinische Teile richtig
            Canvas(bmp).drawTextRun(text, 0, text.length, 0, text.length, 0f, -fm.top, rtl, p)
            Raster(LosslessFactory.createFromImage(doc, bmp), w / SCALE, h / SCALE, fm.bottom / SCALE)
        } finally {
            bmp.recycle()
        }
    }

    class Raster(val image: PDImageXObject, val width: Float, val height: Float, val descent: Float)
}
