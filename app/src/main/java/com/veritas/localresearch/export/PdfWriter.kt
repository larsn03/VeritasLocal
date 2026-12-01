package com.veritas.localresearch.export

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDDocumentInformation
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageXYZDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Schreibt die Arbeit als PDF (A4) mit PdfBox: Inhaltsverzeichnis mit Seitenzahlen und Sprunglinks, Lesezeichen
 * je Abschnitt, Verweise als Links ins Literaturverzeichnis, anklickbare Webadressen und Seitenzahlen in der Fusszeile.
 * Schrift: Noto Serif des Systems (eingebettet), sonst Helvetica.
 */
class PdfWriter(private val context: Context) {

    private enum class Face { REGULAR, BOLD, ITALIC }
    private data class Style(val face: Face, val size: Float, val color: Int = 0x000000, val uri: String? = null, val anchor: String? = null)
    private data class Word(val text: String, val style: Style)
    private data class Pending(val page: PDPage, val rect: PDRectangle, val anchor: String)

    private val pageW = PDRectangle.A4.width
    private val pageH = PDRectangle.A4.height
    private val left = 70f
    private val right = 70f
    private val top = 72f
    private val bottom = 70f
    private val width get() = pageW - left - right

    private lateinit var pdf: PDDocument
    private lateinit var fonts: Map<Face, PDFont>
    private var page: PDPage? = null
    private var cs: PDPageContentStream? = null
    private var y = 0f
    private val anchors = HashMap<String, Pair<PDPage, Float>>()
    private val pending = ArrayList<Pending>()

    fun write(doc: ExportDocument): ByteArray {
        anchors.clear()
        pending.clear()
        rasterCache.clear()
        measureCache.clear()
        page = null
        cs = null
        PDFBoxResourceLoader.init(context.applicationContext)
        PDDocument().use { d ->
            pdf = d
            fonts = loadFonts(d)
            d.documentInformation = PDDocumentInformation().apply { title = doc.title; creator = "VeritasLocal" }

            // Titelseite mit Inhaltsverzeichnis; Seitenzahlen werden nachgetragen, wenn sie feststehen
            newPage()
            paragraph(words(doc.title, Style(Face.BOLD, 19f)), lineGap = 1.25f, after = 6f)
            paragraph(words(doc.subtitle, Style(Face.ITALIC, 9.5f, 0x595959)), after = 22f)
            paragraph(words(doc.tocTitle, Style(Face.BOLD, 14f)), after = 8f)
            // Seite, Grundlinie der ersten und letzten Zeile, Sprungziel, Leserichtung
            data class TocLine(val page: PDPage, val first: Float, val last: Float, val anchor: String, val rtl: Boolean)
            val tocLines = ArrayList<TocLine>()
            for ((text, anchor) in doc.tocEntries) {
                // Lange Eintraege umbrechen statt abschneiden; Seitenzahl steht auf der letzten Zeile
                val style = Style(Face.REGULAR, 11f)
                val lines = ArrayList<List<Word>>()
                var cur = ArrayList<Word>(); var curW = 0f
                for (w in words(text, style)) {
                    val ww = widthOf(w)
                    if (curW + ww > width - 40f && cur.isNotEmpty()) { lines.add(cur); cur = ArrayList(); curW = 0f }
                    cur.add(w); curW += ww
                }
                if (cur.isNotEmpty()) lines.add(cur)
                ensureSpace(16f * lines.size)
                val rtl = isRtl(text)
                var baseline = 0f
                val first = pageH - y - 11f
                for (l in lines) {
                    baseline = pageH - y - 11f
                    drawLine(l, baseline, rtl = rtl)
                    y += 16f
                }
                tocLines.add(TocLine(page!!, first, baseline, anchor, rtl))
            }

            // Abschnitte
            newPage()
            val outline = PDDocumentOutline()
            for (b in doc.blocks) when (b) {
                is Block.Heading -> {
                    ensureSpace(60f)
                    y += 10f
                    anchors[b.anchor] = page!! to (pageH - y + 4f)
                    outline.addLast(PDOutlineItem().apply { title = b.text; destination = dest(page!!, pageH - y + 4f) })
                    paragraph(words(b.text, Style(Face.BOLD, 14f)), after = 6f)
                }
                is Block.Paragraph -> {
                    val ws = b.runs.flatMap { r ->
                        when (r) {
                            is Run.Text -> words(r.text, Style(Face.REGULAR, 11f))
                            is Run.Cite -> r.parts.flatMap { (t, a) -> words(t, Style(Face.REGULAR, 11f, 0x0563C1, anchor = a)) }
                        }
                    }
                    paragraph(ws, after = 8f)
                }
            }

            // Literaturverzeichnis
            ensureSpace(60f)
            y += 10f
            anchors[doc.bibAnchor] = page!! to (pageH - y + 4f)
            outline.addLast(PDOutlineItem().apply { title = doc.bibTitle; destination = dest(page!!, pageH - y + 4f) })
            paragraph(words(doc.bibTitle, Style(Face.BOLD, 14f)), after = 6f)
            for ((entry, segs) in doc.bibliography) {
                ensureSpace(30f)
                anchors[entry.anchor] = page!! to (pageH - y + 4f)
                val ws = segs.flatMap { s ->
                    words(s.text, when {
                        s.link != null -> Style(Face.REGULAR, 10f, 0x0563C1, uri = s.link)
                        s.italic -> Style(Face.ITALIC, 10f)
                        else -> Style(Face.REGULAR, 10f)
                    })
                }
                paragraph(ws, after = 6f, hanging = 22f)
            }
            cs?.close(); cs = null

            // Seitenzahlen im Inhaltsverzeichnis nachtragen
            val pages = d.pages.toList()
            val tocPageSet = tocLines.map { it.page }.toSet()
            for (p in tocPageSet) {
                PDPageContentStream(d, p, PDPageContentStream.AppendMode.APPEND, true, true).use { s ->
                    for (tl in tocLines.filter { it.page == p }) {
                        val target = anchors[tl.anchor] ?: continue
                        val no = (pages.indexOf(target.first) + 1).toString()
                        val f = fonts.getValue(Face.REGULAR)
                        val w = f.getStringWidth(no) / 1000f * 11f
                        // Von rechts nach links steht der Titel rechts, die Seitenzahl links
                        val x = if (tl.rtl) left else pageW - right - w
                        s.beginText(); s.setFont(f, 11f); s.newLineAtOffset(x, tl.last); s.showText(no); s.endText()
                        addLink(tl.page, PDRectangle(left, tl.last - 3f, width, tl.first - tl.last + 14f), goTo = target)
                    }
                }
            }
            // Fusszeile mit Seitenzahl
            pages.forEachIndexed { i, p ->
                PDPageContentStream(d, p, PDPageContentStream.AppendMode.APPEND, true, true).use { s ->
                    val text = "${i + 1} / ${pages.size}"
                    val f = fonts.getValue(Face.REGULAR)
                    val w = f.getStringWidth(text) / 1000f * 9f
                    s.setNonStrokingColor(0.45f, 0.45f, 0.45f)
                    s.beginText(); s.setFont(f, 9f); s.newLineAtOffset((pageW - w) / 2f, 36f); s.showText(text); s.endText()
                }
            }
            // Interne Sprunglinks, jetzt wo alle Ziele feststehen
            for (pl in pending) anchors[pl.anchor]?.let { addLink(pl.page, pl.rect, goTo = it) }

            d.documentCatalog.documentOutline = outline
            val bos = ByteArrayOutputStream()
            d.save(bos)
            return bos.toByteArray()
        }
    }

