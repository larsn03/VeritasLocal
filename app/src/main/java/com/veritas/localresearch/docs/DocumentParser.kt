package com.veritas.localresearch.docs

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream

/**
 * Text aus eigenen Dokumenten (ausser PDF, das liest [com.veritas.localresearch.scraping.PdfTextExtractor]).
 * Absaetze werden durch Leerzeilen getrennt, Ueberschriften stehen als eigene Zeile, damit Abschnitte an
 * Satz- und Absatzgrenzen geschnitten werden.
 */
object DocumentParser {

    data class Parsed(
        val text: String,
        val title: String = "",
        val authors: List<String> = emptyList(),
        val date: String = "",
        /** Zeichenposition, an der jede Seite beginnt (nur PDF). */
        val pageStarts: List<Int> = emptyList()
    )

    enum class Kind(val label: String) { PDF("PDF"), DOCX("Word"), ODT("ODF"), EPUB("EPUB"), PPTX("PowerPoint"), XLSX("Excel"), HTML("HTML"), TEXT("Text"), IMAGE("Bild") }

    /** MIME-Typen fuer den Dateidialog. */
    val MIME_TYPES = arrayOf(
        "application/pdf",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.oasis.opendocument.text",
        "application/vnd.oasis.opendocument.presentation",
        "application/vnd.oasis.opendocument.spreadsheet",
        "application/epub+zip",
        "text/html", "text/plain", "text/markdown", "text/x-markdown", "text/csv",
        "image/jpeg", "image/png", "image/webp", "image/bmp"
    )

    /** Dateiendungen, die ein Ordner-Import aufnimmt. */
    private val FOLDER_EXTENSIONS = setOf("pdf", "docx", "odt", "odp", "ods", "pptx", "xlsx", "epub", "html", "htm", "xhtml",
        "txt", "md", "markdown", "csv", "text", "rst", "org", "tex", "jpg", "jpeg", "png", "webp", "bmp")

    /** Dateiendungen, die beim Lesen aus dem Netz als Dokument (statt als Webseite) gelten; PDF liest der Scraper selbst. */
    val WEB_DOCUMENT_EXTENSIONS = setOf("docx", "odt", "odp", "ods", "pptx", "xlsx", "epub", "txt", "md", "markdown", "csv")

    /** Davon die Formate, die nie HTML sind (ZIP-Container); Textdateien erkennt der Scraper am Inhaltstyp. */
    val WEB_BINARY_DOCUMENT_EXTENSIONS = setOf("docx", "odt", "odp", "ods", "pptx", "xlsx", "epub")

    /** Inhaltstypen von Dokumenten, die eine Webadresse ohne passende Endung liefern kann. */
    fun isDocumentContentType(contentType: String): Boolean {
        val t = contentType.lowercase()
        return "wordprocessingml" in t || "presentationml" in t || "spreadsheetml" in t ||
            "opendocument" in t || "epub" in t || t.startsWith("text/plain") || t.startsWith("text/markdown") ||
            t.startsWith("text/csv")
    }

