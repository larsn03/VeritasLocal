package com.veritas.localresearch.export

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject
import java.awt.Color
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.RenderingHints
import java.awt.font.FontRenderContext
import java.awt.font.TextAttribute
import java.awt.font.TextLayout
import java.awt.image.BufferedImage
import java.text.AttributedString
import kotlin.math.ceil

/**
 * Gegenstueck zur Android-Fassung: Java setzt Text in Schriften, die PdfBox nicht einbetten oder nicht formen kann,
 * mit den Systemschriften (samt Verbindungen und Leserichtung); die PDF-Datei bekommt ihn als Bild. Fehlt der
 * Serifenschrift ein Zeichen, sucht eine Ersatzkette die erste Systemschrift, die es kennt.
 */
object TextRaster {
    private const val SCALE = 4f
    private val frc = FontRenderContext(null, true, true)

    /** Bevorzugte Ersatzschriften (Windows, Linux, macOS), danach alle installierten. */
    private val PREFERRED = listOf(
        "Microsoft YaHei", "Yu Gothic", "Malgun Gothic", "Nirmala UI", "Leelawadee UI", "Segoe UI", "Tahoma", "Arial",
        "Noto Serif CJK SC", "Noto Sans CJK SC", "Noto Sans CJK KR", "Noto Sans Devanagari", "Noto Sans Bengali",
        "Noto Sans Tamil", "Noto Sans Thai", "Noto Naskh Arabic", "Noto Sans Arabic", "Noto Sans Hebrew",
        "WenQuanYi Zen Hei", "Droid Sans Fallback", "DejaVu Sans", "PingFang SC", "Apple SD Gothic Neo", "Kohinoor Devanagari",
        "Thonburi", "Geeza Pro", "Arial Unicode MS"
    )

    private val families: List<String> by lazy {
        val installed = runCatching { GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toList() }
            .getOrDefault(emptyList())
        val set = installed.toHashSet()
        PREFERRED.filter { it in set } + installed.filter { it !in PREFERRED }
    }
    private val fallbackFor = HashMap<Int, String?>()

    private fun style(bold: Boolean, italic: Boolean) = (if (bold) Font.BOLD else 0) or (if (italic) Font.ITALIC else 0)

    @Synchronized
    private fun familyFor(cp: Int): String? {
        // Auch "keine Schrift kennt das Zeichen" merken (getOrPut wuerde null nicht speichern und jedes Mal alle Schriften pruefen)
        if (fallbackFor.containsKey(cp)) return fallbackFor[cp]
        val f = families.firstOrNull { runCatching { Font(it, Font.PLAIN, 12).canDisplay(cp) }.getOrDefault(false) }
        fallbackFor[cp] = f
        return f
    }

    private fun layout(text: String, size: Float, bold: Boolean, italic: Boolean, rtl: Boolean = false): TextLayout? {
        if (text.isEmpty()) return null
        val base = Font(Font.SERIF, style(bold, italic), 1).deriveFont(size * SCALE)
        if (base.canDisplayUpTo(text) == -1 && !rtl) return TextLayout(text, base, frc)
        // Zeichenweise Schrift waehlen; Leerzeichen und Satzzeichen bleiben in der Schrift davor
        val attr = AttributedString(text)
        var i = 0
        var current: Font = base
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val n = Character.charCount(cp)
            val font = when {
                Character.isWhitespace(cp) || (current.canDisplay(cp) && current !== base) -> current
                base.canDisplay(cp) -> base
                else -> familyFor(cp)?.let { Font(it, style(bold, italic), 1).deriveFont(size * SCALE) } ?: base
            }
            attr.addAttribute(TextAttribute.FONT, font, i, i + n)
            current = font
            i += n
        }
        // Absatz-Leserichtung rechts-nach-links: Zahlen und lateinische Teile stehen dann richtig geordnet
        if (rtl) attr.addAttribute(TextAttribute.RUN_DIRECTION, TextAttribute.RUN_DIRECTION_RTL)
        return TextLayout(attr.iterator, frc)
    }

    /** Breite in Punkt. */
    fun measure(text: String, size: Float, bold: Boolean, italic: Boolean): Float =
        (layout(text, size, bold, italic)?.advance ?: 0f) / SCALE

    /** Bild des Textes; [descent] in Punkt unter der Grundlinie. Null, wenn nichts zu zeichnen ist. */
    fun image(doc: PDDocument, text: String, size: Float, bold: Boolean, italic: Boolean, color: Int, rtl: Boolean = false): Raster? {
        val l = layout(text, size, bold, italic, rtl) ?: return null
        val w = ceil(l.advance).toInt()
        // Tatsaechliche Ausdehnung der Zeichen dazunehmen: hohe Akzente und Zeichen unter der Zeile werden nicht abgeschnitten
        val b = l.bounds
        val up = maxOf(l.ascent, (-b.minY).toFloat())
        val down = maxOf(l.descent, b.maxY.toFloat())
        val h = ceil(up + down).toInt()
        if (w <= 0 || h <= 0) return null
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
            g.color = Color(color and 0xFFFFFF)
            l.draw(g, 0f, up)
        } finally {
            g.dispose()
        }
        return Raster(LosslessFactory.createFromImage(doc, img), w / SCALE, h / SCALE, down / SCALE)
    }

    class Raster(val image: PDImageXObject, val width: Float, val height: Float, val descent: Float)
}