    private fun loadFonts(d: PDDocument): Map<Face, PDFont> {
        // Schriftordner von Android, Windows und Linux; die erste vorhandene Datei gewinnt
        val dirs = listOf("/system/fonts", "C:/Windows/Fonts", "/usr/share/fonts/truetype/noto", "/usr/share/fonts/noto",
            "/usr/share/fonts/truetype/dejavu", "/usr/share/fonts/dejavu", "/usr/share/fonts/TTF",
            "/usr/share/fonts/truetype/liberation", "/usr/share/fonts/liberation")
        fun load(vararg names: String): PDFont? = names.firstNotNullOfOrNull { n ->
            dirs.firstNotNullOfOrNull { dir ->
                val f = File(dir, n)
                if (f.exists()) runCatching { PDType0Font.load(d, f) }.getOrNull() else null
            }
        }
        val regular = load("NotoSerif-Regular.ttf", "georgia.ttf", "DejaVuSerif.ttf", "LiberationSerif-Regular.ttf",
            "RobotoStatic-Regular.ttf", "DroidSans.ttf") ?: PDType1Font.HELVETICA
        return mapOf(
            Face.REGULAR to regular,
            Face.BOLD to (load("NotoSerif-Bold.ttf", "georgiab.ttf", "DejaVuSerif-Bold.ttf", "LiberationSerif-Bold.ttf", "DroidSans-Bold.ttf")
                ?: if (regular is PDType1Font) PDType1Font.HELVETICA_BOLD else regular),
            Face.ITALIC to (load("NotoSerif-Italic.ttf", "georgiai.ttf", "DejaVuSerif-Italic.ttf", "LiberationSerif-Italic.ttf")
                ?: if (regular is PDType1Font) PDType1Font.HELVETICA_OBLIQUE else regular)
        )
    }