    fun supportedName(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in FOLDER_EXTENSIONS

    fun kindOf(name: String, bytes: ByteArray): Kind? {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when {
            ext == "pdf" || bytes.startsWith("%PDF") -> Kind.PDF
            ext == "docx" -> Kind.DOCX
            ext == "odt" || ext == "odp" || ext == "ods" -> Kind.ODT
            ext == "pptx" -> Kind.PPTX
            ext == "xlsx" -> Kind.XLSX
            ext == "epub" -> Kind.EPUB
            ext in setOf("html", "htm", "xhtml") -> Kind.HTML
            ext in setOf("txt", "md", "markdown", "csv", "text", "rst", "org", "tex") -> Kind.TEXT
            ext in setOf("jpg", "jpeg", "png", "webp", "bmp") || isImage(bytes) -> Kind.IMAGE
            bytes.startsWith("PK") -> zipKind(bytes)
            looksLikeText(bytes) -> if (decode(bytes).trimStart().startsWith("<")) Kind.HTML else Kind.TEXT
            else -> null
        }
    }

    /** Alles ausser PDF. Liefert null, wenn kein Text gefunden wurde. */
    fun parse(kind: Kind, bytes: ByteArray, name: String = ""): Parsed? = runCatching {
        when (kind) {
            Kind.DOCX -> docx(bytes)
            Kind.ODT -> odt(bytes)
            Kind.EPUB -> epub(bytes)
            Kind.PPTX -> pptx(bytes)
            Kind.XLSX -> xlsx(bytes)
            Kind.HTML -> html(decode(bytes))
            Kind.TEXT -> Parsed(if (name.endsWith(".csv", true)) csv(decode(bytes)) else plain(decode(bytes)))
            Kind.PDF, Kind.IMAGE -> null
        }
    }.getOrNull()?.takeIf { it.text.isNotBlank() }

    // --- Formate ---

    private fun docx(bytes: ByteArray): Parsed {
        val files = unzip(bytes) { it.equals("word/document.xml", true) || it.equals("docProps/core.xml", true) }
        val xml = files["word/document.xml"]?.let { String(it, Charsets.UTF_8) } ?: return Parsed("")
        val doc = Jsoup.parse(xml, "", Parser.xmlParser())
        replaceTables(doc, "w:tbl", "w:tr", "w:tc", "w:p", { cell -> cell.select("w|t").joinToString("") { it.wholeText() } }) { row -> org.jsoup.nodes.Element("w:p").appendChild(org.jsoup.nodes.Element("w:r").appendChild(org.jsoup.nodes.Element("w:t").text(row))) }
        val paras = doc.select("w|body w|p").filter { it.parents().none { p -> p.tagName() == "w:p" } }.map { p ->
            buildString {
                p.select("w|t, w|tab, w|br").forEach { e ->
                    when (e.tagName()) {
                        "w:t" -> append(e.wholeText())
                        "w:tab" -> append(' ')
                        else -> append('\n')
                    }
                }
            }.trim()
        }
        val core = files["docProps/core.xml"]?.let { Jsoup.parse(String(it, Charsets.UTF_8), "", Parser.xmlParser()) }
        return Parsed(
            text = joinParagraphs(paras),
            title = core?.selectFirst("dc|title")?.text().orEmpty(),
            authors = core?.selectFirst("dc|creator")?.text()?.let(::splitAuthors).orEmpty(),
            date = core?.selectFirst("dcterms|created")?.text()?.take(4)?.takeIf { it.all(Char::isDigit) }.orEmpty()
        )
    }

    private fun odt(bytes: ByteArray): Parsed {
        val files = unzip(bytes) { it.equals("content.xml", true) || it.equals("meta.xml", true) }
        val xml = files["content.xml"]?.let { String(it, Charsets.UTF_8) } ?: return Parsed("")
        val doc = Jsoup.parse(xml, "", Parser.xmlParser())
        // Tabulatoren und Leerzeichen-Elemente als Leerzeichen, Zeilenumbrueche als Umbruch
        doc.select("text|tab, text|s").forEach { it.replaceWith(org.jsoup.nodes.TextNode(" ")) }
        doc.select("text|line-break").forEach { it.replaceWith(org.jsoup.nodes.TextNode("\n")) }
        // Verbundene Zellen (covered-table-cell) und wiederholte Zellen (number-columns-repeated) belegen eigene
        // Spalten, sonst rutschen die folgenden Werte unter die falsche Ueberschrift
        replaceTables(doc, "table:table", "table:table-row", "table:table-cell, table:covered-table-cell", "text:p", { cell -> cell.wholeText() },
            span = { c -> c.attr("table:number-columns-repeated").toIntOrNull() ?: 1 }) { row -> org.jsoup.nodes.Element("text:p").text(row) }
        // Textdokument, Praesentation (Folien) und Tabelle haben ihren Inhalt unter office:body
        val paras = doc.select("office|body text|h, office|body text|p").filter { it.parents().none { p -> p.tagName() == "text:p" } }
            .map { it.wholeText().trim() }
        val meta = files["meta.xml"]?.let { Jsoup.parse(String(it, Charsets.UTF_8), "", Parser.xmlParser()) }
        return Parsed(
            text = joinParagraphs(paras),
            title = meta?.selectFirst("dc|title")?.text().orEmpty(),
            authors = (meta?.selectFirst("meta|initial-creator") ?: meta?.selectFirst("dc|creator"))?.text()?.let(::splitAuthors).orEmpty(),
            date = meta?.selectFirst("meta|creation-date")?.text()?.take(4)?.takeIf { it.all(Char::isDigit) }.orEmpty()
        )
    }

    /** PowerPoint: Folien in ihrer Reihenfolge, jeder Absatz einer Folie als eigener Absatz. */
    private fun pptx(bytes: ByteArray): Parsed {
        val slidePrefix = "ppt/slides/slide"
        val files = unzip(bytes) {
            (it.startsWith(slidePrefix, true) && it.endsWith(".xml", true)) || it.equals("docProps/core.xml", true) ||
                it.equals("ppt/presentation.xml", true) || it.equals("ppt/_rels/presentation.xml.rels", true)
        }
        val slides = partOrder(files, "ppt/", "ppt/presentation.xml", "ppt/_rels/presentation.xml.rels", "sldId",
            files.keys.filter { it.startsWith(slidePrefix, true) }
                .sortedBy { it.substring(slidePrefix.length).dropLast(4).toIntOrNull() ?: Int.MAX_VALUE })
        val paras = slides.flatMap { name ->
            val doc = Jsoup.parse(String(files.getValue(name), Charsets.UTF_8), "", Parser.xmlParser())
            // Tabellen auf Folien wie in Word: eine Zeile je Absatz, Werte mit Spaltennamen
            replaceTables(doc, "a:tbl", "a:tr", "a:tc", "a:p", { cell -> cell.select("a|t").joinToString("") { it.wholeText() } }) { row ->
                org.jsoup.nodes.Element("a:p").appendChild(org.jsoup.nodes.Element("a:r").appendChild(org.jsoup.nodes.Element("a:t").text(row)))
            }
            // Zeilenumbruch im Absatz (a:br) trennt Woerter, sonst kleben die Zeilen aneinander
            doc.select("a|p").map { p ->
                buildString { p.select("a|t, a|br").forEach { if (it.tagName() == "a:t") append(it.wholeText()) else append('\n') } }.trim()
            }
        }
        val core = files["docProps/core.xml"]?.let { Jsoup.parse(String(it, Charsets.UTF_8), "", Parser.xmlParser()) }
        return Parsed(
            text = joinParagraphs(paras),
            title = core?.selectFirst("dc|title")?.text().orEmpty(),
            authors = core?.selectFirst("dc|creator")?.text()?.let(::splitAuthors).orEmpty(),
            date = coreYear(core)
        )
    }

    /**
     * Reihenfolge der Folien oder Blaetter, wie Praesentation bzw. Arbeitsmappe sie auflisten (nach dem Umsortieren
     * stimmen die Dateinummern nicht mehr). Fehlt die Liste, bleibt [fallback]; nicht aufgelistete Teile kommen ans Ende.
     */
    private fun partOrder(files: Map<String, ByteArray>, base: String, mainName: String, relsName: String, tag: String, fallback: List<String>): List<String> {
        val byLower = files.keys.associateBy { it.lowercase() }
        val main = byLower[mainName.lowercase()]?.let { files[it] } ?: return fallback
        val rels = byLower[relsName.lowercase()]?.let { files[it] } ?: return fallback
        val targets = Jsoup.parse(String(rels, Charsets.UTF_8), "", Parser.xmlParser()).getAllElements()
            .filter { it.tagName().substringAfter(':').equals("Relationship", true) }
            .associate { r ->
                val t = r.attr("Target").replace('\\', '/')
                r.attr("Id") to (if (t.startsWith("/")) t.drop(1) else base + t).lowercase()
            }
        val ordered = Jsoup.parse(String(main, Charsets.UTF_8), "", Parser.xmlParser()).getAllElements()
            .filter { it.tagName().substringAfter(':').equals(tag, true) }
            .mapNotNull { e -> e.attributes().firstOrNull { it.key.substringAfter(':') == "id" && it.key.contains(':') }?.value }
            .mapNotNull { id -> targets[id]?.let { byLower[it] } }
            .filter { it in fallback }
            .distinct()
        if (ordered.isEmpty()) return fallback
        return ordered + fallback.filter { it !in ordered }
    }

    private fun coreYear(core: Document?): String =
        core?.selectFirst("dcterms|created")?.text()?.take(4)?.takeIf { it.length == 4 && it.all(Char::isDigit) }.orEmpty()

    /** Text eines Excel-Textelements ohne Lesehilfen (rPh: Furigana ueber japanischen Zeichen). */
    private fun cellString(e: org.jsoup.nodes.Element): String =
        e.select("t").filter { t -> t.parents().none { it.tagName().equals("rPh", true) } }.joinToString("") { it.wholeText() }

    /** Excel: jedes Blatt als Tabelle (Zeile fuer Zeile, mit Spaltennamen aus der ersten Zeile). */
    private fun xlsx(bytes: ByteArray): Parsed {
        val sheetPrefix = "xl/worksheets/sheet"
        val files = unzip(bytes) {
            it.equals("xl/sharedStrings.xml", true) || (it.startsWith(sheetPrefix, true) && it.endsWith(".xml", true)) || it.equals("docProps/core.xml", true) ||
                it.equals("xl/workbook.xml", true) || it.equals("xl/_rels/workbook.xml.rels", true)
        }
        val shared = files["xl/sharedStrings.xml"]?.let { b ->
            Jsoup.parse(String(b, Charsets.UTF_8), "", Parser.xmlParser()).select("si").map(::cellString)
        }.orEmpty()
        val sheets = partOrder(files, "xl/", "xl/workbook.xml", "xl/_rels/workbook.xml.rels", "sheet",
            files.keys.filter { it.startsWith(sheetPrefix, true) }
                .sortedBy { it.substring(sheetPrefix.length).dropLast(4).toIntOrNull() ?: Int.MAX_VALUE })
        val paras = sheets.flatMap { name ->
            val doc = Jsoup.parse(String(files.getValue(name), Charsets.UTF_8), "", Parser.xmlParser())
            val rows = doc.select("sheetData > row").take(MAX_SHEET_ROWS).map { row ->
                val cells = ArrayList<String>()
                for (c in row.select("c")) {
                    val col = columnIndex(c.attr("r"))
                    while (col >= 0 && cells.size < col && cells.size < MAX_SHEET_COLS) cells.add("")
                    val v = c.selectFirst("v")?.text().orEmpty()
                    val text = when (c.attr("t")) {
                        "s" -> v.toIntOrNull()?.let { shared.getOrNull(it) }.orEmpty()
                        "inlineStr" -> c.selectFirst("is")?.let(::cellString).orEmpty()
                        "b" -> when (v) { "1" -> "TRUE"; "0" -> "FALSE"; else -> v }
                        else -> v
                    }
                    if (cells.size < MAX_SHEET_COLS) cells.add(text)
                }
                cells
            }
            tableRows(rows)
        }
        val core = files["docProps/core.xml"]?.let { Jsoup.parse(String(it, Charsets.UTF_8), "", Parser.xmlParser()) }
        return Parsed(
            text = joinParagraphs(paras),
            title = core?.selectFirst("dc|title")?.text().orEmpty(),
            authors = core?.selectFirst("dc|creator")?.text()?.let(::splitAuthors).orEmpty(),
            date = coreYear(core)
        )
    }

    /** Spaltennummer (0-basiert) aus einem Zellbezug wie "C7"; -1, wenn keiner da ist. */
    private fun columnIndex(ref: String): Int {
        var n = 0
        var any = false
        for (ch in ref) {
            if (ch !in 'A'..'Z') break
            n = n * 26 + (ch - 'A' + 1)
            any = true
        }
        return if (any) n - 1 else -1
    }

    private fun epub(bytes: ByteArray): Parsed {
        // Nur XML/OPF/HTML/XHTML entpacken, keine eingebetteten Bilder/Fonts/Medien (RAM- & Zip-Bomb-Schutz)
        val files = unzip(bytes) { name ->
            val low = name.lowercase()
            low == "meta-inf/container.xml" || low.endsWith(".opf") || low.endsWith(".ncx") ||
                low.endsWith(".xhtml") || low.endsWith(".html") || low.endsWith(".htm") || low.endsWith(".xml")
        }
        val container = files["META-INF/container.xml"]?.let { Jsoup.parse(String(it, Charsets.UTF_8), "", Parser.xmlParser()) }
        val opfPath = normalize(container?.selectFirst("rootfile")?.attr("full-path").orEmpty())
        val opf = files[opfPath]?.let { Jsoup.parse(String(it, Charsets.UTF_8), "", Parser.xmlParser()) }
        val base = opfPath.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        // Reihenfolge des Buches laut spine (auch mit Namespace-Praefix wie opf:manifest); ohne OPF alle HTML-Dateien nach Namen
        val order = if (opf != null) {
            val hrefs = opf.select("manifest > item, opf|manifest > opf|item").associate { it.attr("id") to it.attr("href") }
            opf.select("spine > itemref, opf|spine > opf|itemref").mapNotNull { hrefs[it.attr("idref")] }.map { normalize(base + decodeUrl(it)) }
        } else files.keys.filter { it.endsWith(".xhtml", true) || it.endsWith(".html", true) || it.endsWith(".htm", true) }.sorted()
        val paras = order.flatMap { path -> files[path]?.let { htmlParagraphs(Jsoup.parse(decode(it))) }.orEmpty() }
        return Parsed(
            text = joinParagraphs(paras),
            title = opf?.selectFirst("dc|title")?.text().orEmpty(),
            authors = opf?.select("dc|creator")?.map { it.text().trim() }?.filter { it.isNotEmpty() }.orEmpty(),
            date = opf?.selectFirst("dc|date")?.text()?.take(4)?.takeIf { it.all(Char::isDigit) }.orEmpty()
        )
    }

    private fun html(source: String): Parsed {
        val doc = Jsoup.parse(source)
        val author = doc.selectFirst("meta[name=author]")?.attr("content").orEmpty()
        return Parsed(
            text = joinParagraphs(htmlParagraphs(doc)),
            title = doc.title().trim(),
            authors = splitAuthors(author)
        )
    }

    private fun htmlParagraphs(doc: Document): List<String> {
        doc.select("script, style, nav, noscript, svg").remove()
        replaceTables(doc, "table", "tr", "td, th", "p", { cell -> cell.wholeText() }) { row -> org.jsoup.nodes.Element("p").text(row) }
        val blocks = doc.select("h1, h2, h3, h4, h5, h6, p, li, blockquote, pre, td, dd, dt, figcaption")
            .filter { el -> el.parents().none { it.tagName() in BLOCK_PARENTS } }
            .map { it.wholeText().replace(WS, " ").trim() }
            .filter { it.isNotEmpty() }
        return blocks.ifEmpty { doc.body()?.wholeText()?.split(Regex("\\n\\s*\\n"))?.map { it.replace(WS, " ").trim() }.orEmpty() }
    }

    /** Markdown-Zeichen am Zeilenanfang und Hervorhebungen weg, Zeilen eines Absatzes bleiben zusammen. */
    fun plain(text: String): String {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').lines().map { line ->
            line.replace(MD_HEADING, "").replace(MD_BULLET, "").replace(MD_EMPH, "$2").trimEnd()
        }
        return lines.joinToString("\n").replace(MANY_BREAKS, "\n\n").trim()
    }

