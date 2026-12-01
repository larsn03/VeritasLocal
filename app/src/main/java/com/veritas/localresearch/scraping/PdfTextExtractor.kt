package com.veritas.localresearch.scraping

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Liest den Text aus PDFs (Studien, Fachberichte, Diskussionspapiere), mit PdfBox-Android.
 * Begrenzt auf die ersten [MAX_PAGES] Seiten und [MAX_CHARS] Zeichen, damit grosse Dokumente den Speicher nicht sprengen.
 */
class PdfTextExtractor(private val context: Context) {

    private val initialized = AtomicBoolean(false)

    private fun ensureInit() {
        if (initialized.compareAndSet(false, true)) PDFBoxResourceLoader.init(context.applicationContext)
    }

    /** Text und Dokumentinfo (Titel, Autoren, Erstelljahr) einer PDF-Datei. */
    data class PdfContent(val text: String, val title: String, val authors: List<String>, val date: String)

    suspend fun extract(bytes: ByteArray): PdfContent? = withContext(Dispatchers.Default) {
        runCatching {
            ensureInit()
            // Puffer im Hauptspeicher bis 32 MB, darueber in Zwischendateien
            PDDocument.load(bytes, "", null, null, MemoryUsageSetting.setupMixed(32L * 1024 * 1024)).use { doc ->
                val stripper = PDFTextStripper().apply {
                    sortByPosition = true
                    startPage = 1
                    endPage = minOf(doc.numberOfPages, MAX_PAGES)
                    paragraphEnd = "\n\n"
                    pageEnd = "\u000C"
                }
                val rawSplit = stripper.getText(doc).split('\u000C').let {
                    if (it.size > doc.numberOfPages && it.last().isBlank()) it.dropLast(1) else it
                }
                val raw = stripRunningLines(rawSplit).joinToString("\n\n")
                val info = doc.documentInformation
                val title = info?.title.orEmpty().trim()
                // Autor-Feld oft "A; B" oder "A, B und C"; Programmnamen (Word, LaTeX) sind keine Autoren (aber z. B. "Hauser" bleibt!)
                val authors = info?.author.orEmpty().split(';', '/', '|')
                    .map { it.trim() }
                    .filter { it.length in 3..80 && !it.contains("microsoft", true) && !it.equals("user", true) && !it.equals("admin", true) }
                val year = runCatching { info?.creationDate?.get(java.util.Calendar.YEAR) }.getOrNull()
                PdfContent(clean(raw).take(MAX_CHARS), title, authors, year?.takeIf { it in 1900..2100 }?.toString().orEmpty())
            }
        }.getOrNull()?.takeIf { it.text.length >= 300 }
    }

    /** Eigenes Dokument: Text je Seite (bereinigt), dazu Dokumentinfo. Leere Liste, wenn kein Text lesbar ist (Scan). */
    /** Lesezeichen: Seite (0-basiert), Ebene (0 = oberste), Titel. */
    data class OutlineItem(val page: Int, val level: Int, val title: String)

    data class PdfPages(
        val pages: List<String>,
        val title: String,
        val authors: List<String>,
        val date: String,
        val outline: List<OutlineItem> = emptyList()
    )

    /** Lesezeichen des PDFs in Reihenfolge, bis Ebene 4 und hoechstens 5000 Eintraege. */
    private fun outlineOf(doc: PDDocument): List<OutlineItem> = runCatching {
        val root = doc.documentCatalog?.documentOutline ?: return emptyList()
        // Einmalige Seiten-Index-Tabelle statt O(Outline * Pages)
        val pageIndex = java.util.IdentityHashMap<Any, Int>(doc.numberOfPages)
        doc.pages.forEachIndexed { idx, p -> pageIndex[p.cosObject] = idx }
        val out = ArrayList<OutlineItem>()
        fun walk(node: PDOutlineNode, level: Int) {
            var child = node.firstChild
            var guard = 0
            while (child != null && out.size < 5000 && guard++ < 5000) {
                val title = child.title.orEmpty().replace(Regex("\\s+"), " ").trim()
                val page = runCatching { child.findDestinationPage(doc)?.let { pageIndex[it.cosObject] } }.getOrNull() ?: -1
                if (title.isNotEmpty() && page >= 0) out.add(OutlineItem(page, level, title.take(120)))
                if (level < 3) walk(child, level + 1)
                child = child.nextSibling
            }
        }
        walk(root, 0)
        out
    }.getOrDefault(emptyList())