    /** Text in Woerter mit anhaengendem Leerzeichen zerlegen; chinesische und japanische Zeichen einzeln (ohne Leerzeichen umbrechbar). */
    private fun words(text: String, style: Style): List<Word> =
        WORD.findAll(text).map { Word(it.value.replace(SPACES, " "), style) }.toList()

    /** Woerter, die die eingebettete Schrift nicht kennt, setzt das System als Bild (Schriftfolge, Formung, Leserichtung). */
    private val rasterCache = HashMap<Pair<String, Face>, Boolean>()
    private val measureCache = HashMap<Pair<String, Style>, Float>()

    private fun needsRaster(w: Word): Boolean {
        val t = w.text.trim()
        if (t.isEmpty() || t.all { it.code < 0x80 }) return false
        if (t.any(::isComplexScript)) return true
        return rasterCache.getOrPut(t to w.style.face) {
            runCatching { fonts.getValue(w.style.face).encode(t) }.isFailure
        }
    }

    private fun rasterWidth(text: String, style: Style): Float = measureCache.getOrPut(text to style) {
        runCatching { TextRaster.measure(text, style.size, style.face == Face.BOLD, style.face == Face.ITALIC) }.getOrElse {
            val f = fonts.getValue(style.face)
            f.getStringWidth(safe(f, text)) / 1000f * style.size
        }
    }