    // --- Tabellen ---

    /**
     * Tabelle als Absaetze, eine Zeile je Absatz. Hat die Tabelle eine Kopfzeile, steht jeder Wert mit seiner Spalte
     * da ("Modell: A; Kapazitaet: 10 kWh"), sonst werden die Zellen mit " | " verbunden. So bleibt in jedem Zitat
     * erkennbar, welcher Wert zu welcher Spalte gehoert. Leere Zeilen fallen weg, Werte ohne Spaltennamen bleiben.
     */
    fun tableRows(rows: List<List<String>>): List<String> {
        val clean = rows.map { r -> r.map { it.replace(WS, " ").trim() } }.filter { r -> r.any { it.isNotEmpty() } }
        if (clean.isEmpty()) return emptyList()
        val head = clean.first()
        // Kreuztabellen haben oft ein leeres erstes Kopffeld (ueber der Spalte mit den Zeilennamen)
        val named = if (head.size >= 3 && head[0].isEmpty()) head.drop(1) else head
        val hasHeader = clean.size >= 2 && head.size >= 2 && named.all { it.isNotEmpty() && it.length <= 60 } &&
            head.count { c -> c.any(Char::isDigit) } * 2 < head.size
        if (!hasHeader) return clean.map { r -> r.filter { it.isNotEmpty() }.joinToString(" | ") }
        return clean.drop(1).map { r ->
            r.withIndex().filter { it.value.isNotEmpty() }.joinToString("; ") { (i, v) ->
                val h = head.getOrNull(i).orEmpty()
                if (h.isEmpty() || h == v) v else "$h: $v"
            }
        }
    }