    suspend fun extractPages(bytes: ByteArray, maxPages: Int = Int.MAX_VALUE): PdfPages? = withContext(Dispatchers.Default) {
        runCatching {
            ensureInit()
            PDDocument.load(bytes, "", null, null, MemoryUsageSetting.setupMixed(64L * 1024 * 1024)).use { doc ->
                val count = minOf(doc.numberOfPages, maxPages)
                val stripper = PDFTextStripper().apply {
                    sortByPosition = true
                    paragraphEnd = "\n\n"
                }
                // Seite fuer Seite: PDFBox ueberspringt Seiten ohne Inhalt samt Seitentrenner, dann verrutschten
                // bei einem gemeinsamen Durchlauf alle folgenden Seitenzahlen (und die OCR traf die falsche Seite)
                val rawPages = (1..count).map { p ->
                    ensureActive()
                    stripper.startPage = p
                    stripper.endPage = p
                    runCatching { stripper.getText(doc) }.getOrDefault("")
                }
                // Bei 1-seitigen Scan-PDFs mind. einen leeren Seiteneintrag behalten, damit OCR greift
                val padded = if (rawPages.isEmpty() && count > 0) List(count) { "" } else rawPages
                val pages = stripRunningLines(padded).map { clean(markHeadings(joinSpacedLines(it))) }
                val info = doc.documentInformation
                val authors = info?.author.orEmpty().split(';', '/', '|')
                    .map { it.trim() }
                    .filter { it.length in 3..80 && !it.contains("microsoft", true) && !it.equals("user", true) && !it.equals("admin", true) }
                val year = runCatching { info?.creationDate?.get(java.util.Calendar.YEAR) }.getOrNull()
                PdfPages(pages, info?.title.orEmpty().trim(), authors, year?.takeIf { it in 1900..2100 }?.toString().orEmpty(), outlineOf(doc))
            }
            // Abbruch weiterreichen, sonst gilt er als unlesbares PDF
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
    }

    companion object {
        const val MAX_PAGES = 40
        const val MAX_CHARS = 40_000
        const val MAX_BYTES = 15L * 1024 * 1024

        private val HYPHEN_BREAK = Regex("(\\p{Ll})-\\n(\\p{Ll})")
        private val SINGLE_BREAK = Regex("(?<!\\n)\\n(?!\\n)")
        /** Fussnotenziffer am Ende laengerer Woerter ("zuzustimmen6", "geregelt3."), nicht bei Fachbegriffen wie "utf8", "html5", "ipv6", "base64", "gpt4", "covid19", "llama3". */
        private val FOOTNOTE_MARK = Regex("(?<!\\b(?:utf|html|http|ipv|base|covid|gpt|llama|arm|brca|omega|sha|md|mp|h26|tls|ssl|pop|imap|smb|nfs|usb|pci|ddr|gddr|lpddr|av|vp|hevc|mpeg|iso|iec|din|ieee|rfc|web|es|ts|css|php|sql|gtk|qt|kde|x86_))(?<=\\p{Ll}{5})\\d{1,2}(?=[\\s.,;:)]|$)", RegexOption.IGNORE_CASE)
        private val SPACES = Regex("[ \\t\\u00A0]+")
        private val MANY_BREAKS = Regex("\\n{3,}")
        private val PAGE_NUMBER_LINE = Regex("(?m)^\\s*(Seite\\s+)?\\d{1,4}(\\s*(von|/)\\s*\\d{1,4})?\\s*$")

        private val EDGE_NUMBER = Regex("^(\\d{1,4})\\s+(.+)$|^(.+?)\\s+(\\d{1,4})$")

        /**
         * Kopf- und Fusszeilen entfernen: Zeilen, die oben oder unten auf mehreren Seiten gleich wiederkehren
         * (Buchtitel, Kapitelname, Verlag), stehen sonst mitten in den Absaetzen und in Zitaten.
         * - Ohne Seitenzahl: dieselbe Zeile an mindestens drei Seitenraendern; die erste bleibt stehen, weil sie oft
         *   die Kapitelueberschrift selbst ist.
         * - Mit Seitenzahl am Anfang oder Ende ("47 3 Marketing", "Kapitel 3 | 48"): dieselbe Zeile ohne die Zahl an
         *   mindestens drei Seiten, und die Zahl waechst mit der Seite (gleicher Abstand zur Seitennummer). So bleiben
         *   Ueberschriften wie "Kapitel 3" und "Kapitel 4" stehen.
         * Je Seite zaehlen die ersten und letzten drei Zeilen mit Text. Unter sechs Seiten bleibt alles unveraendert.
         */
        fun stripRunningLines(pages: List<String>): List<String> {
            if (pages.size < 6) return pages
            fun key(s: String) = s.trim().lowercase().replace(SPACES, " ")
            val split = pages.map { it.replace("\r\n", "\n").split('\n') }
            // Raender je Seite: Zeilenindizes
            val edges = split.map { lines ->
                val filled = lines.indices.filter { lines[it].isNotBlank() }
                (filled.take(3) + filled.takeLast(3)).distinct()
            }
            val plain = HashMap<String, MutableList<Int>>()
            val numbered = HashMap<String, MutableList<Pair<Int, Int>>>()
            for ((p, idx) in edges.withIndex()) for (i in idx) {
                val t = key(split[p][i])
                if (t.length !in 3..150) continue
                plain.getOrPut(t) { ArrayList() }.add(p)
                val m = EDGE_NUMBER.matchEntire(t) ?: continue
                val (num, rest) = if (m.groups[1] != null) m.groupValues[1] to m.groupValues[2] else m.groupValues[4] to m.groupValues[3]
                if (rest.count(Char::isLetter) >= 3) numbered.getOrPut(rest.trim()) { ArrayList() }.add(p to num.toInt() - p)
            }
            // Zeilen ohne Zahl: ab der zweiten Seite entfernen, auf der sie vorkommen
            // und nur, wenn sie dicht aufeinander folgt (hoechstens drei Seiten Abstand, mindestens zweimal): ein Titel
            // wie "Uebungen", der einmal je Kapitel oben auf einer Seite steht, bleibt
            fun dense(ps: List<Int>) = ps.distinct().sorted().zipWithNext().count { (x, y) -> y - x <= 3 } >= 2
            val plainDrop = plain.filterValues { it.distinct().size >= 3 && dense(it) }.mapValues { it.value.min() }
            // Zeilen mit Seitenzahl: der haeufigste Abstand zaehlt (gerade und ungerade Seiten haben eigene Kopfzeilen)
            val numberedDrop = numbered.mapNotNull { (rest, hits) ->
                val best = hits.groupingBy { it.second }.eachCount().maxByOrNull { it.value } ?: return@mapNotNull null
                if (best.value >= 3) rest to best.key else null
            }.toMap()
            if (plainDrop.isEmpty() && numberedDrop.isEmpty()) return pages
            return split.mapIndexed { p, lines ->
                val drop = HashSet<Int>()
                for (i in edges[p]) {
                    val t = key(lines[i])
                    val first = plainDrop[t]
                    if (first != null && p > first) { drop.add(i); continue }
                    val m = EDGE_NUMBER.matchEntire(t) ?: continue
                    val (num, rest) = if (m.groups[1] != null) m.groupValues[1] to m.groupValues[2] else m.groupValues[4] to m.groupValues[3]
                    val off = numberedDrop[rest.trim()]
                    if (off != null && num.toInt() - p == off) drop.add(i)
                }
                if (drop.isEmpty()) pages[p] else lines.filterIndexed { i, _ -> i !in drop }.joinToString("\n")
            }
        }

        /**
         * Kurze Zeilen ohne Satzzeichen am Ende, die gross oder mit einer Abschnittsnummer beginnen, sind Ueberschriften:
         * sie bekommen Leerzeilen davor und danach, damit [clean] sie nicht mit dem Absatz verbindet.
         */
        fun markHeadings(raw: String): String {
            val lines = raw.replace("\r\n", "\n").split('\n')
            val lengths = lines.map { it.trim().length }.filter { it >= 20 }.sorted()
            if (lengths.size < 4) return raw
            val typical = lengths[lengths.size * 3 / 4]
            val out = StringBuilder()
            for ((i, line) in lines.withIndex()) {
                val t = line.trim()
                val next = lines.getOrNull(i + 1)?.trim().orEmpty()
                val prev = lines.getOrNull(i - 1)?.trim().orEmpty()
                // Ueberschrift nur nach Absatzende, Leerzeile oder einer weiteren kurzen Zeile, sonst Satz mitten im Absatz
                val afterBreak = prev.isEmpty() || prev.last() in ".!?:\"“”)" || prev.length < typical * 0.7
                // Geht die naechste Zeile klein weiter, ist die kurze Zeile nur ein umbrochener Satz
                // Endet die Zeile auf ein Fuellwort ("dem", "bis") oder geht mit einer Zahl weiter, laeuft der Satz weiter
                val openEnd = t.substringAfterLast(' ').lowercase() in OPEN_END_WORDS
                val heading = t.length in 3..80 && t.length < typical * 0.7 && afterBreak && !openEnd && next.isNotEmpty() &&
                    !next.first().isLowerCase() && !next.first().isDigit() &&
                    t.last() !in ".,;:!?-–" && HEADING_START.containsMatchIn(t) && t.count(Char::isLetter) * 2 > t.length
                if (heading) out.append("\n\n").append(t).append("\n\n") else out.append(line).append('\n')
            }
            return out.toString()
        }

        /**
         * Weiter Zeilenabstand: PDFBox gibt dann nach fast jeder Zeile eine Leerzeile aus, jede Zeile waere ein Absatz.
         * Steht nach den meisten Zeilen eine Leerzeile, werden sie wieder zu Zeilen; Ueberschriften findet [markHeadings].
         */
        fun joinSpacedLines(raw: String): String {
            val lines = raw.replace("\r\n", "\n").split('\n')
            var filled = 0
            var spaced = 0
            for (i in lines.indices) {
                if (lines[i].isBlank()) continue
                filled++
                if (i + 1 < lines.size && lines[i + 1].isBlank()) spaced++
            }
            return if (filled >= 6 && spaced * 10 >= filled * 6) raw.replace(OCR_BLANK_LINES, "\n") else raw
        }

        /** Texterkennung trennt oft jede Zeile mit einer Leerzeile: erst wieder zu Zeilen, dann wie PDF-Text bereinigen. */
        fun cleanOcr(raw: String): String = clean(markHeadings(raw.replace(OCR_BLANK_LINES, "\n")))

        private val OCR_BLANK_LINES = Regex("\\n[ \\t]*(?:\\n[ \\t]*)+")

        private val OPEN_END_WORDS = setOf(
            "der", "die", "das", "dem", "den", "des", "ein", "eine", "einen", "einem", "einer", "eines", "und", "oder",
            "sowie", "nach", "mit", "von", "vom", "zu", "zum", "zur", "für", "bis", "bei", "beim", "aus", "auf", "in", "im",
            "an", "am", "um", "über", "unter", "vor", "als", "wie", "etwa", "noch", "nicht", "dass", "weil", "wenn", "ist",
            "sind", "hat", "haben", "wird", "werden", "kann", "the", "a", "an", "of", "and", "or", "to", "for", "with", "on",
            "by", "at", "from", "is", "are", "that", "than"
        )

        private val HEADING_START =Regex("^(?:\\d+(?:\\.\\d+)*\\.?\\s+)?\\p{Lu}")

        /** Silbentrennung am Zeilenende zusammenfuegen, Zeilen eines Absatzes verbinden, Seitenzahlen entfernen. */
        fun clean(raw: String): String = raw
            .replace("\r\n", "\n")
            .replace(PAGE_NUMBER_LINE, "")
            .replace(HYPHEN_BREAK, "$1$2")
            .replace(SINGLE_BREAK, " ")
            .replace(SPACES, " ")
            .replace(FOOTNOTE_MARK, "")
            .replace(MANY_BREAKS, "\n\n")
            .trim()
    }
}