    /** Zeichen, die die Schrift nicht kennt, durch "?" ersetzen (behandelt auch 4-Byte-Codepoints sauber). */
    private fun safe(f: PDFont, s: String): String = runCatching { f.encode(s); s }.getOrElse {
        buildString(s.length) {
            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                val step = Character.charCount(cp)
                val chStr = s.substring(i, i + step)
                if (runCatching { f.encode(chStr) }.isSuccess) append(chStr) else append('?')
                i += step
            }
        }
    }

    private fun widthOf(w: Word): Float {
        if (needsRaster(w)) return rasterWidth(w.text, w.style)
        val f = fonts.getValue(w.style.face)
        return f.getStringWidth(safe(f, w.text)) / 1000f * w.style.size
    }

    private fun newPage() {
        cs?.close()
        val p = PDPage(PDRectangle.A4)
        pdf.addPage(p)
        page = p
        cs = PDPageContentStream(pdf, p)
        y = top
    }

    private fun ensureSpace(h: Float) {
        if (y + h > pageH - bottom) newPage()
    }

    /** Absatz mit Zeilenumbruch; [hanging]: Folgezeilen eingerueckt (Literaturverzeichnis). */
    private fun paragraph(ws: List<Word>, lineGap: Float = 1.4f, after: Float = 0f, hanging: Float = 0f) {
        val rtl = isRtl(ws.joinToString("") { it.text })
        var line = ArrayList<Word>()
        var lineW = 0f
        var first = true
        fun flush() {
            if (line.isEmpty()) return
            val size = line.maxOf { it.style.size }
            val lh = size * lineGap
            ensureSpace(lh)
            val baseline = pageH - y - size
            drawLine(line, baseline, indent = if (first) 0f else hanging, rtl = rtl)
            y += lh
            line = ArrayList(); lineW = 0f; first = false
        }
        for (w in ws) {
            var avail = width - (if (first) 0f else hanging)
            val ww = widthOf(w)
            if (lineW + ww > avail && line.isNotEmpty()) {
                flush()
                // Nach flush() ist first=false -> verfuegbare Breite mit Einzug neu berechnen
                avail = width - hanging
            }
            if (ww > avail) {
                // Ueberlange Woerter (lange URLs) zeichenweise umbrechen
                var rest = w.text
                while (rest.isNotEmpty()) {
                    // Laengstes passendes Stueck per Halbierung (Thai ohne Leerzeichen: sonst quadratisch viele Messungen),
                    // nie mitten in einem Zeichen aus zwei UTF-16-Einheiten oder vor einem Kombinationszeichen
                    val room = (width - (if (first) 0f else hanging)) - lineW
                    var lo = 1
                    var hi = rest.length
                    while (lo < hi) {
                        val mid = (lo + hi + 1) / 2
                        if (widthOf(Word(rest.take(mid), w.style)) <= room) lo = mid else hi = mid - 1
                    }
                    var n = lo
                    while (n in 1 until rest.length && (Character.isLowSurrogate(rest[n]) ||
                            Character.getType(rest[n]).let { it == Character.NON_SPACING_MARK.toInt() || it == Character.COMBINING_SPACING_MARK.toInt() })) n--
                    if (n <= 0) n = lo
                    line.add(Word(rest.take(n), w.style)); lineW += widthOf(Word(rest.take(n), w.style))
                    rest = rest.drop(n)
                    if (rest.isNotEmpty()) flush()
                }
                continue
            }
            line.add(w); lineW += ww
        }
        flush()
        y += after
    }

    /** Zeichnet eine Zeile; aufeinanderfolgende Woerter gleichen Stils werden zusammen gesetzt. Zeilen in arabischer
     *  oder hebraeischer Schrift laufen von rechts nach links. */
    private fun drawLine(ws: List<Word>, baseline: Float, indent: Float = 0f, rtl: Boolean = isRtl(ws.joinToString("") { it.text })) {
        val s = cs ?: return
        data class Piece(val text: String, val style: Style, val raster: Boolean)
        val segs = ArrayList<Piece>()
        for (w in ws) {
            val r = needsRaster(w)
            val last = segs.lastOrNull()
            if (last != null && last.style == w.style && last.raster == r) segs[segs.size - 1] = last.copy(text = last.text + w.text)
            else segs.add(Piece(w.text, w.style, r))
        }
        var x = if (rtl) pageW - right - indent else left + indent
        for (seg in segs) {
            val f = fonts.getValue(seg.style.face)
            val c = seg.style.color
            var raster: TextRaster.Raster? = null
            val ww: Float
            val text: String
            if (seg.raster) {
                raster = runCatching {
                    TextRaster.image(pdf, seg.text, seg.style.size, seg.style.face == Face.BOLD, seg.style.face == Face.ITALIC, c, rtl)
                }.getOrNull()
            }
            if (raster != null) { text = ""; ww = raster.width } else { text = safe(f, seg.text); ww = f.getStringWidth(text) / 1000f * seg.style.size }
            if (rtl) x -= ww
            if (raster != null) {
                s.drawImage(raster.image, x, baseline - raster.descent, raster.width, raster.height)
            } else {
                s.setNonStrokingColor(((c shr 16) and 0xFF) / 255f, ((c shr 8) and 0xFF) / 255f, (c and 0xFF) / 255f)
                s.beginText(); s.setFont(f, seg.style.size); s.newLineAtOffset(x, baseline); s.showText(text); s.endText()
            }
            val rect = PDRectangle(x, baseline - 3f, ww, seg.style.size + 3f)
            seg.style.uri?.let { DocxWriter.safeExternalUrl(it) }?.let { addLink(page!!, rect, uri = it) }
            seg.style.anchor?.let { pending.add(Pending(page!!, rect, it)) }
            if (!rtl) x += ww
        }
    }

    companion object {
        private val CJK = "\\u3000-\\u303F\\u3040-\\u30FF\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uF900-\\uFAFF\\uFF00-\\uFFEF"
        private val WORD = Regex("[$CJK]\\s*|[^\\s$CJK]+\\s*|\\s+")
        private val SPACES = Regex("\\s+")

        /**
         * Schriften, die Verbindungen, Zeichenumstellung oder Leserichtung brauchen (Hebraeisch, Arabisch, indische
         * Schriften, Thai, Lao, Tibetisch, Myanmar, Khmer): PDFBox setzt sie nur Zeichen fuer Zeichen von links.
         */
        internal fun isComplexScript(c: Char): Boolean {
            val k = c.code
            return k in 0x0590..0x08FF || k in 0x0900..0x0DFF || k in 0x0E00..0x0FFF || k in 0x1000..0x109F ||
                k in 0x1780..0x17FF || k in 0xFB1D..0xFDFF || k in 0xFE70..0xFEFF
        }

        /** Erstes Zeichen mit fester Richtung entscheidet. */
        internal fun isRtl(text: String): Boolean {
            for (ch in text) when (Character.getDirectionality(ch)) {
                Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
                Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
                else -> {}
            }
            return false
        }
    }

    private fun dest(p: PDPage, top: Float) = PDPageXYZDestination().apply { page = p; this.top = top.toInt(); left = 0 }

    private fun addLink(p: PDPage, rect: PDRectangle, uri: String? = null, goTo: Pair<PDPage, Float>? = null) {
        val link = PDAnnotationLink().apply {
            this.rectangle = rect
            borderStyle = PDBorderStyleDictionary().apply { width = 0f }
            action = if (uri != null) PDActionURI().apply { this.uri = uri }
            else PDActionGoTo().apply { destination = dest(goTo!!.first, goTo.second) }
        }
        p.annotations.add(link)
    }
}