    /**
     * Tabellen im Baum durch Absaetze ersetzen, innerste zuerst (eine verschachtelte Tabelle wird zum Text ihrer Zelle).
     * Tabellen mit nur einer Spalte oder mit langen Absaetzen in den Zellen bleiben, wie sie sind: das sind meist
     * Layout-Rahmen um Fliesstext.
     */
    private fun replaceTables(
        doc: Document, table: String, row: String, cell: String, para: String,
        cellText: (org.jsoup.nodes.Element) -> String,
        /** Wie viele Spalten eine Zelle belegt (ODF: number-columns-repeated). */
        span: (org.jsoup.nodes.Element) -> Int = { 1 },
        makePara: (String) -> org.jsoup.nodes.Element
    ) {
        fun sel(tag: String) = tag.split(',').joinToString(", ") { it.trim().replace(':', '|') }
        val rowSel = sel(row)
        val cellSel = sel(cell)
        for (t in doc.select(sel(table)).reversed()) {
            if (t.select(sel(table)).size > 1) continue
            val rows = t.select(rowSel).map { r ->
                val cells = ArrayList<String>()
                var repeated = false
                for (c in r.children()) {
                    if (!c.`is`(cellSel)) continue
                    val text = c.select(sel(para)).ifEmpty { listOf(c) }.joinToString(" ") { cellText(it) }.let { s -> if (s.isBlank()) cellText(c) else s }
                    // Wiederholungen begrenzen (Tabellenblaetter fuellen Zeilen oft mit 1000 leeren Zellen auf)
                    val n = span(c)
                    val k = if (n <= 1) 1 else minOf(n, MAX_REPEAT_COLS - cells.size).coerceAtLeast(0)
                    if (n > 1) repeated = true
                    repeat(k) { cells.add(text) }
                }
                // Aufgefuellte leere Zellen am Zeilenende zaehlen nicht als Spalten
                if (repeated) while (cells.isNotEmpty() && cells.last().isBlank()) cells.removeAt(cells.size - 1)
                cells
            }
            // Zellen mit ganzen Absaetzen: Layout-Tabelle um Fliesstext, keine Datentabelle
            if (rows.isEmpty() || rows.maxOf { it.size } < 2 || rows.any { r -> r.any { it.length > 400 } }) continue
            val lines = tableRows(rows)
            if (lines.isEmpty()) { t.remove(); continue }
            lines.forEach { t.before(makePara(it)) }
            t.remove()
        }
    }

    /** CSV-Datei als Tabelle: Trennzeichen aus der ersten Zeile (Semikolon, Komma, Tabulator), mehrzeilige Felder in Anfuehrungszeichen beachtet. */
    fun csv(text: String): String {
        val norm = text.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (norm.isEmpty()) return ""
        val firstLine = norm.substringBefore('\n')
        val sep = listOf(';', '\t', ',').maxByOrNull { c -> firstLine.count { it == c } } ?: ','
        if (firstLine.count { it == sep } == 0) return plain(text)
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val cur = StringBuilder()
        var q = false
        var i = 0
        while (i < norm.length) {
            val ch = norm[i]
            when {
                ch == '"' && q && i + 1 < norm.length && norm[i + 1] == '"' -> { cur.append('"'); i++ }
                ch == '"' -> q = !q
                ch == sep && !q -> { row.add(cur.toString()); cur.clear() }
                ch == '\n' && !q -> {
                    row.add(cur.toString()); cur.clear()
                    if (row.any { it.isNotBlank() }) rows.add(row)
                    row = ArrayList()
                }
                else -> cur.append(ch)
            }
            i++
        }
        row.add(cur.toString())
        if (row.any { it.isNotBlank() }) rows.add(row)
        return tableRows(rows).joinToString("\n\n")
    }

    // --- Hilfen ---

    private fun joinParagraphs(paras: List<String>): String =
        paras.map { it.replace(HSPACE, " ").trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")

    private fun splitAuthors(s: String): List<String> =
        s.split(';', '/', '|', '&').map { it.trim() }.filter { it.length in 3..80 }

    /**
     * Gewuenschte Eintraege eines ZIP-Containers. Namen ohne Ruecksicht auf Gross- und Kleinschreibung (OPC-Teile
     * sind das ohnehin, EPUBs aus Windows-Werkzeugen oft uneinheitlich). Gelesen wird ueber das zentrale
     * Verzeichnis: uebersprungene Eintraege werden nie entpackt (Zip-Bomben in Medien-Eintraegen kosten nichts).
     */
    private fun unzip(bytes: ByteArray, want: (String) -> Boolean): Map<String, ByteArray> {
        val out = java.util.TreeMap<String, ByteArray>(String.CASE_INSENSITIVE_ORDER)
        val dir = centralDirectory(bytes) ?: return unzipStream(bytes, want, out, null)
        var total = 0L
        for (e in dir) {
            if (e.name.endsWith("/") || e.flags and 1 != 0) continue
            val cleanName = normalize(e.name)
            if (!want(cleanName)) continue
            // Pro Eintrag max. 30 MB, gesamt max. 100 MB
            val cap = minOf(MAX_ZIP_ENTRY_BYTES, MAX_ZIP_TOTAL_BYTES - total)
            val data = entryData(bytes, e, cap) ?: continue
            if (data === TOO_BIG) break
            total += data.size
            out[cleanName] = data
        }
        return out
    }

    /** Eintrag laut zentralem Verzeichnis. */
    private class ZipInfo(val name: String, val flags: Int, val method: Int, val compSize: Long, val localOffset: Long)

    private val TOO_BIG = ByteArray(0)

    private fun u16(b: ByteArray, i: Int): Int = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, i: Int): Long = u16(b, i).toLong() or (u16(b, i + 2).toLong() shl 16)

    /** Zentrales Verzeichnis lesen; null bei ZIP64, vorangestellten Daten oder kaputtem Archiv. */
    private fun centralDirectory(b: ByteArray): List<ZipInfo>? {
        if (b.size < 22) return null
        var eocd = -1
        for (i in b.size - 22 downTo maxOf(0, b.size - 22 - 0xFFFF)) if (u32(b, i) == 0x06054b50L) { eocd = i; break }
        if (eocd < 0) return null
        val count = u16(b, eocd + 10)
        val cdSize = u32(b, eocd + 12)
        val cdOff = u32(b, eocd + 16)
        if (count == 0xFFFF || cdOff + cdSize > eocd) return null
        val out = ArrayList<ZipInfo>(minOf(count, MAX_ZIP_ENTRIES))
        var p = cdOff.toInt()
        repeat(minOf(count, MAX_ZIP_ENTRIES)) {
            if (p + 46 > eocd || u32(b, p) != 0x02014b50L) return null
            val nameLen = u16(b, p + 28)
            if (p + 46 + nameLen > eocd) return null
            val comp = u32(b, p + 20)
            val local = u32(b, p + 42)
            if (comp == 0xFFFFFFFFL || u32(b, p + 24) == 0xFFFFFFFFL || local == 0xFFFFFFFFL) return null
            out.add(ZipInfo(String(b, p + 46, nameLen, Charsets.UTF_8), u16(b, p + 8), u16(b, p + 10), comp, local))
            p += 46 + nameLen + u16(b, p + 30) + u16(b, p + 32)
        }
        return out
    }

    /** Inhalt eines Eintrags, hoechstens [cap] Bytes ([TOO_BIG] darueber); null, wenn er nicht lesbar ist. */
    private fun entryData(b: ByteArray, e: ZipInfo, cap: Long): ByteArray? {
        if (e.localOffset + 30 > b.size) return null
        val lh = e.localOffset.toInt()
        if (u32(b, lh) != 0x04034b50L) return null
        val start = lh.toLong() + 30 + u16(b, lh + 26) + u16(b, lh + 28)
        if (start + e.compSize > b.size) return null
        return when (e.method) {
            0 -> if (e.compSize > cap) TOO_BIG else b.copyOfRange(start.toInt(), (start + e.compSize).toInt())
            8 -> {
                val inf = java.util.zip.Inflater(true)
                try {
                    inf.setInput(b, start.toInt(), e.compSize.toInt())
                    val baos = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var written = 0L
                    var idle = 0
                    while (!inf.finished()) {
                        val n = runCatching { inf.inflate(buf) }.getOrElse { return null }
                        if (n == 0) {
                            if (inf.needsInput() || inf.needsDictionary() || ++idle > 64) break
                            continue
                        }
                        idle = 0
                        written += n
                        if (written > cap) return TOO_BIG
                        baos.write(buf, 0, n)
                    }
                    baos.toByteArray()
                } finally {
                    inf.end()
                }
            }
            else -> null
        }
    }

    /**
     * Ersatzweg ohne lesbares zentrales Verzeichnis (abgeschnittene Datei, ZIP64): der Reihe nach entpacken.
     * Uebersprungene Eintraege entpackt ZipInputStream ohnehin, darum selbst lesen und gegen ein Budget zaehlen.
     */
    private fun unzipStream(
        bytes: ByteArray, want: (String) -> Boolean, out: MutableMap<String, ByteArray>, names: MutableSet<String>?
    ): Map<String, ByteArray> {
        var total = 0L
        var skipped = 0L
        val skipBudget = MAX_ZIP_TOTAL_BYTES + 2L * bytes.size
        var entries = 0
        val buf = ByteArray(16 * 1024)
        runCatching {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zin ->
                while (entries < MAX_ZIP_ENTRIES) {
                    val e = zin.nextEntry ?: break
                    entries++
                    val cleanName = normalize(e.name)
                    names?.add(cleanName.lowercase())
                    if (!e.isDirectory && want(cleanName)) {
                        val baos = java.io.ByteArrayOutputStream()
                        var entryBytes = 0L
                        var exceeded = false
                        while (true) {
                            val n = zin.read(buf)
                            if (n == -1) break
                            entryBytes += n
                            total += n
                            if (entryBytes > MAX_ZIP_ENTRY_BYTES || total > MAX_ZIP_TOTAL_BYTES) {
                                exceeded = true
                                break
                            }
                            baos.write(buf, 0, n)
                        }
                        if (exceeded) break
                        out[cleanName] = baos.toByteArray()
                    } else {
                        var over = false
                        while (true) {
                            val n = zin.read(buf)
                            if (n == -1) break
                            skipped += n
                            if (skipped > skipBudget) { over = true; break }
                        }
                        if (over) break
                    }
                }
            }
        }
        return out
    }

    private fun zipKind(bytes: ByteArray): Kind? {
        val names = HashSet<String>()
        val dir = centralDirectory(bytes)
        if (dir != null) dir.forEach { names.add(normalize(it.name).lowercase()) }
        else unzipStream(bytes, { false }, HashMap(), names)
        return when {
            "word/document.xml" in names -> Kind.DOCX
            "ppt/presentation.xml" in names -> Kind.PPTX
            "xl/workbook.xml" in names -> Kind.XLSX
            "meta-inf/container.xml" in names -> Kind.EPUB
            "content.xml" in names -> Kind.ODT
            else -> null
        }
    }

    private fun normalize(path: String): String {
        val parts = ArrayList<String>()
        for (p in path.replace('\\', '/').split('/')) when (p) { "", "." -> {}; ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1); else -> parts.add(p) }
        return parts.joinToString("/")
    }

    private fun decodeUrl(s: String): String = runCatching {
        java.net.URLDecoder.decode(s.substringBefore('#').replace("+", "%2B"), "UTF-8")
    }.getOrDefault(s)

    private fun ByteArray.startsWith(prefix: String): Boolean =
        size >= prefix.length && prefix.indices.all { this[it] == prefix[it].code.toByte() }

    private fun isImage(b: ByteArray): Boolean =
        (b.size > 4 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()) ||
            (b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()) ||
            (b.size > 12 && b.startsWith("RIFF") && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP")

    private fun looksLikeText(bytes: ByteArray): Boolean {
        val n = minOf(bytes.size, 4096)
        if (n == 0) return false
        val zeros = (0 until n).count { bytes[it] == 0.toByte() }
        return zeros == 0
    }

    /** UTF-8 (mit oder ohne BOM), sonst Windows-1252. */
    fun decode(bytes: ByteArray): String {
        val b = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())
            bytes.copyOfRange(3, bytes.size) else bytes
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString()
        } catch (_: CharacterCodingException) {
            String(b, Charset.forName("windows-1252"))
        }
    }

    private const val MAX_SHEET_ROWS = 5_000
    private const val MAX_SHEET_COLS = 60
    private const val MAX_REPEAT_COLS = 1024
    private const val MAX_ZIP_ENTRIES = 10_000
    private const val MAX_ZIP_ENTRY_BYTES = 30L * 1024 * 1024
    private const val MAX_ZIP_TOTAL_BYTES = 100L * 1024 * 1024
    private val BLOCK_PARENTS = setOf("p", "li", "blockquote", "pre", "td", "dd", "dt", "figcaption", "h1", "h2", "h3", "h4", "h5", "h6")
    private val WS = Regex("\\s+")
    private val HSPACE = Regex("[ \\t\\u00A0]+")
    private val MANY_BREAKS = Regex("\\n{3,}")
    private val MD_HEADING = Regex("^\\s{0,3}#{1,6}\\s+")
    private val MD_BULLET = Regex("^\\s*(?:[-*+]|\\d+[.)])\\s+")
    // Unterstriche mitten in snake_case-Bezeichnern (foo_bar_baz) nicht als Kursivschrift entfernen
    private val MD_EMPH = Regex("(?<![\\p{L}\\p{N}])(\\*\\*|__|\\*|_|`)(\\S(?:.*?\\S)?)\\1(?![\\p{L}\\p{N}])")
}
